package com.commerceos.payments.application;

import com.commerceos.payments.application.PaymentCaptureProcessor.CaptureProcessingResult;
import com.commerceos.payments.application.PaymentCaptureProcessor.ProcessPaymentObservationCommand;
import com.commerceos.payments.application.PaymentProviderPort.FetchOrderPaymentsOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FindOrdersOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderOrderSummary;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.application.RefundExecutionService.RefundCycleOutcome;
import com.commerceos.payments.domain.PaymentAttempt;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionSource;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.persistence.PaymentAttemptJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.WebhookEventJdbcRepository;
import com.commerceos.payments.internal.persistence.WebhookEventJdbcRepository.BacklogStats;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Durable multi-tenant payment reconciliation engine recovering missed webhooks, stalled {@code
 * INITIATING} or {@code PENDING_PROCESSING} transactions, and Phase 6B {@code CAPTURED} attempts
 * across {@code ACTIVE} and {@code RESTRICTED} tenants with strict DB-fenced two-phase leases.
 */
@Service
public class PaymentReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciliationService.class);

    private final TenantTransactionExecutor tenantTxExecutor;
    private final WebhookProcessingService webhookProcessingService;
    private final WebhookEventJdbcRepository webhookRepository;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final PaymentAttemptJdbcRepository attemptRepository;
    private final PaymentConnectionJdbcRepository connectionRepository;
    private final PaymentEnvelopeCryptoService cryptoService;
    private final PaymentProviderPort providerPort;
    private final PaymentCaptureProcessor captureProcessor;
    private final RefundExecutionService refundExecutionService;
    private final AuditRecorder auditRecorder;
    private final PaymentProperties properties;
    private final MeterRegistry meterRegistry;
    private final AtomicLong lastWebhookBacklog = new AtomicLong(0L);
    private final AtomicLong lastOldestWebhookAgeSeconds = new AtomicLong(0L);
    private final AtomicLong lastPendingTxBacklog = new AtomicLong(0L);
    private final AtomicLong lastUnresolvedAttemptBacklog = new AtomicLong(0L);

    public PaymentReconciliationService(
            TenantTransactionExecutor tenantTxExecutor,
            WebhookProcessingService webhookProcessingService,
            WebhookEventJdbcRepository webhookRepository,
            PaymentTransactionJdbcRepository transactionRepository,
            PaymentAttemptJdbcRepository attemptRepository,
            PaymentConnectionJdbcRepository connectionRepository,
            PaymentEnvelopeCryptoService cryptoService,
            PaymentProviderPort providerPort,
            PaymentCaptureProcessor captureProcessor,
            RefundExecutionService refundExecutionService,
            AuditRecorder auditRecorder,
            PaymentProperties properties,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.webhookProcessingService =
                Objects.requireNonNull(webhookProcessingService, "webhookProcessingService must not be null");
        this.webhookRepository = Objects.requireNonNull(webhookRepository, "webhookRepository must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.attemptRepository = Objects.requireNonNull(attemptRepository, "attemptRepository must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.providerPort = Objects.requireNonNull(providerPort, "providerPort must not be null");
        this.captureProcessor = Objects.requireNonNull(captureProcessor, "captureProcessor must not be null");
        this.refundExecutionService =
                Objects.requireNonNull(refundExecutionService, "refundExecutionService must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        registerGauges();
    }

    public record ReconcileCycleOutcome(
            int webhooksProcessed,
            int webhooksFailed,
            int pendingTransactionsResolved,
            int attemptsClaimed,
            int attemptsRecoveredToCapture,
            int attemptsAuthorizedOrPending,
            int attemptsFailedOrExpired,
            int lookupFailuresRetried,
            int fencedSkips,
            RefundCycleOutcome refundOutcome) {}

    public ReconcileCycleOutcome reconcileTenant(UUID tenantId, String workerId, int batchLimit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(workerId, "workerId must not be null");
        int effectiveLimit = Math.max(1, batchLimit);

        recordTenantBacklogMetrics(tenantId);
        WebhookProcessingService.BatchOutcome webhookOutcome =
                webhookProcessingService.processDueEventsForTenant(tenantId, workerId, effectiveLimit);
        int pendingTxResolved = reconcilePendingTransactions(tenantId, workerId, effectiveLimit);
        AttemptSweepTotals attemptTotals = reconcileUnresolvedAttempts(tenantId, workerId, effectiveLimit);
        RefundCycleOutcome refundOutcome =
                refundExecutionService.executeAndReconcileForTenant(tenantId, workerId, effectiveLimit);

        incrementCounter("cycles", "completed");
        return new ReconcileCycleOutcome(
                webhookOutcome.processed(),
                webhookOutcome.failed(),
                pendingTxResolved,
                attemptTotals.claimed(),
                attemptTotals.recoveredCaptures(),
                attemptTotals.authorizedOrPending(),
                attemptTotals.failedOrExpired(),
                attemptTotals.retried(),
                attemptTotals.fenced(),
                refundOutcome);
    }

    private int reconcilePendingTransactions(UUID tenantId, String workerId, int batchLimit) {
        int maxAttempts = properties.reconciliation().maxRecoveryAttempts();
        List<PaymentTransaction> claimed = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            return transactionRepository.claimPendingTransactionsForReconciliation(
                    tenantId,
                    workerId,
                    dbNow.plus(properties.reconciliation().claimLeaseDuration()),
                    dbNow,
                    maxAttempts,
                    batchLimit);
        });

        int resolved = 0;
        for (PaymentTransaction tx : claimed) {
            try {
                CaptureProcessingResult result = captureProcessor.finalizePendingCaptureTransactionWithLeaseFence(
                        tenantId,
                        tx.id(),
                        workerId,
                        tx.leaseGeneration(),
                        ActorType.SYSTEM,
                        "reconcile-worker:" + workerId,
                        tx.providerPaymentId());
                if (result.matchedAttempt()
                        && result.transaction() != null
                        && result.transaction().commercialStatus().isTerminal()) {
                    resolved++;
                    if (result.orderConfirmed()) {
                        incrementCounter("recovered_captures", "pending_tx");
                    }
                }
            } catch (Exception ex) {
                log.warn(
                        "Failed pending capture transaction finalization tenant={} tx={}: {}",
                        tenantId,
                        tx.id(),
                        ex.getMessage());
                schedulePendingTxRetryWithFence(tenantId, tx, workerId, ex.getMessage());
            }
        }
        return resolved;
    }

    private void schedulePendingTxRetryWithFence(
            UUID tenantId, PaymentTransaction tx, String expectedLeaseOwner, String message) {
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            int nextAttempts = tx.reconcileAttempts() + 1;
            Instant nextRetryAt = dbNow.plusSeconds(Math.min(300L, 2L << Math.min(8, nextAttempts)));
            transactionRepository.scheduleReconcileRetryWithLeaseFence(
                    tenantId,
                    tx.id(),
                    expectedLeaseOwner,
                    tx.leaseGeneration(),
                    nextAttempts,
                    nextRetryAt,
                    "PENDING_TX_RETRY",
                    SafeMetadataSanitizer.sanitizeSummary(message, 255),
                    dbNow);
            return null;
        });
        incrementCounter("failures", "pending_tx_retry");
    }

    private AttemptSweepTotals reconcileUnresolvedAttempts(UUID tenantId, String workerId, int batchLimit) {
        int maxAttempts = properties.reconciliation().maxRecoveryAttempts();
        List<ClaimedAttemptPlan> plans = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            List<PaymentAttempt> claimed = attemptRepository.claimAttemptsForReconciliation(
                    tenantId,
                    workerId,
                    dbNow.plus(properties.reconciliation().claimLeaseDuration()),
                    dbNow,
                    maxAttempts,
                    batchLimit);
            Map<UUID, PaymentCredentialsPayload> credsByConnection = new LinkedHashMap<>();
            return claimed.stream()
                    .map(a -> buildClaimedPlan(tenantId, a, workerId, credsByConnection))
                    .toList();
        });

        int recoveredCaptures = 0;
        int authOrPending = 0;
        int failedOrExpired = 0;
        int retried = 0;
        int fenced = 0;

        for (ClaimedAttemptPlan plan : plans) {
            AttemptResolution resolution = reconcileSingleAttemptPlan(plan);
            switch (resolution) {
                case CAPTURED -> recoveredCaptures++;
                case AUTHORIZED_OR_PENDING -> authOrPending++;
                case FAILED_OR_EXPIRED -> failedOrExpired++;
                case RETRIED -> retried++;
                case FENCED -> fenced++;
            }
        }
        return new AttemptSweepTotals(plans.size(), recoveredCaptures, authOrPending, failedOrExpired, retried, fenced);
    }

    private ClaimedAttemptPlan buildClaimedPlan(
            UUID tenantId, PaymentAttempt attempt, String workerId, Map<UUID, PaymentCredentialsPayload> credsCache) {
        PaymentCredentialsPayload creds = credsCache.computeIfAbsent(attempt.connectionId(), connId -> {
            PaymentConnection conn = connectionRepository
                    .findById(tenantId, connId)
                    .orElseThrow(() -> new IllegalStateException("Connection missing for attempt " + attempt.id()));
            return cryptoService.decryptCredentials(
                    tenantId,
                    conn.id(),
                    conn.credentialVersion(),
                    conn.webhookSecretVersion(),
                    conn.mode(),
                    conn.encryptedCredentials(),
                    conn.encryptedWebhookSecret());
        });
        return new ClaimedAttemptPlan(attempt, creds, workerId);
    }

    private AttemptResolution reconcileSingleAttemptPlan(ClaimedAttemptPlan plan) {
        assertOutsideTransaction();
        PaymentAttempt attempt = plan.attempt();
        String providerOrderId = attempt.providerOrderId();

        if (providerOrderId == null) {
            FindOrdersOutcome receiptLookup =
                    providerPort.findOrdersByReceipt(attempt.mode(), plan.credentials(), attempt.localOperationKey());
            if (receiptLookup instanceof FindOrdersOutcome.LookupFailed failed) {
                return persistLookupRetryWithFence(plan, failed.safeCode(), failed.safeReason());
            }
            List<ProviderOrderSummary> exactMatches =
                    filterExactMatches(((FindOrdersOutcome.Found) receiptLookup).items(), attempt);
            if (exactMatches.size() > 1) {
                return applyOutcomeWithFence(
                        plan,
                        PaymentAttemptState.FAILED,
                        PaymentOutcomeUncertainty.AMBIGUOUS_MULTIPLE_MATCHES,
                        null,
                        true,
                        attempt.reconcileAttempts() + 1,
                        "AMBIGUOUS_MULTIPLE_PROVIDER_ORDERS",
                        "Multiple gateway orders matched receipt " + attempt.localOperationKey());
            }
            if (exactMatches.isEmpty()) {
                return handleZeroReceiptMatches(plan);
            }
            providerOrderId = exactMatches.getFirst().providerOrderId();
            if (!persistRecoveredOrderIdWithFence(plan, providerOrderId)) {
                return AttemptResolution.FENCED;
            }
        }

        FetchOrderPaymentsOutcome orderPayments =
                providerPort.fetchPaymentsForOrder(attempt.mode(), plan.credentials(), providerOrderId);
        if (orderPayments instanceof FetchOrderPaymentsOutcome.LookupFailed failed) {
            return persistLookupRetryWithFence(plan, failed.safeCode(), failed.safeReason());
        }
        return reconcileFoundOrderPayments(
                plan, providerOrderId, ((FetchOrderPaymentsOutcome.Found) orderPayments).payments());
    }

    private AttemptResolution handleZeroReceiptMatches(ClaimedAttemptPlan plan) {
        PaymentAttempt attempt = plan.attempt();
        int nextAttempts = attempt.reconcileAttempts() + 1;
        Instant dbNow = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                attempt.tenantId(), () -> connectionRepository.dbClockNow(attempt.tenantId()));
        if (!dbNow.isBefore(attempt.expiresAt())) {
            return applyOutcomeWithFence(
                    plan,
                    PaymentAttemptState.FAILED,
                    PaymentOutcomeUncertainty.TIMEOUT_AMBIGUOUS,
                    null,
                    false,
                    nextAttempts,
                    "RECEIPT_LOOKUP_ZERO_MATCHES",
                    "Expired initiating attempt had no matching gateway order.");
        }
        return persistLookupRetryWithFence(
                plan,
                "RECEIPT_LOOKUP_PENDING",
                "No matching gateway order observed yet; retrying without creating duplicate.");
    }

    private boolean persistRecoveredOrderIdWithFence(ClaimedAttemptPlan plan, String recoveredOrderId) {
        PaymentAttempt a = plan.attempt();
        return Boolean.TRUE.equals(tenantTxExecutor.executeInTenantTransaction(a.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(a.tenantId());
            int updated = attemptRepository.applyReconciliationOutcomeWithLeaseFence(
                    a.tenantId(),
                    a.id(),
                    plan.workerId(),
                    a.leaseGeneration(),
                    PaymentAttemptState.PENDING,
                    PaymentOutcomeUncertainty.NONE,
                    recoveredOrderId,
                    true,
                    a.reconcileAttempts() + 1,
                    dbNow.plus(properties.reconciliation().claimLeaseDuration()),
                    null,
                    null,
                    dbNow);
            return updated == 1;
        }));
    }

    private AttemptResolution reconcileFoundOrderPayments(
            ClaimedAttemptPlan plan, String providerOrderId, List<ProviderPaymentSummary> payments) {
        Optional<ProviderPaymentSummary> captured = payments.stream()
                .filter(p -> p.captured() || "captured".equalsIgnoreCase(p.status()))
                .findFirst();
        if (captured.isPresent()) {
            return processRecoveredCaptureWithFence(plan, providerOrderId, captured.get());
        }

        Optional<ProviderPaymentSummary> authorized = payments.stream()
                .filter(p -> "authorized".equalsIgnoreCase(p.status()))
                .findFirst();
        if (authorized.isPresent()) {
            ProviderPaymentSummary auth = authorized.get();
            if (!verifyLeaseFenceBeforeObservation(plan)) {
                return AttemptResolution.FENCED;
            }
            captureProcessor.processObservation(
                    buildObservationCmd(plan.attempt(), providerOrderId, auth, false, plan.workerId()));
            releaseLeaseBestEffort(plan);
            return AttemptResolution.AUTHORIZED_OR_PENDING;
        }

        Optional<ProviderPaymentSummary> failed = payments.stream()
                .filter(p -> "failed".equalsIgnoreCase(p.status()))
                .findFirst();
        return handleNonCapturedOrEmptyPayments(plan, providerOrderId, failed.orElse(null));
    }

    private AttemptResolution processRecoveredCaptureWithFence(
            ClaimedAttemptPlan plan, String providerOrderId, ProviderPaymentSummary cap) {
        if (!verifyLeaseFenceBeforeObservation(plan)) {
            return AttemptResolution.FENCED;
        }
        CaptureProcessingResult res = captureProcessor.processObservation(
                buildObservationCmd(plan.attempt(), providerOrderId, cap, true, plan.workerId()));
        releaseLeaseBestEffort(plan);
        if (!res.matchedAttempt()) {
            return AttemptResolution.FENCED;
        }
        incrementCounter("recovered_captures", "attempt");
        if (res.refundRequired()) {
            incrementCounter("refunds_requested", "reconciliation");
        }
        return AttemptResolution.CAPTURED;
    }

    private AttemptResolution handleNonCapturedOrEmptyPayments(
            ClaimedAttemptPlan plan, String providerOrderId, ProviderPaymentSummary failedPayment) {
        PaymentAttempt attempt = plan.attempt();
        Instant dbNow = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                attempt.tenantId(), () -> connectionRepository.dbClockNow(attempt.tenantId()));
        if (dbNow.isBefore(attempt.expiresAt())) {
            releaseLeaseBestEffort(plan);
            return AttemptResolution.AUTHORIZED_OR_PENDING;
        }
        if (failedPayment != null) {
            if (!verifyLeaseFenceBeforeObservation(plan)) {
                return AttemptResolution.FENCED;
            }
            captureProcessor.processObservation(
                    buildObservationCmd(attempt, providerOrderId, failedPayment, false, plan.workerId()));
            releaseLeaseBestEffort(plan);
            return AttemptResolution.FAILED_OR_EXPIRED;
        }
        return applyOutcomeWithFence(
                plan,
                PaymentAttemptState.EXPIRED,
                PaymentOutcomeUncertainty.NONE,
                providerOrderId,
                true,
                attempt.reconcileAttempts() + 1,
                "ATTEMPT_WINDOW_EXPIRED",
                "Expired attempt had no authorized or captured payments on gateway.");
    }

    private boolean verifyLeaseFenceBeforeObservation(ClaimedAttemptPlan plan) {
        PaymentAttempt attempt = plan.attempt();
        return Boolean.TRUE.equals(tenantTxExecutor.executeInTenantReadOnlyTransaction(attempt.tenantId(), () -> {
            PaymentAttempt current =
                    attemptRepository.findById(attempt.tenantId(), attempt.id()).orElse(null);
            return current != null
                    && plan.workerId().equals(current.leaseOwner())
                    && attempt.leaseGeneration() == current.leaseGeneration();
        }));
    }

    private void releaseLeaseBestEffort(ClaimedAttemptPlan plan) {
        PaymentAttempt attempt = plan.attempt();
        tenantTxExecutor.executeInTenantTransaction(attempt.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(attempt.tenantId());
            attemptRepository.releaseReconciliationLeaseWithFence(
                    attempt.tenantId(), attempt.id(), plan.workerId(), attempt.leaseGeneration(), dbNow);
            return null;
        });
    }

    private AttemptResolution persistLookupRetryWithFence(ClaimedAttemptPlan plan, String safeCode, String safeReason) {
        PaymentAttempt attempt = plan.attempt();
        int nextAttempts = attempt.reconcileAttempts() + 1;
        int maxAttempts = properties.reconciliation().maxRecoveryAttempts();
        boolean exhausted = nextAttempts >= maxAttempts;

        boolean updated = Boolean.TRUE.equals(tenantTxExecutor.executeInTenantTransaction(attempt.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(attempt.tenantId());
            Instant nextLeaseUntil = attempt.state() == PaymentAttemptState.INITIATING
                    ? (exhausted ? dbNow : dbNow.plusSeconds(Math.min(300L, 2L << Math.min(8, nextAttempts))))
                    : null;
            int rows = attemptRepository.applyReconciliationOutcomeWithLeaseFence(
                    attempt.tenantId(),
                    attempt.id(),
                    plan.workerId(),
                    attempt.leaseGeneration(),
                    attempt.state(),
                    PaymentOutcomeUncertainty.RECONCILIATION_FAILED,
                    null,
                    false,
                    nextAttempts,
                    nextLeaseUntil,
                    SafeMetadataSanitizer.sanitizeSummary(safeCode, 64),
                    SafeMetadataSanitizer.sanitizeSummary(safeReason, 255),
                    dbNow);
            if (rows == 1 && exhausted) {
                recordExhaustedAudit(attempt, safeCode, dbNow);
            }
            return rows == 1;
        }));
        if (!updated) {
            return AttemptResolution.FENCED;
        }
        incrementCounter("failures", exhausted ? "attempt_exhausted" : "attempt_retry");
        return AttemptResolution.RETRIED;
    }

    private AttemptResolution applyOutcomeWithFence(
            ClaimedAttemptPlan plan,
            PaymentAttemptState nextState,
            PaymentOutcomeUncertainty uncertainty,
            String providerOrderId,
            boolean providerOrderCreated,
            int nextReconcileAttempts,
            String safeCode,
            String safeReason) {
        PaymentAttempt attempt = plan.attempt();
        boolean updated = Boolean.TRUE.equals(tenantTxExecutor.executeInTenantTransaction(attempt.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(attempt.tenantId());
            int rows = attemptRepository.applyReconciliationOutcomeWithLeaseFence(
                    attempt.tenantId(),
                    attempt.id(),
                    plan.workerId(),
                    attempt.leaseGeneration(),
                    nextState,
                    uncertainty,
                    providerOrderId,
                    providerOrderCreated,
                    nextReconcileAttempts,
                    null,
                    SafeMetadataSanitizer.sanitizeSummary(safeCode, 64),
                    SafeMetadataSanitizer.sanitizeSummary(safeReason, 255),
                    dbNow);
            return rows == 1;
        }));
        return updated ? AttemptResolution.FAILED_OR_EXPIRED : AttemptResolution.FENCED;
    }

    private void recordExhaustedAudit(PaymentAttempt attempt, String code, Instant dbNow) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                attempt.tenantId(),
                "system:payment-reconciliation",
                ActorType.SYSTEM,
                null,
                "PAYMENT_RECONCILIATION_EXHAUSTED",
                "payment_attempt:" + attempt.id(),
                AuditResult.FAILURE,
                Map.of(
                        "attemptId", attempt.id().toString(),
                        "orderId", attempt.orderId().toString(),
                        "state", attempt.state().name(),
                        "errorCode", String.valueOf(code)),
                dbNow,
                attempt.orderId().toString()));
    }

    private static ProcessPaymentObservationCommand buildObservationCmd(
            PaymentAttempt attempt,
            String providerOrderId,
            ProviderPaymentSummary payment,
            boolean captured,
            String workerId) {
        return new ProcessPaymentObservationCommand(
                attempt.tenantId(),
                attempt.connectionId(),
                attempt.id(),
                providerOrderId,
                payment.providerPaymentId(),
                payment.status(),
                captured,
                payment.amountPaise(),
                payment.currency(),
                attempt.expectedExternalAccountId(),
                attempt.mode(),
                false,
                PaymentTransactionSource.RECONCILIATION,
                null,
                payment.safeErrorCode(),
                payment.safeErrorDescription(),
                null,
                ActorType.SYSTEM,
                "reconcile-worker:" + workerId,
                attempt.orderId().toString());
    }

    private static List<ProviderOrderSummary> filterExactMatches(
            List<ProviderOrderSummary> candidates, PaymentAttempt attempt) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        return candidates.stream()
                .filter(item -> attempt.localOperationKey().equals(item.receipt()))
                .filter(item -> item.amountPaise() == attempt.expectedAmountPaise())
                .filter(item -> attempt.currency().equalsIgnoreCase(item.currency()))
                .toList();
    }

    private void recordTenantBacklogMetrics(UUID tenantId) {
        tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            BacklogStats whStats = webhookRepository.backlogStats(tenantId, dbNow);
            lastWebhookBacklog.set(whStats.receivedOrProcessingCount());
            lastOldestWebhookAgeSeconds.set(whStats.oldestPendingAgeSeconds());
            lastPendingTxBacklog.set(transactionRepository.countPendingProcessing(tenantId));
            lastUnresolvedAttemptBacklog.set(attemptRepository.countUnresolvedAttempts(tenantId));
            return null;
        });
    }

    private void registerGauges() {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.gauge("commerceos.payments.reconciliation.backlog.webhooks", lastWebhookBacklog);
        meterRegistry.gauge(
                "commerceos.payments.reconciliation.oldest_webhook_age_seconds", lastOldestWebhookAgeSeconds);
        meterRegistry.gauge("commerceos.payments.reconciliation.backlog.pending_transactions", lastPendingTxBacklog);
        meterRegistry.gauge(
                "commerceos.payments.reconciliation.backlog.unresolved_attempts", lastUnresolvedAttemptBacklog);
    }

    private void incrementCounter(String metricSuffix, String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.payments.reconciliation." + metricSuffix, "outcome", outcome)
                    .increment();
        }
    }

    private static void assertOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "External gateway reconciliation lookups must never run inside an active transaction");
        }
    }

    enum AttemptResolution {
        CAPTURED,
        AUTHORIZED_OR_PENDING,
        FAILED_OR_EXPIRED,
        RETRIED,
        FENCED
    }

    private record AttemptSweepTotals(
            int claimed,
            int recoveredCaptures,
            int authorizedOrPending,
            int failedOrExpired,
            int retried,
            int fenced) {}

    private record ClaimedAttemptPlan(PaymentAttempt attempt, PaymentCredentialsPayload credentials, String workerId) {}
}
