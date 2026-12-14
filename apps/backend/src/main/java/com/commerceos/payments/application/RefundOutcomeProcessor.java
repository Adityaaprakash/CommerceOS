package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderCreditNotePort;
import com.commerceos.orders.application.OrderCreditNotePort.IssueCreditNotesCommand;
import com.commerceos.orders.application.OrderCreditNotePort.IssuedCreditNotes;
import com.commerceos.orders.application.OrderRefundPort;
import com.commerceos.orders.application.OrderRefundPort.OrderRefundSettlementCommand;
import com.commerceos.orders.application.OrderRefundPort.SettledRefundItem;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.CreditNoteItemTarget;
import com.commerceos.payments.application.PaymentProviderPort.ProviderRefundSummary;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionType;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundExecutionStage;
import com.commerceos.payments.domain.RefundItem;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundItemJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Single authoritative refund outcome processor shared across direct gateway execution,
 * reconciliation polling, and signed Razorpay refund webhooks. Enforces monotonic state transitions,
 * cumulative balance verification, conflicting terminal state escalation, and external refund
 * evidence accounting.
 */
@Service
public class RefundOutcomeProcessor {

    private static final Duration DEFAULT_PENDING_POLL_DELAY = Duration.ofSeconds(60);

    private final TenantTransactionExecutor tenantTxExecutor;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final RefundRecordJdbcRepository refundRepository;
    private final RefundItemJdbcRepository refundItemRepository;
    private final OrderRefundPort orderRefundPort;
    private final OrderCreditNotePort orderCreditNotePort;
    private final PaymentConnectionJdbcRepository connectionRepository;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final MeterRegistry meterRegistry;

    public RefundOutcomeProcessor(
            TenantTransactionExecutor tenantTxExecutor,
            PaymentTransactionJdbcRepository transactionRepository,
            RefundRecordJdbcRepository refundRepository,
            RefundItemJdbcRepository refundItemRepository,
            OrderRefundPort orderRefundPort,
            OrderCreditNotePort orderCreditNotePort,
            PaymentConnectionJdbcRepository connectionRepository,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.refundRepository = Objects.requireNonNull(refundRepository, "refundRepository must not be null");
        this.refundItemRepository =
                Objects.requireNonNull(refundItemRepository, "refundItemRepository must not be null");
        this.orderRefundPort = Objects.requireNonNull(orderRefundPort, "orderRefundPort must not be null");
        this.orderCreditNotePort = Objects.requireNonNull(orderCreditNotePort, "orderCreditNotePort must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public record OutcomeApplyResult(
            boolean matched, boolean fenced, boolean changed, RefundRecord refund, boolean exceptionRecorded) {
        static OutcomeApplyResult fencedResult() {
            return new OutcomeApplyResult(true, true, false, null, false);
        }

        static OutcomeApplyResult unmatched() {
            return new OutcomeApplyResult(false, false, false, null, false);
        }
    }

    public OutcomeApplyResult applyProviderSummaryWithFence(
            UUID tenantId,
            UUID refundId,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            ProviderRefundSummary summary,
            ActorType actorType,
            String actorId,
            String correlationId) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            RefundRecord snapshot =
                    refundRepository.findById(tenantId, refundId).orElse(null);
            if (snapshot == null) {
                return OutcomeApplyResult.unmatched();
            }
            // Global lock ordering: tenants -> orders -> payment_transactions -> refunds -> invoices
            lockOrderFirst(tenantId, snapshot.orderId());
            PaymentTransaction tx = snapshot.paymentTransactionId() == null
                    ? null
                    : transactionRepository
                            .lockByIdForUpdate(tenantId, snapshot.paymentTransactionId())
                            .orElse(null);
            RefundRecord current =
                    refundRepository.lockByIdForUpdate(tenantId, refundId).orElse(null);
            if (current == null) {
                return OutcomeApplyResult.unmatched();
            }
            if (!Objects.equals(expectedLeaseOwner, current.leaseOwner())
                    || expectedLeaseGeneration != current.leaseGeneration()) {
                return OutcomeApplyResult.fencedResult();
            }
            if (tx == null) {
                return markManualExceptionWithLock(
                        current,
                        expectedLeaseOwner,
                        expectedLeaseGeneration,
                        "MISSING_PAYMENT_TRANSACTION",
                        "Associated payment transaction missing during refund resolution.",
                        RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE,
                        dbNow,
                        actorType,
                        actorId,
                        correlationId);
            }
            return applyLockedSummary(
                    tx,
                    current,
                    summary,
                    expectedLeaseOwner,
                    expectedLeaseGeneration,
                    dbNow,
                    actorType,
                    actorId,
                    correlationId);
        });
    }

    public OutcomeApplyResult processRefundWebhookObservation(
            UUID tenantId,
            UUID connectionId,
            PaymentMode mode,
            String externalAccountId,
            ProviderRefundSummary summary,
            ActorType actorType,
            String actorId,
            String correlationId) {
        if (summary == null || summary.providerRefundId() == null || summary.providerPaymentId() == null) {
            return OutcomeApplyResult.unmatched();
        }
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            Optional<PaymentTransaction> foundTx = transactionRepository.findByDedupKey(
                    tenantId, connectionId, summary.providerPaymentId(), PaymentTransactionType.CAPTURE);
            if (foundTx.isEmpty()) {
                return OutcomeApplyResult.unmatched();
            }
            // Global lock ordering: tenants -> orders -> payment_transactions -> refunds -> invoices
            lockOrderFirst(tenantId, foundTx.get().orderId());
            PaymentTransaction tx = transactionRepository
                    .lockByIdForUpdate(tenantId, foundTx.get().id())
                    .orElseThrow();
            if (tx.mode() != mode || !tx.expectedExternalAccountId().equals(externalAccountId)) {
                return OutcomeApplyResult.unmatched();
            }

            Optional<RefundRecord> matchedRefund = resolveLocalRefundForWebhook(tenantId, connectionId, summary);
            if (matchedRefund.isPresent()) {
                RefundRecord locked = refundRepository
                        .lockByIdForUpdate(tenantId, matchedRefund.get().id())
                        .orElseThrow();
                return applyLockedSummary(tx, locked, summary, null, null, dbNow, actorType, actorId, correlationId);
            }
            return recordExternalProviderRefundInTx(tx, summary, dbNow, actorType, actorId, correlationId);
        });
    }

    private void lockOrderFirst(UUID tenantId, UUID orderId) {
        if (orderId != null) {
            orderRefundPort.lockOrderRefundContext(tenantId, orderId);
        }
    }

    private Optional<RefundRecord> resolveLocalRefundForWebhook(
            UUID tenantId, UUID connectionId, ProviderRefundSummary summary) {
        Optional<RefundRecord> byProviderId =
                refundRepository.findByProviderRefundId(tenantId, connectionId, summary.providerRefundId());
        if (byProviderId.isPresent()) {
            return byProviderId;
        }
        if (summary.receipt() != null && !summary.receipt().isBlank()) {
            return refundRepository.findByProviderReceipt(tenantId, connectionId, summary.receipt());
        }
        return Optional.empty();
    }

    private OutcomeApplyResult applyLockedSummary(
            PaymentTransaction tx,
            RefundRecord current,
            ProviderRefundSummary summary,
            String expectedOwner,
            Long expectedGen,
            Instant dbNow,
            ActorType actorType,
            String actorId,
            String correlationId) {
        String mismatch = detectSummaryMismatch(current, summary);
        if (mismatch != null) {
            return markManualExceptionWithLock(
                    current,
                    expectedOwner,
                    expectedGen,
                    "PROVIDER_REFUND_MISMATCH",
                    mismatch,
                    RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE,
                    dbNow,
                    actorType,
                    actorId,
                    correlationId);
        }

        TargetMapping mapped = mapProviderStatus(summary.status());
        if (mapped == null) {
            return markManualExceptionWithLock(
                    current,
                    expectedOwner,
                    expectedGen,
                    "UNKNOWN_PROVIDER_REFUND_STATUS",
                    "Unrecognized provider refund status: " + summary.status(),
                    RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE,
                    dbNow,
                    actorType,
                    actorId,
                    correlationId);
        }

        OutcomeApplyResult monotonicResult = handleMonotonicityGuard(
                current, summary, mapped, expectedOwner, expectedGen, dbNow, actorType, actorId, correlationId);
        if (monotonicResult != null) {
            return monotonicResult;
        }

        if (mapped.status() != RefundStatus.FAILED) {
            long otherCommitted =
                    refundRepository.sumCommittedAmountExcludingRefund(tx.tenantId(), tx.id(), current.id());
            if (otherCommitted + current.amountPaise() > tx.amountPaise()) {
                return markManualExceptionWithLock(
                        current,
                        expectedOwner,
                        expectedGen,
                        "REFUND_LIMIT_EXCEEDED",
                        "Cumulative committed refunds would exceed captured payment amount.",
                        RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE,
                        dbNow,
                        actorType,
                        actorId,
                        correlationId);
            }
        }

        return persistStatusPromotion(
                current, summary, mapped, expectedOwner, expectedGen, dbNow, actorType, actorId, correlationId);
    }

    private OutcomeApplyResult handleMonotonicityGuard(
            RefundRecord current,
            ProviderRefundSummary summary,
            TargetMapping mapped,
            String expectedOwner,
            Long expectedGen,
            Instant dbNow,
            ActorType actorType,
            String actorId,
            String correlationId) {
        if (current.status() == RefundStatus.SUCCEEDED) {
            if (mapped.status() == RefundStatus.FAILED) {
                return markManualExceptionWithLock(
                        current,
                        expectedOwner,
                        expectedGen,
                        "CONFLICTING_TERMINAL_FAILURE",
                        "Provider reported failed refund after verified processed completion.",
                        RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE,
                        dbNow,
                        actorType,
                        actorId,
                        correlationId);
            }
            return new OutcomeApplyResult(true, false, false, current, current.exceptionRequired());
        }
        if (current.status() == RefundStatus.FAILED && current.outcomeUncertainty() == RefundOutcomeUncertainty.NONE) {
            if (mapped.status() == RefundStatus.FAILED) {
                return new OutcomeApplyResult(true, false, false, current, current.exceptionRequired());
            }
            return markManualExceptionWithLock(
                    current,
                    expectedOwner,
                    expectedGen,
                    "CONFLICTING_TERMINAL_RECOVERY",
                    "Provider reported active/processed refund after verified terminal failure.",
                    RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE,
                    dbNow,
                    actorType,
                    actorId,
                    correlationId);
        }
        return null;
    }

    private OutcomeApplyResult persistStatusPromotion(
            RefundRecord current,
            ProviderRefundSummary summary,
            TargetMapping mapped,
            String expectedOwner,
            Long expectedGen,
            Instant dbNow,
            ActorType actorType,
            String actorId,
            String correlationId) {
        Instant nextRetry = mapped.status() == RefundStatus.SUBMITTED ? dbNow.plus(DEFAULT_PENDING_POLL_DELAY) : null;
        Instant resolvedAt =
                (mapped.status() == RefundStatus.SUCCEEDED || mapped.status() == RefundStatus.FAILED) ? dbNow : null;
        String safeErrCode = mapped.status() == RefundStatus.FAILED ? summary.safeErrorCode() : null;
        String safeErrDesc = mapped.status() == RefundStatus.FAILED ? summary.safeErrorDescription() : null;
        String cleanProviderStatus = SafeMetadataSanitizer.sanitizeSummary(summary.status(), 32);

        int updated = expectedOwner != null
                ? refundRepository.applyLeaseFencedOutcome(
                        current.tenantId(),
                        current.id(),
                        expectedOwner,
                        expectedGen,
                        mapped.status(),
                        mapped.stage(),
                        RefundOutcomeUncertainty.NONE,
                        summary.providerRefundId(),
                        cleanProviderStatus,
                        current.isExternalObservation(),
                        current.attempts(),
                        nextRetry,
                        safeErrCode,
                        safeErrDesc,
                        dbNow,
                        resolvedAt,
                        dbNow)
                : refundRepository.applyLockedObservationOutcome(
                        current.tenantId(),
                        current.id(),
                        current.version(),
                        mapped.status(),
                        mapped.stage(),
                        RefundOutcomeUncertainty.NONE,
                        summary.providerRefundId(),
                        cleanProviderStatus,
                        current.isExternalObservation(),
                        nextRetry,
                        safeErrCode,
                        safeErrDesc,
                        dbNow,
                        resolvedAt,
                        dbNow);
        if (updated != 1) {
            return OutcomeApplyResult.fencedResult();
        }
        RefundRecord refreshed =
                refundRepository.findById(current.tenantId(), current.id()).orElseThrow();
        boolean statusChanged = current.status() != refreshed.status() || current.providerRefundId() == null;
        if (shouldSyncOrderEntitlements(current, refreshed)) {
            List<RefundItem> items = refundItemRepository.findByRefundId(refreshed.tenantId(), refreshed.id());
            syncOrderEntitlementsOnSettlement(refreshed, items, dbNow);
            issueCreditNotesOnSettlementInTx(refreshed, items, dbNow, actorType, actorId, correlationId);
        }
        if (statusChanged) {
            emitOutcomeAuditAndOutbox(refreshed, mapped.status(), dbNow, actorType, actorId, correlationId);
        }
        incrementMetric(mapped.status().name().toLowerCase(Locale.ROOT));
        return new OutcomeApplyResult(true, false, statusChanged, refreshed, refreshed.exceptionRequired());
    }

    private static boolean shouldSyncOrderEntitlements(RefundRecord previous, RefundRecord current) {
        if (previous.status() == current.status() || current.outcomeUncertainty() != RefundOutcomeUncertainty.NONE) {
            return false;
        }
        return current.status() == RefundStatus.SUCCEEDED || current.status() == RefundStatus.FAILED;
    }

    private void syncOrderEntitlementsOnSettlement(RefundRecord refreshed, List<RefundItem> items, Instant dbNow) {
        if (items.isEmpty() && refreshed.returnRequestId() == null) {
            return;
        }
        List<SettledRefundItem> settled = items.stream()
                .filter(i -> i.componentType() == RefundItemComponentType.ITEM)
                .map(i -> new SettledRefundItem(i.orderItemId(), i.returnResolutionObligationId(), i.quantity()))
                .toList();
        orderRefundPort.finalizeOrReleaseRefundOrderEffectsInTx(new OrderRefundSettlementCommand(
                refreshed.tenantId(),
                refreshed.orderId(),
                refreshed.id(),
                refreshed.returnRequestId(),
                refreshed.status() == RefundStatus.SUCCEEDED,
                settled,
                dbNow));
    }

    private void issueCreditNotesOnSettlementInTx(
            RefundRecord refund,
            List<RefundItem> items,
            Instant dbNow,
            ActorType actorType,
            String actorId,
            String correlationId) {
        if (refund.status() != RefundStatus.SUCCEEDED || refund.outcomeUncertainty() != RefundOutcomeUncertainty.NONE) {
            return;
        }
        IssuedCreditNotes issued = orderCreditNotePort.issueCreditNotesForRefundInTx(
                buildCreditNoteCommand(refund, items, actorType, actorId, correlationId, dbNow));
        if (!issued.creditNoteIds().isEmpty() && TransactionSynchronizationManager.isSynchronizationActive()) {
            UUID tenantId = refund.tenantId();
            List<UUID> creditNoteIds = issued.creditNoteIds();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    orderCreditNotePort.ensureCreditNotePdfsReady(tenantId, creditNoteIds);
                }
            });
        }
    }

    static IssueCreditNotesCommand buildCreditNoteCommand(
            RefundRecord refund,
            List<RefundItem> items,
            ActorType actorType,
            String actorId,
            String correlationId,
            Instant dbNow) {
        List<CreditNoteItemTarget> itemTargets = items.stream()
                .filter(i -> i.componentType() == RefundItemComponentType.ITEM && i.orderItemId() != null)
                .map(i -> new CreditNoteItemTarget(i.orderItemId(), i.quantity(), i.amountPaise()))
                .toList();
        long shipping = items.stream()
                .filter(i -> i.componentType() == RefundItemComponentType.SHIPPING)
                .mapToLong(RefundItem::amountPaise)
                .sum();
        long codFee = items.stream()
                .filter(i -> i.componentType() == RefundItemComponentType.COD_FEE)
                .mapToLong(RefundItem::amountPaise)
                .sum();
        long adjustment = items.stream()
                .filter(i -> i.componentType() == RefundItemComponentType.ORDER_ADJUSTMENT)
                .mapToLong(RefundItem::amountPaise)
                .sum();
        return new IssueCreditNotesCommand(
                refund.tenantId(),
                refund.orderId(),
                refund.id(),
                refund.operationKey(),
                refund.amountPaise(),
                refund.refundChannel().name(),
                refund.reasonCode(),
                refund.reason(),
                actorType,
                actorId,
                correlationId,
                itemTargets,
                shipping,
                codFee,
                adjustment,
                dbNow);
    }

    private OutcomeApplyResult recordExternalProviderRefundInTx(
            PaymentTransaction tx,
            ProviderRefundSummary summary,
            Instant dbNow,
            ActorType actorType,
            String actorId,
            String correlationId) {
        TargetMapping mapped = mapProviderStatus(summary.status());
        RefundStatus status = mapped != null ? mapped.status() : RefundStatus.SUBMITTED;
        long otherCommitted = refundRepository.sumCommittedAmountForTransaction(tx.tenantId(), tx.id());
        boolean exceeds = status != RefundStatus.FAILED && (otherCommitted + summary.amountPaise() > tx.amountPaise());
        String reasonCode = exceeds ? "EXTERNAL_REFUND_EXCEEDS_BALANCE" : "EXTERNAL_REFUND_OBSERVED";
        String reason = "Externally initiated provider refund " + summary.providerRefundId() + " observed.";

        RefundRecord observed = new RefundRecord(
                UUID.randomUUID(),
                tx.tenantId(),
                tx.orderId(),
                tx.id(),
                tx.connectionId(),
                tx.providerPaymentId(),
                tx.mode(),
                tx.expectedExternalAccountId(),
                RefundChannel.GATEWAY,
                "external-refund:" + tx.connectionId() + ":" + summary.providerRefundId(),
                null,
                summary.providerRefundId(),
                summary.amountPaise(),
                "INR",
                status,
                RefundExecutionStage.MANUAL_REVIEW_REQUIRED,
                exceeds ? RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE : RefundOutcomeUncertainty.NONE,
                SafeMetadataSanitizer.sanitizeSummary(summary.status(), 32),
                true,
                reasonCode,
                SafeMetadataSanitizer.sanitizeSummary(reason, 255),
                RefundRecord.EXTERNAL_PROVIDER_INITIATOR,
                0,
                1,
                null,
                null,
                0L,
                null,
                exceeds ? "EXTERNAL_REFUND_EXCEEDS_BALANCE" : null,
                exceeds ? SafeMetadataSanitizer.sanitizeSummary(reason, 255) : null,
                dbNow,
                (status == RefundStatus.SUCCEEDED || status == RefundStatus.FAILED) ? dbNow : null,
                1L,
                dbNow,
                dbNow);

        RefundRecordJdbcRepository.InsertOutcome inserted = refundRepository.insertIfAbsent(observed);
        if (inserted.inserted()) {
            emitOutcomeAuditAndOutbox(
                    inserted.refund(),
                    "PAYMENT_EXTERNAL_REFUND_OBSERVED",
                    "payments.refund_external_observed.v1",
                    AuditResult.SUCCESS,
                    dbNow,
                    actorType,
                    actorId,
                    correlationId);
            incrementMetric("external_observed");
        }
        return new OutcomeApplyResult(true, false, inserted.inserted(), inserted.refund(), true);
    }

    private OutcomeApplyResult markManualExceptionWithLock(
            RefundRecord current,
            String expectedOwner,
            Long expectedGen,
            String code,
            String reason,
            RefundOutcomeUncertainty uncertainty,
            Instant dbNow,
            ActorType actorType,
            String actorId,
            String correlationId) {
        RefundStatus preservedStatus =
                current.status() == RefundStatus.SUCCEEDED || current.status() == RefundStatus.FAILED
                        ? current.status()
                        : RefundStatus.SUBMITTED;
        String safeCode = SafeMetadataSanitizer.sanitizeSummary(code, 64);
        String safeReason = SafeMetadataSanitizer.sanitizeSummary(reason, 255);
        int updated = expectedOwner != null
                ? refundRepository.applyLeaseFencedOutcome(
                        current.tenantId(),
                        current.id(),
                        expectedOwner,
                        expectedGen,
                        preservedStatus,
                        RefundExecutionStage.MANUAL_REVIEW_REQUIRED,
                        uncertainty,
                        null,
                        null,
                        true,
                        current.attempts(),
                        null,
                        safeCode,
                        safeReason,
                        dbNow,
                        null,
                        dbNow)
                : refundRepository.applyLockedObservationOutcome(
                        current.tenantId(),
                        current.id(),
                        current.version(),
                        preservedStatus,
                        RefundExecutionStage.MANUAL_REVIEW_REQUIRED,
                        uncertainty,
                        null,
                        null,
                        true,
                        null,
                        safeCode,
                        safeReason,
                        dbNow,
                        null,
                        dbNow);
        if (updated != 1) {
            return OutcomeApplyResult.fencedResult();
        }
        RefundRecord refreshed =
                refundRepository.findById(current.tenantId(), current.id()).orElseThrow();
        emitOutcomeAuditAndOutbox(
                refreshed,
                "PAYMENT_REFUND_EXCEPTION",
                "payments.refund_exception.v1",
                AuditResult.FAILURE,
                dbNow,
                actorType,
                actorId,
                correlationId);
        incrementMetric("exception");
        return new OutcomeApplyResult(true, false, true, refreshed, true);
    }

    private void emitOutcomeAuditAndOutbox(
            RefundRecord refund,
            RefundStatus status,
            Instant dbNow,
            ActorType actorType,
            String actorId,
            String correlationId) {
        String action = switch (status) {
            case SUCCEEDED -> "PAYMENT_REFUND_SUCCEEDED";
            case SUBMITTED -> "PAYMENT_REFUND_SUBMITTED";
            case FAILED -> "PAYMENT_REFUND_FAILED";
            case REQUESTED -> "PAYMENT_REFUND_REQUESTED";
        };
        String eventType = switch (status) {
            case SUCCEEDED -> "payments.refund_succeeded.v1";
            case SUBMITTED -> "payments.refund_submitted.v1";
            case FAILED -> "payments.refund_failed.v1";
            case REQUESTED -> "payments.refund_required.v1";
        };
        AuditResult result = status == RefundStatus.FAILED ? AuditResult.FAILURE : AuditResult.SUCCESS;
        emitOutcomeAuditAndOutbox(refund, action, eventType, result, dbNow, actorType, actorId, correlationId);
    }

    private void emitOutcomeAuditAndOutbox(
            RefundRecord refund,
            String action,
            String eventType,
            AuditResult auditResult,
            Instant dbNow,
            ActorType actorType,
            String actorId,
            String correlationId) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("refundId", refund.id().toString());
        meta.put("orderId", refund.orderId().toString());
        if (refund.paymentTransactionId() != null) {
            meta.put("paymentTransactionId", refund.paymentTransactionId().toString());
        }
        if (refund.providerRefundId() != null) {
            meta.put("providerRefundId", refund.providerRefundId());
        }
        meta.put("amountPaise", refund.amountPaise());
        meta.put("status", refund.status().name());
        meta.put("executionStage", refund.executionStage().name());
        meta.put("outcomeUncertainty", refund.outcomeUncertainty().name());

        auditRecorder.recordTenant(new TenantAuditEntry(
                refund.tenantId(),
                actorId != null ? actorId : "system:refund-processor",
                actorType != null ? actorType : ActorType.SYSTEM,
                null,
                action,
                "refund:" + refund.id(),
                auditResult,
                meta,
                dbNow,
                correlationId));
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                refund.tenantId(),
                UUID.randomUUID(),
                "Refund",
                refund.id().toString(),
                refund.version(),
                eventType,
                1,
                meta,
                dbNow,
                null));
    }

    private static String detectSummaryMismatch(RefundRecord current, ProviderRefundSummary summary) {
        if (summary.providerRefundId() == null || summary.providerRefundId().isBlank()) {
            return "Provider refund response omitted provider refund ID.";
        }
        if (current.providerRefundId() != null && !current.providerRefundId().equals(summary.providerRefundId())) {
            return "Conflicting provider refund ID observed (" + summary.providerRefundId() + ").";
        }
        if (current.providerPaymentId() != null && !current.providerPaymentId().equals(summary.providerPaymentId())) {
            return "Provider refund payment ID mismatched expected captured payment.";
        }
        return detectMoneyOrReceiptMismatch(current, summary);
    }

    private static String detectMoneyOrReceiptMismatch(RefundRecord current, ProviderRefundSummary summary) {
        if (summary.amountPaise() != current.amountPaise()) {
            return "Provider refund amount (" + summary.amountPaise() + ") mismatched obligation ("
                    + current.amountPaise() + ").";
        }
        if (summary.currency() == null || !current.currency().equalsIgnoreCase(summary.currency())) {
            return "Provider refund currency mismatched expected currency.";
        }
        if (summary.receipt() != null
                && current.providerReceipt() != null
                && !current.providerReceipt().equals(summary.receipt())) {
            return "Provider refund receipt mismatched persisted correlation.";
        }
        return null;
    }

    private static TargetMapping mapProviderStatus(String rawStatus) {
        if (rawStatus == null) {
            return null;
        }
        return switch (rawStatus.trim().toLowerCase(Locale.ROOT)) {
            case "processed" -> new TargetMapping(RefundStatus.SUCCEEDED, RefundExecutionStage.COMPLETED);
            case "pending", "created" ->
                new TargetMapping(RefundStatus.SUBMITTED, RefundExecutionStage.PROVIDER_PENDING);
            case "failed" -> new TargetMapping(RefundStatus.FAILED, RefundExecutionStage.DEFINITIVELY_FAILED);
            default -> null;
        };
    }

    private void incrementMetric(String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.payments.refund.outcomes", "outcome", outcome)
                    .increment();
        }
    }

    private record TargetMapping(RefundStatus status, RefundExecutionStage stage) {}
}
