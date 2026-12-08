package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderConfirmationPort;
import com.commerceos.orders.application.OrderConfirmationPort.OrderCaptureConfirmationCommand;
import com.commerceos.orders.application.OrderConfirmationPort.OrderCaptureConfirmationOutcome;
import com.commerceos.payments.application.RefundCommitmentService.ReserveRefundCommitmentCommand;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.PaymentAttempt;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionSource;
import com.commerceos.payments.domain.PaymentTransactionType;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.internal.persistence.PaymentAttemptJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Shared idempotent commercial payment processor invoked across checkout verification, signed
 * webhooks, and the durable reconciliation worker. Enforces crash-safe two-phase persistence for
 * captures, single-order funding checks, ADR-011 late-capture order confirmation, and atomic
 * {@code public.refunds} handoff creation without provider refund execution (Phase 6C.5).
 */
@Service
public class PaymentCaptureProcessor {

    private static final String SYSTEM_REFUND_INITIATOR = "SYSTEM_CAPTURE_PROCESSOR";
    private static final String EVENT_PAYMENTS_CAPTURED = "payments.captured.v1";
    private static final String EVENT_PAYMENTS_REFUND_REQUIRED = "payments.refund_required.v1";

    private final TenantTransactionExecutor tenantTxExecutor;
    private final PaymentAttemptJdbcRepository attemptRepository;
    private final PaymentConnectionJdbcRepository connectionRepository;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final RefundCommitmentService refundCommitmentService;
    private final OrderConfirmationPort orderConfirmationPort;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    public PaymentCaptureProcessor(
            TenantTransactionExecutor tenantTxExecutor,
            PaymentAttemptJdbcRepository attemptRepository,
            PaymentConnectionJdbcRepository connectionRepository,
            PaymentTransactionJdbcRepository transactionRepository,
            RefundCommitmentService refundCommitmentService,
            OrderConfirmationPort orderConfirmationPort,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            ObjectProvider<MeterRegistry> meterRegistryProvider,
            Clock clock) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.attemptRepository = Objects.requireNonNull(attemptRepository, "attemptRepository must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.refundCommitmentService =
                Objects.requireNonNull(refundCommitmentService, "refundCommitmentService must not be null");
        this.orderConfirmationPort =
                Objects.requireNonNull(orderConfirmationPort, "orderConfirmationPort must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public record ProcessPaymentObservationCommand(
            UUID tenantId,
            UUID connectionId,
            UUID attemptId,
            String providerOrderId,
            String providerPaymentId,
            String providerPaymentStatus,
            boolean captured,
            long amountPaise,
            String currency,
            String accountId,
            PaymentMode mode,
            boolean signatureVerified,
            PaymentTransactionSource source,
            String providerEventId,
            String safeErrorCode,
            String safeErrorDescription,
            Instant occurredAt,
            ActorType actorType,
            String actorId,
            String correlationId) {}

    public record CaptureProcessingResult(
            boolean matchedAttempt,
            PaymentAttempt attempt,
            PaymentTransaction transaction,
            boolean orderConfirmed,
            boolean lateCaptureRecovered,
            boolean refundRequired,
            boolean idempotentReplay) {}

    public CaptureProcessingResult processObservation(ProcessPaymentObservationCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        UUID tenantId = Objects.requireNonNull(cmd.tenantId(), "tenantId must not be null");
        if (!isCapturedObservation(cmd)) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> processNonCaptureObservation(cmd));
        }
        return processCaptureObservation(cmd);
    }

    /**
     * Replays or completes commercial processing for a previously durably recorded {@code
     * PENDING_PROCESSING} capture transaction or a Phase 6B {@code CAPTURED} attempt lacking a
     * normalized transaction row.
     */
    public CaptureProcessingResult finalizePendingCaptureTransaction(
            UUID tenantId, UUID transactionId, ActorType actorType, String actorId, String correlationId) {
        return finalizePendingCaptureTransactionWithLeaseFence(
                tenantId, transactionId, null, 0L, actorType, actorId, correlationId);
    }

    public CaptureProcessingResult finalizePendingCaptureTransactionWithLeaseFence(
            UUID tenantId,
            UUID transactionId,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            ActorType actorType,
            String actorId,
            String correlationId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(transactionId, "transactionId must not be null");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            PaymentTransaction tx = transactionRepository
                    .lockByIdForUpdate(tenantId, transactionId)
                    .orElse(null);
            if (tx == null) {
                return new CaptureProcessingResult(false, null, null, false, false, false, false);
            }
            if (expectedLeaseOwner != null
                    && (!expectedLeaseOwner.equals(tx.leaseOwner())
                            || expectedLeaseGeneration != tx.leaseGeneration())) {
                return new CaptureProcessingResult(false, null, tx, false, false, false, false);
            }
            PaymentAttempt attempt = tx.attemptId() == null
                    ? null
                    : attemptRepository
                            .lockByIdForUpdate(tenantId, tx.attemptId())
                            .orElse(null);
            if (tx.commercialStatus() != CommercialProcessingStatus.PENDING_PROCESSING) {
                return toResult(attempt, tx, true);
            }
            if (attempt == null) {
                return new CaptureProcessingResult(false, null, tx, false, false, false, false);
            }
            return executeCommercialFinalization(
                    attempt,
                    tx,
                    attempt.expectedExternalAccountId(),
                    attempt.mode(),
                    actorType,
                    actorId,
                    correlationId);
        });
    }

    private CaptureProcessingResult processNonCaptureObservation(ProcessPaymentObservationCommand cmd) {
        Optional<PaymentAttempt> resolved = resolveAndLockAttempt(cmd);
        if (resolved.isEmpty()) {
            return new CaptureProcessingResult(false, null, null, false, false, false, false);
        }
        PaymentAttempt attempt = resolved.get();
        Instant dbNow = resolveNow(cmd.tenantId());
        PaymentTransactionType txType = "failed".equalsIgnoreCase(cmd.providerPaymentStatus())
                ? PaymentTransactionType.FAILED
                : PaymentTransactionType.AUTHORIZATION;

        PaymentAttempt updatedAttempt = applyNonCaptureAttemptTransition(cmd, attempt, txType, dbNow);
        PaymentTransaction tx = recordIgnoredNonCaptureTx(cmd, updatedAttempt, txType, dbNow);
        return new CaptureProcessingResult(true, updatedAttempt, tx, false, false, false, false);
    }

    private PaymentAttempt applyNonCaptureAttemptTransition(
            ProcessPaymentObservationCommand cmd,
            PaymentAttempt attempt,
            PaymentTransactionType txType,
            Instant dbNow) {
        if (txType == PaymentTransactionType.AUTHORIZATION
                && isBeforeState(attempt.state(), PaymentAttemptState.AUTHORIZED)) {
            int updated = attemptRepository.recordVerificationObservation(
                    cmd.tenantId(),
                    attempt.id(),
                    attempt.version(),
                    PaymentAttemptState.AUTHORIZED,
                    cmd.providerPaymentId(),
                    "authorized",
                    cmd.signatureVerified(),
                    cmd.signatureVerified() ? dbNow : null,
                    null,
                    null,
                    dbNow);
            return updated == 1
                    ? attemptRepository.findById(cmd.tenantId(), attempt.id()).orElse(attempt)
                    : attempt;
        }
        boolean canRecordFailure = txType == PaymentTransactionType.FAILED
                && isPendingOrInitiating(attempt.state())
                && (attempt.providerPaymentId() == null
                        || attempt.providerPaymentId().equals(cmd.providerPaymentId()));
        if (!canRecordFailure) {
            return attempt;
        }
        int updated = attemptRepository.recordVerificationObservation(
                cmd.tenantId(),
                attempt.id(),
                attempt.version(),
                PaymentAttemptState.FAILED,
                cmd.providerPaymentId(),
                "failed",
                cmd.signatureVerified(),
                cmd.signatureVerified() ? dbNow : null,
                SafeMetadataSanitizer.sanitizeSummary(cmd.safeErrorCode(), 64),
                SafeMetadataSanitizer.sanitizeSummary(cmd.safeErrorDescription(), 255),
                dbNow);
        return updated == 1
                ? attemptRepository.findById(cmd.tenantId(), attempt.id()).orElse(attempt)
                : attempt;
    }

    private CaptureProcessingResult processCaptureObservation(ProcessPaymentObservationCommand cmd) {
        // Phase 1: durably commit CAPTURED attempt observation and PENDING_PROCESSING transaction BEFORE
        // entering commercial order/inventory/coupon finalization so rollbacks never lose capture facts.
        RecordedCaptureStage stageOne =
                tenantTxExecutor.executeInNewTenantTransaction(cmd.tenantId(), () -> persistCapturedFactInNewTx(cmd));
        if (stageOne == null) {
            incrementMetric("capture", "unmatched");
            return new CaptureProcessingResult(false, null, null, false, false, false, false);
        }
        PaymentTransaction initialTx = stageOne.transaction();
        if (initialTx.commercialStatus() != CommercialProcessingStatus.PENDING_PROCESSING) {
            return toResult(stageOne.attempt(), initialTx, true);
        }

        // Phase 2: atomic commercial finalization (orders -> inventory -> coupons) or durable refund handoff.
        return tenantTxExecutor.executeInTenantTransaction(cmd.tenantId(), () -> {
            PaymentTransaction lockedTx = transactionRepository
                    .lockByIdForUpdate(cmd.tenantId(), initialTx.id())
                    .orElseThrow();
            PaymentAttempt lockedAttempt = attemptRepository
                    .lockByIdForUpdate(cmd.tenantId(), stageOne.attempt().id())
                    .orElseThrow();
            if (lockedTx.commercialStatus() != CommercialProcessingStatus.PENDING_PROCESSING) {
                return toResult(lockedAttempt, lockedTx, true);
            }
            return executeCommercialFinalization(
                    lockedAttempt,
                    lockedTx,
                    cmd.accountId(),
                    cmd.mode(),
                    cmd.actorType(),
                    cmd.actorId(),
                    cmd.correlationId());
        });
    }

    private RecordedCaptureStage persistCapturedFactInNewTx(ProcessPaymentObservationCommand cmd) {
        Optional<PaymentAttempt> resolved = resolveAndLockAttempt(cmd);
        if (resolved.isEmpty()) {
            return null;
        }
        PaymentAttempt attempt = resolved.get();
        PaymentConnection connection = connectionRepository
                .findById(cmd.tenantId(), attempt.connectionId())
                .orElseThrow(() -> new IllegalStateException("Connection missing for attempt " + attempt.id()));
        Instant dbNow = resolveNow(cmd.tenantId());

        PaymentAttempt latestAttempt = syncCapturedAttemptForStageOne(cmd, attempt, dbNow);
        PaymentTransaction candidate = buildCandidateCaptureTx(cmd, latestAttempt, connection, dbNow);
        PaymentTransactionJdbcRepository.InsertOutcome inserted = transactionRepository.insertIfAbsent(candidate);
        PaymentTransaction persistedTx = inserted.transaction();
        if (!inserted.inserted() && cmd.signatureVerified() && !persistedTx.signatureVerified()) {
            transactionRepository.markSignatureVerified(cmd.tenantId(), persistedTx.id(), true, dbNow);
            persistedTx = transactionRepository
                    .findById(cmd.tenantId(), persistedTx.id())
                    .orElse(persistedTx);
        }
        return new RecordedCaptureStage(latestAttempt, persistedTx);
    }

    private PaymentAttempt syncCapturedAttemptForStageOne(
            ProcessPaymentObservationCommand cmd, PaymentAttempt attempt, Instant dbNow) {
        boolean anotherActive =
                attemptRepository.hasOtherActiveAttemptForOrder(cmd.tenantId(), attempt.orderId(), attempt.id());
        if (attempt.state() != PaymentAttemptState.CAPTURED && !anotherActive) {
            int updated = attemptRepository.recordVerificationObservation(
                    cmd.tenantId(),
                    attempt.id(),
                    attempt.version(),
                    PaymentAttemptState.CAPTURED,
                    cmd.providerPaymentId(),
                    "captured",
                    cmd.signatureVerified(),
                    cmd.signatureVerified() ? dbNow : null,
                    null,
                    null,
                    dbNow);
            return updated == 1
                    ? attemptRepository.findById(cmd.tenantId(), attempt.id()).orElse(attempt)
                    : attempt;
        }
        boolean canPromoteSignature = attempt.state() == PaymentAttemptState.CAPTURED
                && cmd.signatureVerified()
                && !attempt.signatureVerified()
                && Objects.equals(attempt.providerPaymentId(), cmd.providerPaymentId());
        if (!canPromoteSignature) {
            return attempt;
        }
        int updated = attemptRepository.recordVerificationObservation(
                cmd.tenantId(),
                attempt.id(),
                attempt.version(),
                PaymentAttemptState.CAPTURED,
                attempt.providerPaymentId(),
                "captured",
                true,
                dbNow,
                null,
                null,
                dbNow);
        return updated == 1
                ? attemptRepository.findById(cmd.tenantId(), attempt.id()).orElse(attempt)
                : attempt;
    }

    private static PaymentTransaction buildCandidateCaptureTx(
            ProcessPaymentObservationCommand cmd,
            PaymentAttempt latestAttempt,
            PaymentConnection connection,
            Instant dbNow) {
        String normalizedCurrency =
                cmd.currency() == null ? "INR" : cmd.currency().trim().toUpperCase();
        boolean inr = "INR".equals(normalizedCurrency);
        return new PaymentTransaction(
                UUID.randomUUID(),
                cmd.tenantId(),
                latestAttempt.orderId(),
                latestAttempt.id(),
                connection.id(),
                connection.externalAccountId(),
                cmd.mode() != null ? cmd.mode() : connection.mode(),
                connection.provider(),
                cmd.providerOrderId() != null ? cmd.providerOrderId() : latestAttempt.providerOrderId(),
                cmd.providerPaymentId(),
                PaymentTransactionType.CAPTURE,
                cmd.amountPaise(),
                inr ? "INR" : latestAttempt.currency(),
                SafeMetadataSanitizer.sanitizeSummary(cmd.providerPaymentStatus(), 32),
                cmd.signatureVerified(),
                cmd.source(),
                cmd.providerEventId(),
                CommercialProcessingStatus.PENDING_PROCESSING,
                inr ? null : "CURRENCY_MISMATCH",
                inr ? null : "Gateway reported unsupported currency " + normalizedCurrency,
                cmd.occurredAt() != null ? cmd.occurredAt() : dbNow,
                null,
                null,
                0L,
                null,
                0,
                null,
                1L,
                dbNow,
                dbNow);
    }

    private CaptureProcessingResult executeCommercialFinalization(
            PaymentAttempt attempt,
            PaymentTransaction tx,
            String observedAccountId,
            PaymentMode observedMode,
            ActorType actorType,
            String actorId,
            String correlationId) {
        Instant dbNow = resolveNow(tx.tenantId());
        ActorType effectiveActor = normalizeActor(actorType);
        String cleanActor = normalizeActorId(actorId);

        CaptureProcessingResult preconditionRejection = validateCommercialPreconditions(
                attempt, tx, observedAccountId, observedMode, effectiveActor, cleanActor, correlationId, dbNow);
        if (preconditionRejection != null) {
            return preconditionRejection;
        }

        Optional<PaymentTransaction> existingFunding =
                transactionRepository.findOrderFundingTransaction(tx.tenantId(), attempt.orderId());
        if (existingFunding.isPresent() && !existingFunding.get().id().equals(tx.id())) {
            return markDuplicateExcessCapture(
                    attempt,
                    tx,
                    "EXCESS_DUPLICATE_CAPTURE",
                    "Duplicate captured payment arrived for already funded order.",
                    effectiveActor,
                    cleanActor,
                    correlationId,
                    dbNow);
        }

        OrderCaptureConfirmationOutcome confirmation =
                orderConfirmationPort.confirmActiveOrRecoverLateCapture(new OrderCaptureConfirmationCommand(
                        tx.tenantId(),
                        attempt.orderId(),
                        tx.amountPaise(),
                        tx.currency(),
                        attempt.id(),
                        tx.providerPaymentId(),
                        effectiveActor,
                        cleanActor,
                        correlationId));

        if (confirmation instanceof OrderCaptureConfirmationOutcome.Confirmed confirmed) {
            return handleConfirmedOutcome(attempt, tx, confirmed, effectiveActor, cleanActor, correlationId, dbNow);
        }
        if (confirmation instanceof OrderCaptureConfirmationOutcome.AlreadyConfirmed) {
            return markDuplicateExcessCapture(
                    attempt,
                    tx,
                    "ORDER_ALREADY_CONFIRMED_EXCESS_CAPTURE",
                    "Captured payment arrived on an already confirmed order.",
                    effectiveActor,
                    cleanActor,
                    correlationId,
                    dbNow);
        }
        if (confirmation instanceof OrderCaptureConfirmationOutcome.InsufficientStock insufficient) {
            // OrderConfirmationService already set orders.exception_flag = true and audited the failure.
            return persistRefundHandoffAndOutcome(
                    attempt,
                    tx,
                    CommercialProcessingStatus.REFUND_REQUIRED,
                    "LATE_CAPTURE_INSUFFICIENT_STOCK",
                    insufficient.safeReason(),
                    false,
                    effectiveActor,
                    cleanActor,
                    correlationId,
                    dbNow);
        }
        OrderCaptureConfirmationOutcome.IneligibleState ineligible =
                (OrderCaptureConfirmationOutcome.IneligibleState) confirmation;
        return markRefundRequired(
                attempt,
                tx,
                ineligible.reasonCode(),
                ineligible.safeReason(),
                effectiveActor,
                cleanActor,
                correlationId,
                dbNow);
    }

    private CaptureProcessingResult validateCommercialPreconditions(
            PaymentAttempt attempt,
            PaymentTransaction tx,
            String observedAccountId,
            PaymentMode observedMode,
            ActorType effectiveActor,
            String cleanActor,
            String correlationId,
            Instant dbNow) {
        if ("CURRENCY_MISMATCH".equals(tx.exceptionCode())) {
            return markRefundRequired(
                    attempt,
                    tx,
                    "CURRENCY_MISMATCH",
                    tx.exceptionReason(),
                    effectiveActor,
                    cleanActor,
                    correlationId,
                    dbNow);
        }
        if (observedAccountId != null && !observedAccountId.equals(attempt.expectedExternalAccountId())) {
            return markRefundRequired(
                    attempt,
                    tx,
                    "ACCOUNT_MISMATCH",
                    "Captured payment external account ID mismatches attempt merchant account.",
                    effectiveActor,
                    cleanActor,
                    correlationId,
                    dbNow);
        }
        if (observedMode != null && observedMode != attempt.mode()) {
            return markRefundRequired(
                    attempt,
                    tx,
                    "MODE_MISMATCH",
                    "Captured payment mode mismatches attempt execution mode.",
                    effectiveActor,
                    cleanActor,
                    correlationId,
                    dbNow);
        }
        if (tx.amountPaise() != attempt.expectedAmountPaise()) {
            return markRefundRequired(
                    attempt,
                    tx,
                    "AMOUNT_MISMATCH",
                    "Captured payment amount differs from expected order grand total.",
                    effectiveActor,
                    cleanActor,
                    correlationId,
                    dbNow);
        }
        return null;
    }

    private CaptureProcessingResult handleConfirmedOutcome(
            PaymentAttempt attempt,
            PaymentTransaction tx,
            OrderCaptureConfirmationOutcome.Confirmed confirmed,
            ActorType effectiveActor,
            String cleanActor,
            String correlationId,
            Instant dbNow) {
        CommercialProcessingStatus status = confirmed.lateCaptureRecovered()
                ? CommercialProcessingStatus.LATE_CAPTURE_RECOVERED
                : CommercialProcessingStatus.CONFIRMED_ORDER;
        transactionRepository.updateCommercialOutcome(
                tx.tenantId(), tx.id(), tx.version(), status, null, null, dbNow, dbNow);
        PaymentTransaction finalized =
                transactionRepository.findById(tx.tenantId(), tx.id()).orElseThrow();

        Map<String, Object> meta = baseTxMetadata(attempt, finalized);
        meta.put("lateCaptureRecovered", confirmed.lateCaptureRecovered());
        meta.put("couponOverageApplied", confirmed.couponOverageApplied());
        auditRecorder.recordTenant(new TenantAuditEntry(
                tx.tenantId(),
                cleanActor,
                effectiveActor,
                null,
                confirmed.lateCaptureRecovered() ? "PAYMENT_LATE_CAPTURE_RECOVERED" : "PAYMENT_CAPTURE_CONFIRMED",
                "payment_transaction:" + finalized.id(),
                AuditResult.SUCCESS,
                meta,
                dbNow,
                correlationId));
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tx.tenantId(),
                UUID.randomUUID(),
                "PaymentTransaction",
                finalized.id().toString(),
                finalized.version(),
                EVENT_PAYMENTS_CAPTURED,
                1,
                meta,
                dbNow,
                null));
        incrementMetric("capture", confirmed.lateCaptureRecovered() ? "late_recovered" : "confirmed");
        return new CaptureProcessingResult(
                true, attempt, finalized, true, confirmed.lateCaptureRecovered(), false, false);
    }

    private CaptureProcessingResult markDuplicateExcessCapture(
            PaymentAttempt attempt,
            PaymentTransaction tx,
            String reasonCode,
            String reason,
            ActorType actorType,
            String actorId,
            String correlationId,
            Instant dbNow) {
        return persistRefundHandoffAndOutcome(
                attempt,
                tx,
                CommercialProcessingStatus.DUPLICATE_EXCESS_CAPTURE,
                reasonCode,
                reason,
                true,
                actorType,
                actorId,
                correlationId,
                dbNow);
    }

    private CaptureProcessingResult markRefundRequired(
            PaymentAttempt attempt,
            PaymentTransaction tx,
            String reasonCode,
            String reason,
            ActorType actorType,
            String actorId,
            String correlationId,
            Instant dbNow) {
        return persistRefundHandoffAndOutcome(
                attempt,
                tx,
                CommercialProcessingStatus.REFUND_REQUIRED,
                reasonCode,
                reason,
                true,
                actorType,
                actorId,
                correlationId,
                dbNow);
    }

    private CaptureProcessingResult persistRefundHandoffAndOutcome(
            PaymentAttempt attempt,
            PaymentTransaction tx,
            CommercialProcessingStatus status,
            String reasonCode,
            String reason,
            boolean markOrderException,
            ActorType actorType,
            String actorId,
            String correlationId,
            Instant dbNow) {
        String safeCode = SafeMetadataSanitizer.sanitizeSummary(reasonCode, 64);
        String safeReason = SafeMetadataSanitizer.sanitizeSummary(reason, 255);
        if (markOrderException) {
            orderConfirmationPort.markOrderPaymentException(
                    tx.tenantId(), attempt.orderId(), safeReason, actorType, actorId, correlationId);
        }

        transactionRepository.updateCommercialOutcome(
                tx.tenantId(), tx.id(), tx.version(), status, safeCode, safeReason, dbNow, dbNow);
        PaymentTransaction finalized =
                transactionRepository.findById(tx.tenantId(), tx.id()).orElseThrow();

        long remainingPaise = refundCommitmentService.remainingRefundablePaiseInTx(tx.tenantId(), finalized.id());
        if (remainingPaise <= 0L) {
            Map<String, Object> meta = baseTxMetadata(attempt, finalized);
            meta.put("reasonCode", safeCode);
            auditRecorder.recordTenant(new TenantAuditEntry(
                    tx.tenantId(),
                    actorId,
                    actorType,
                    null,
                    "PAYMENT_REFUND_COVERED_EXTERNALLY",
                    "payment_transaction:" + finalized.id(),
                    AuditResult.SUCCESS,
                    meta,
                    dbNow,
                    correlationId));
            incrementMetric("capture", "externally_refunded");
            return new CaptureProcessingResult(true, attempt, finalized, false, false, true, false);
        }

        long requestedAmount = Math.min(finalized.amountPaise(), remainingPaise);
        RefundRecord refund = refundCommitmentService
                .commitRefundObligationInTx(new ReserveRefundCommitmentCommand(
                        tx.tenantId(),
                        attempt.orderId(),
                        finalized.id(),
                        RefundChannel.GATEWAY,
                        "capture-refund:" + finalized.id(),
                        requestedAmount,
                        finalized.currency(),
                        safeCode,
                        safeReason,
                        SYSTEM_REFUND_INITIATOR,
                        8,
                        dbNow))
                .refund();

        Map<String, Object> meta = baseTxMetadata(attempt, finalized);
        meta.put("refundId", refund.id().toString());
        meta.put("refundStatus", refund.status().name());
        meta.put("reasonCode", safeCode);
        auditRecorder.recordTenant(new TenantAuditEntry(
                tx.tenantId(),
                actorId,
                actorType,
                null,
                "PAYMENT_REFUND_OBLIGATION_CREATED",
                "refund:" + refund.id(),
                AuditResult.FAILURE,
                meta,
                dbNow,
                correlationId));
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tx.tenantId(),
                UUID.randomUUID(),
                "Refund",
                refund.id().toString(),
                refund.version(),
                EVENT_PAYMENTS_REFUND_REQUIRED,
                1,
                meta,
                dbNow,
                null));
        incrementMetric(
                "capture",
                status == CommercialProcessingStatus.DUPLICATE_EXCESS_CAPTURE ? "duplicate_excess" : "refund_required");
        return new CaptureProcessingResult(true, attempt, finalized, false, false, true, false);
    }

    private PaymentTransaction recordIgnoredNonCaptureTx(
            ProcessPaymentObservationCommand cmd,
            PaymentAttempt attempt,
            PaymentTransactionType txType,
            Instant dbNow) {
        if (cmd.providerPaymentId() == null || cmd.providerPaymentId().isBlank()) {
            return null;
        }
        String normalizedCurrency =
                cmd.currency() == null ? "INR" : cmd.currency().trim().toUpperCase();
        PaymentTransaction candidate = new PaymentTransaction(
                UUID.randomUUID(),
                cmd.tenantId(),
                attempt.orderId(),
                attempt.id(),
                attempt.connectionId(),
                attempt.expectedExternalAccountId(),
                cmd.mode() != null ? cmd.mode() : attempt.mode(),
                attempt.provider(),
                cmd.providerOrderId() != null ? cmd.providerOrderId() : attempt.providerOrderId(),
                cmd.providerPaymentId(),
                txType,
                cmd.amountPaise() > 0 ? cmd.amountPaise() : attempt.expectedAmountPaise(),
                "INR".equals(normalizedCurrency) ? "INR" : attempt.currency(),
                SafeMetadataSanitizer.sanitizeSummary(cmd.providerPaymentStatus(), 32),
                cmd.signatureVerified(),
                cmd.source(),
                cmd.providerEventId(),
                CommercialProcessingStatus.IGNORED_NON_CAPTURE,
                null,
                null,
                cmd.occurredAt() != null ? cmd.occurredAt() : dbNow,
                dbNow,
                null,
                0L,
                null,
                0,
                null,
                1L,
                dbNow,
                dbNow);
        return transactionRepository.insertIfAbsent(candidate).transaction();
    }

    private Optional<PaymentAttempt> resolveAndLockAttempt(ProcessPaymentObservationCommand cmd) {
        if (cmd.attemptId() != null) {
            return attemptRepository.lockByIdForUpdate(cmd.tenantId(), cmd.attemptId());
        }
        if (cmd.connectionId() != null && cmd.providerOrderId() != null) {
            Optional<PaymentAttempt> found =
                    attemptRepository.findByProviderOrderId(cmd.tenantId(), cmd.connectionId(), cmd.providerOrderId());
            if (found.isPresent()) {
                return attemptRepository.lockByIdForUpdate(
                        cmd.tenantId(), found.get().id());
            }
        }
        return Optional.empty();
    }

    private Instant resolveNow(UUID tenantId) {
        Instant dbNow = connectionRepository.dbClockNow(tenantId);
        return dbNow != null ? dbNow : clock.instant();
    }

    private static boolean isCapturedObservation(ProcessPaymentObservationCommand cmd) {
        return cmd.captured() || "captured".equalsIgnoreCase(cmd.providerPaymentStatus());
    }

    private static boolean isPendingOrInitiating(PaymentAttemptState state) {
        return state == PaymentAttemptState.CREATED
                || state == PaymentAttemptState.INITIATING
                || state == PaymentAttemptState.PENDING;
    }

    private static boolean isBeforeState(PaymentAttemptState current, PaymentAttemptState target) {
        return isPendingOrInitiating(current) && target == PaymentAttemptState.AUTHORIZED;
    }

    private static CaptureProcessingResult toResult(PaymentAttempt attempt, PaymentTransaction tx, boolean replay) {
        return new CaptureProcessingResult(
                true,
                attempt,
                tx,
                tx.commercialStatus().isOrderConfirmed(),
                tx.commercialStatus() == CommercialProcessingStatus.LATE_CAPTURE_RECOVERED,
                tx.commercialStatus().requiresRefund(),
                replay);
    }

    private static Map<String, Object> baseTxMetadata(PaymentAttempt attempt, PaymentTransaction tx) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("orderId", attempt.orderId().toString());
        meta.put("attemptId", attempt.id().toString());
        meta.put("paymentTransactionId", tx.id().toString());
        meta.put("providerOrderId", tx.providerOrderId());
        meta.put("providerPaymentId", tx.providerPaymentId());
        meta.put("commercialStatus", tx.commercialStatus().name());
        meta.put("amountPaise", tx.amountPaise());
        return meta;
    }

    private static ActorType normalizeActor(ActorType actorType) {
        return actorType == null || actorType == ActorType.ANONYMOUS ? ActorType.SYSTEM : actorType;
    }

    private static String normalizeActorId(String actorId) {
        return actorId == null || actorId.isBlank() ? "system:payment-capture" : actorId.trim();
    }

    private void incrementMetric(String stage, String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.payments.capture.operations", "stage", stage, "outcome", outcome)
                    .increment();
        }
    }

    private record RecordedCaptureStage(PaymentAttempt attempt, PaymentTransaction transaction) {}
}
