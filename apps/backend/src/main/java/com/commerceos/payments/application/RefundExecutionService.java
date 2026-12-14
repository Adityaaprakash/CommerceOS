package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderRefundPort;
import com.commerceos.orders.application.OrderRefundPort.OrderRefundSettlementCommand;
import com.commerceos.orders.application.OrderRefundPort.SettledRefundItem;
import com.commerceos.payments.application.PaymentProviderPort.CreateProviderRefundCommand;
import com.commerceos.payments.application.PaymentProviderPort.CreateRefundOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FetchPaymentRefundsOutcome;
import com.commerceos.payments.application.PaymentProviderPort.FetchRefundOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderRefundSummary;
import com.commerceos.payments.application.RefundOutcomeProcessor.OutcomeApplyResult;
import com.commerceos.payments.domain.PaymentConnection;
import com.commerceos.payments.domain.PaymentCredentialsPayload;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionType;
import com.commerceos.payments.domain.RefundExecutionStage;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.config.PaymentProperties;
import com.commerceos.payments.internal.persistence.PaymentConnectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundItemJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository.RefundBacklogStats;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Durable two-phase refund executor and reconciler consuming system-generated {@code REQUESTED}
 * obligations from {@code public.refunds} with {@code SELECT ... FOR UPDATE SKIP LOCKED}, external
 * provider HTTP I/O strictly outside database transactions, lease-generation fencing, and
 * conservative ambiguity recovery.
 */
@Service
public class RefundExecutionService {

    private static final Logger log = LoggerFactory.getLogger(RefundExecutionService.class);
    private static final Set<String> ELIGIBLE_EXCEPTION_REASONS = Set.of(
            "LATE_CAPTURE_INSUFFICIENT_STOCK",
            "EXCESS_DUPLICATE_CAPTURE",
            "ORDER_ALREADY_CONFIRMED_EXCESS_CAPTURE",
            "CURRENCY_MISMATCH",
            "ACCOUNT_MISMATCH",
            "MODE_MISMATCH",
            "AMOUNT_MISMATCH",
            "NOT_PREPAID_ORDER",
            "AMOUNT_OR_CURRENCY_MISMATCH",
            "CAPTURE_ON_CANCELLED_ORDER");

    private final TenantTransactionExecutor tenantTxExecutor;
    private final RefundRecordJdbcRepository refundRepository;
    private final RefundItemJdbcRepository refundItemRepository;
    private final OrderRefundPort orderRefundPort;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final PaymentConnectionJdbcRepository connectionRepository;
    private final PaymentEnvelopeCryptoService cryptoService;
    private final PaymentProviderPort providerPort;
    private final RefundOutcomeProcessor outcomeProcessor;
    private final AuditRecorder auditRecorder;
    private final PaymentProperties properties;
    private final MeterRegistry meterRegistry;
    private final AtomicLong lastRequestedBacklog = new AtomicLong(0L);
    private final AtomicLong lastSubmittedPendingBacklog = new AtomicLong(0L);
    private final AtomicLong lastAmbiguousBacklog = new AtomicLong(0L);
    private final AtomicLong lastExceptionBacklog = new AtomicLong(0L);
    private final AtomicLong lastOldestUnresolvedAgeSeconds = new AtomicLong(0L);
    private volatile Runnable beforeCreateOutcomePersistHook;

    public RefundExecutionService(
            TenantTransactionExecutor tenantTxExecutor,
            RefundRecordJdbcRepository refundRepository,
            RefundItemJdbcRepository refundItemRepository,
            OrderRefundPort orderRefundPort,
            PaymentTransactionJdbcRepository transactionRepository,
            PaymentConnectionJdbcRepository connectionRepository,
            PaymentEnvelopeCryptoService cryptoService,
            PaymentProviderPort providerPort,
            RefundOutcomeProcessor outcomeProcessor,
            AuditRecorder auditRecorder,
            PaymentProperties properties,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.refundRepository = Objects.requireNonNull(refundRepository, "refundRepository must not be null");
        this.refundItemRepository =
                Objects.requireNonNull(refundItemRepository, "refundItemRepository must not be null");
        this.orderRefundPort = Objects.requireNonNull(orderRefundPort, "orderRefundPort must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.connectionRepository =
                Objects.requireNonNull(connectionRepository, "connectionRepository must not be null");
        this.cryptoService = Objects.requireNonNull(cryptoService, "cryptoService must not be null");
        this.providerPort = Objects.requireNonNull(providerPort, "providerPort must not be null");
        this.outcomeProcessor = Objects.requireNonNull(outcomeProcessor, "outcomeProcessor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        registerGauges();
    }

    public record RefundCycleOutcome(
            int executionClaimed,
            int executedSucceeded,
            int executedPending,
            int executedAmbiguous,
            int executedFailed,
            int reconcileClaimed,
            int reconciledResolved,
            int retried,
            int exceptionsEscalated,
            int fencedSkips) {}

    public void setBeforeCreateOutcomePersistHook(Runnable hook) {
        this.beforeCreateOutcomePersistHook = hook;
    }

    /**
     * Claims and executes a single {@code REQUESTED} {@code GATEWAY} refund synchronously outside any
     * database transaction, preserving provider leases, cumulative cap verification, and safe
     * timeout/reconciliation fallback.
     */
    public RefundRecord executeSingleGatewayRefundSynchronously(UUID tenantId, UUID refundId, String actorScope) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(refundId, "refundId must not be null");
        assertOutsideTransaction();

        String workerId = actorScope != null && !actorScope.isBlank()
                ? actorScope
                : "merchant-sync:" + UUID.randomUUID().toString().substring(0, 8);
        ClaimedRefundPlan plan = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            Instant leaseUntil = dbNow.plus(properties.reconciliation().claimLeaseDuration());
            RefundRecord claimed = refundRepository
                    .claimSingleGatewayRefundForExecution(tenantId, refundId, workerId, leaseUntil, dbNow)
                    .orElse(null);
            if (claimed == null) {
                return null;
            }
            return prepareClaimedPlanWithoutSourceRestriction(tenantId, claimed, workerId, dbNow);
        });
        if (plan != null) {
            executeSingleClaimedRefund(plan);
        }
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> refundRepository.findById(tenantId, refundId).orElse(null));
    }

    public RefundCycleOutcome executeAndReconcileForTenant(UUID tenantId, String workerId, int batchLimit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(workerId, "workerId must not be null");
        int limit = Math.max(1, batchLimit);

        recordBacklogMetrics(tenantId);
        ExecutionBatchTotals execTotals = processNewExecutionClaims(tenantId, workerId, limit);
        ReconcileBatchTotals recTotals = processReconciliationClaims(tenantId, workerId, limit);
        recordBacklogMetrics(tenantId);

        return new RefundCycleOutcome(
                execTotals.claimed(),
                execTotals.succeeded(),
                execTotals.pending(),
                execTotals.ambiguous(),
                execTotals.failed(),
                recTotals.claimed(),
                recTotals.resolved(),
                execTotals.retried() + recTotals.retried(),
                execTotals.exceptions() + recTotals.exceptions(),
                execTotals.fenced() + recTotals.fenced());
    }

    private ExecutionBatchTotals processNewExecutionClaims(UUID tenantId, String workerId, int limit) {
        List<ClaimedRefundPlan> plans = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            Instant leaseUntil = dbNow.plus(properties.reconciliation().claimLeaseDuration());
            List<RefundRecord> claimed = refundRepository.claimEligibleSystemRefundsForExecution(
                    tenantId, workerId, leaseUntil, dbNow, limit);
            Map<UUID, PaymentConnection> connCache = new LinkedHashMap<>();
            Map<UUID, PaymentCredentialsPayload> credsCache = new LinkedHashMap<>();
            return claimed.stream()
                    .map(r -> validateAndPrepareExecutionPlan(tenantId, r, workerId, dbNow, connCache, credsCache))
                    .filter(Objects::nonNull)
                    .toList();
        });

        int succeeded = 0;
        int pending = 0;
        int ambiguous = 0;
        int failed = 0;
        int retried = 0;
        int exceptions = 0;
        int fenced = 0;

        for (ClaimedRefundPlan plan : plans) {
            SingleExecResult res = executeSingleClaimedRefund(plan);
            switch (res) {
                case SUCCEEDED -> succeeded++;
                case PENDING -> pending++;
                case AMBIGUOUS -> ambiguous++;
                case FAILED -> failed++;
                case RETRIED -> retried++;
                case EXCEPTION -> exceptions++;
                case FENCED -> fenced++;
            }
        }
        return new ExecutionBatchTotals(
                plans.size(), succeeded, pending, ambiguous, failed, retried, exceptions, fenced);
    }

    private ClaimedRefundPlan validateAndPrepareExecutionPlan(
            UUID tenantId,
            RefundRecord r,
            String workerId,
            Instant dbNow,
            Map<UUID, PaymentConnection> connCache,
            Map<UUID, PaymentCredentialsPayload> credsCache) {
        if (!r.isSystemExceptionRefund()
                || !ELIGIBLE_EXCEPTION_REASONS.contains(r.reasonCode())
                || r.paymentTransactionId() == null
                || r.connectionId() == null
                || r.providerPaymentId() == null) {
            escalateClaimInCurrentTx(
                    r, workerId, "INELIGIBLE_REFUND_OBLIGATION", "Refund obligation is not auto-executable.", dbNow);
            return null;
        }
        PaymentTransaction tx = transactionRepository
                .lockByIdForUpdate(tenantId, r.paymentTransactionId())
                .orElse(null);
        PaymentConnection conn = connCache.computeIfAbsent(
                r.connectionId(),
                id -> connectionRepository.findById(tenantId, id).orElse(null));
        String validationError = validatePlanPreconditions(r, tx, conn);
        if (validationError != null) {
            escalateClaimInCurrentTx(r, workerId, "REFUND_VALIDATION_FAILED", validationError, dbNow);
            return null;
        }
        PaymentCredentialsPayload creds = decryptConnectionCredentials(tenantId, conn, credsCache);
        return new ClaimedRefundPlan(r, conn, creds, workerId);
    }

    private ClaimedRefundPlan prepareClaimedPlanWithoutSourceRestriction(
            UUID tenantId, RefundRecord r, String workerId, Instant dbNow) {
        if (r.paymentTransactionId() == null || r.connectionId() == null || r.providerPaymentId() == null) {
            escalateClaimInCurrentTx(
                    r, workerId, "INELIGIBLE_REFUND_OBLIGATION", "Refund lacks provider transaction context.", dbNow);
            return null;
        }
        PaymentTransaction tx = transactionRepository
                .lockByIdForUpdate(tenantId, r.paymentTransactionId())
                .orElse(null);
        PaymentConnection conn =
                connectionRepository.findById(tenantId, r.connectionId()).orElse(null);
        String validationError = validatePlanPreconditions(r, tx, conn);
        if (validationError != null) {
            escalateClaimInCurrentTx(r, workerId, "REFUND_VALIDATION_FAILED", validationError, dbNow);
            return null;
        }
        PaymentCredentialsPayload creds = decryptConnectionCredentials(tenantId, conn, new LinkedHashMap<>());
        return new ClaimedRefundPlan(r, conn, creds, workerId);
    }

    private String validatePlanPreconditions(RefundRecord r, PaymentTransaction tx, PaymentConnection conn) {
        if (tx == null || tx.type() != PaymentTransactionType.CAPTURE) {
            return "Captured payment transaction missing or not CAPTURE.";
        }
        if (conn == null) {
            return "Historical merchant payment connection missing.";
        }
        if (!conn.externalAccountId().equals(tx.expectedExternalAccountId())
                || conn.mode() != tx.mode()
                || (r.mode() != null && r.mode() != conn.mode())
                || (r.expectedExternalAccountId() != null
                        && !conn.externalAccountId().equals(r.expectedExternalAccountId()))) {
            return "Merchant account or mode mismatch against captured payment transaction.";
        }
        long otherCommitted = refundRepository.sumCommittedAmountExcludingRefund(r.tenantId(), tx.id(), r.id());
        if (otherCommitted + r.amountPaise() > tx.amountPaise()) {
            return "Cumulative refund commitment would exceed captured payment total.";
        }
        return null;
    }

    private SingleExecResult executeSingleClaimedRefund(ClaimedRefundPlan plan) {
        assertOutsideTransaction();
        RefundRecord refund = plan.refund();
        String receipt = refund.providerReceipt() != null
                ? refund.providerReceipt()
                : RefundRecord.deriveProviderReceipt(refund.id());
        CreateRefundOutcome outcome = providerPort.createRefund(new CreateProviderRefundCommand(
                refund.tenantId(),
                refund.orderId(),
                refund.id(),
                plan.connection().mode(),
                plan.credentials(),
                refund.providerPaymentId(),
                refund.amountPaise(),
                refund.currency(),
                receipt,
                refund.reasonCode()));

        return persistCreateOutcome(plan, outcome);
    }

    private SingleExecResult persistCreateOutcome(ClaimedRefundPlan plan, CreateRefundOutcome outcome) {
        RefundRecord refund = plan.refund();
        String workerId = plan.workerId();
        try {
            Runnable hook = this.beforeCreateOutcomePersistHook;
            if (hook != null) {
                hook.run();
            }
            if (outcome instanceof CreateRefundOutcome.Created created) {
                return applyCreatedRefundOutcome(plan, created);
            }
            if (outcome instanceof CreateRefundOutcome.AmbiguousFailure ambiguous) {
                return persistAmbiguousExecution(plan, ambiguous);
            }
            return persistDefinitiveRejection(plan, (CreateRefundOutcome.DefinitiveRejection) outcome);
        } catch (RuntimeException ex) {
            log.warn(
                    "Local persistence failed after provider refund response tenant={} refund={}: {}",
                    refund.tenantId(),
                    refund.id(),
                    ex.getMessage());
            markLocalPersistFailureBestEffort(refund, workerId, ex.getMessage());
            incrementCounter("exec", "local_persist_failed");
            return SingleExecResult.AMBIGUOUS;
        }
    }

    private SingleExecResult applyCreatedRefundOutcome(ClaimedRefundPlan plan, CreateRefundOutcome.Created created) {
        RefundRecord refund = plan.refund();
        OutcomeApplyResult applied = outcomeProcessor.applyProviderSummaryWithFence(
                refund.tenantId(),
                refund.id(),
                plan.workerId(),
                refund.leaseGeneration(),
                created.refund(),
                ActorType.SYSTEM,
                "refund-worker:" + plan.workerId(),
                refund.orderId().toString());
        if (applied.fenced()) {
            incrementCounter("exec", "fenced");
            return SingleExecResult.FENCED;
        }
        if (applied.exceptionRecorded()) {
            incrementCounter("exec", "exception");
            return SingleExecResult.EXCEPTION;
        }
        RefundStatus st = applied.refund().status();
        incrementCounter("exec", st.name().toLowerCase());
        return switch (st) {
            case SUCCEEDED -> SingleExecResult.SUCCEEDED;
            case SUBMITTED -> SingleExecResult.PENDING;
            case FAILED -> SingleExecResult.FAILED;
            case REQUESTED -> SingleExecResult.AMBIGUOUS;
        };
    }

    private SingleExecResult persistAmbiguousExecution(
            ClaimedRefundPlan plan, CreateRefundOutcome.AmbiguousFailure ambiguous) {
        RefundRecord refund = plan.refund();
        boolean updated = scheduleRetryWithFence(
                refund,
                plan.workerId(),
                RefundStatus.SUBMITTED,
                RefundExecutionStage.RECONCILIATION_REQUIRED,
                ambiguous.uncertainty(),
                ambiguous.safeCode(),
                ambiguous.safeReason());
        if (!updated) {
            incrementCounter("exec", "fenced");
            return SingleExecResult.FENCED;
        }
        incrementCounter("exec", "ambiguous");
        return SingleExecResult.AMBIGUOUS;
    }

    private SingleExecResult persistDefinitiveRejection(
            ClaimedRefundPlan plan, CreateRefundOutcome.DefinitiveRejection rej) {
        RefundRecord refund = plan.refund();
        String code = rej.safeCode();
        // Razorpay returns BAD_REQUEST_ERROR when a duplicate receipt already exists; reconcile via GET safely.
        if ("BAD_REQUEST_ERROR".equalsIgnoreCase(code)) {
            boolean queued = scheduleRetryWithFence(
                    refund,
                    plan.workerId(),
                    RefundStatus.SUBMITTED,
                    RefundExecutionStage.RECONCILIATION_REQUIRED,
                    RefundOutcomeUncertainty.RECONCILIATION_FAILED,
                    code,
                    rej.safeReason());
            return queued ? SingleExecResult.RETRIED : SingleExecResult.FENCED;
        }
        boolean preflightOrConfig = "MODE_KEY_MISMATCH".equals(code) || "UNSUPPORTED_CURRENCY".equals(code);
        boolean updated = applyDefinitiveRejectionTx(plan, rej, code, preflightOrConfig);
        if (!updated) {
            return SingleExecResult.FENCED;
        }
        incrementCounter("exec", preflightOrConfig ? "exception" : "failed");
        return preflightOrConfig ? SingleExecResult.EXCEPTION : SingleExecResult.FAILED;
    }

    private boolean applyDefinitiveRejectionTx(
            ClaimedRefundPlan plan, CreateRefundOutcome.DefinitiveRejection rej, String code, boolean escalate) {
        RefundRecord refund = plan.refund();
        RefundStatus targetStatus = escalate ? RefundStatus.SUBMITTED : RefundStatus.FAILED;
        RefundExecutionStage targetStage =
                escalate ? RefundExecutionStage.MANUAL_REVIEW_REQUIRED : RefundExecutionStage.DEFINITIVELY_FAILED;
        RefundOutcomeUncertainty uncertainty =
                escalate ? RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE : RefundOutcomeUncertainty.NONE;
        String providerStatus = escalate ? null : "failed";
        String auditAction = escalate ? "PAYMENT_REFUND_EXCEPTION" : "PAYMENT_REFUND_REJECTED";

        return Boolean.TRUE.equals(tenantTxExecutor.executeInTenantTransaction(refund.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(refund.tenantId());
            if (!escalate && refund.orderId() != null) {
                orderRefundPort.lockOrderRefundContext(refund.tenantId(), refund.orderId());
            }
            int rows = refundRepository.applyLeaseFencedOutcome(
                    refund.tenantId(),
                    refund.id(),
                    plan.workerId(),
                    refund.leaseGeneration(),
                    targetStatus,
                    targetStage,
                    uncertainty,
                    null,
                    providerStatus,
                    escalate,
                    refund.attempts(),
                    null,
                    SafeMetadataSanitizer.sanitizeSummary(code, 64),
                    SafeMetadataSanitizer.sanitizeSummary(rej.safeReason(), 255),
                    dbNow,
                    escalate ? null : dbNow,
                    dbNow);
            if (rows == 1) {
                if (!escalate) {
                    releaseOrderEntitlementsOnDefinitiveFailure(refund, dbNow);
                }
                recordAudit(refund, auditAction, AuditResult.FAILURE, code, dbNow);
            }
            return rows == 1;
        }));
    }

    private void releaseOrderEntitlementsOnDefinitiveFailure(RefundRecord refund, Instant dbNow) {
        List<SettledRefundItem> itemLines = refundItemRepository.findByRefundId(refund.tenantId(), refund.id()).stream()
                .filter(i -> i.componentType() == RefundItemComponentType.ITEM)
                .map(i -> new SettledRefundItem(i.orderItemId(), i.returnResolutionObligationId(), i.quantity()))
                .toList();
        if (itemLines.isEmpty() && refund.returnRequestId() == null) {
            return;
        }
        orderRefundPort.finalizeOrReleaseRefundOrderEffectsInTx(new OrderRefundSettlementCommand(
                refund.tenantId(), refund.orderId(), refund.id(), refund.returnRequestId(), false, itemLines, dbNow));
    }

    private ReconcileBatchTotals processReconciliationClaims(UUID tenantId, String workerId, int limit) {
        List<ClaimedRefundPlan> plans = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            Instant leaseUntil = dbNow.plus(properties.reconciliation().claimLeaseDuration());
            List<RefundRecord> claimed =
                    refundRepository.claimRefundsForReconciliation(tenantId, workerId, leaseUntil, dbNow, limit);
            Map<UUID, PaymentConnection> connCache = new LinkedHashMap<>();
            Map<UUID, PaymentCredentialsPayload> credsCache = new LinkedHashMap<>();
            return claimed.stream()
                    .map(r -> validateAndPrepareReconcilePlan(tenantId, r, workerId, dbNow, connCache, credsCache))
                    .filter(Objects::nonNull)
                    .toList();
        });

        int resolved = 0;
        int retried = 0;
        int exceptions = 0;
        int fenced = 0;

        for (ClaimedRefundPlan plan : plans) {
            SingleReconcileResult res = reconcileSinglePlan(plan);
            switch (res) {
                case RESOLVED -> resolved++;
                case RETRIED -> retried++;
                case EXCEPTION -> exceptions++;
                case FENCED -> fenced++;
            }
        }
        return new ReconcileBatchTotals(plans.size(), resolved, retried, exceptions, fenced);
    }

    private ClaimedRefundPlan validateAndPrepareReconcilePlan(
            UUID tenantId,
            RefundRecord r,
            String workerId,
            Instant dbNow,
            Map<UUID, PaymentConnection> connCache,
            Map<UUID, PaymentCredentialsPayload> credsCache) {
        if (r.connectionId() == null || r.providerPaymentId() == null) {
            escalateClaimInCurrentTx(
                    r, workerId, "MISSING_REFUND_PROVIDER_CONTEXT", "Refund missing connection or payment ID.", dbNow);
            return null;
        }
        PaymentConnection conn = connCache.computeIfAbsent(
                r.connectionId(),
                id -> connectionRepository.findById(tenantId, id).orElse(null));
        if (conn == null) {
            escalateClaimInCurrentTx(
                    r, workerId, "MISSING_PAYMENT_CONNECTION", "Historical connection missing for refund.", dbNow);
            return null;
        }
        if ((r.mode() != null && r.mode() != conn.mode())
                || (r.expectedExternalAccountId() != null
                        && !conn.externalAccountId().equals(r.expectedExternalAccountId()))) {
            escalateClaimInCurrentTx(
                    r,
                    workerId,
                    "CONNECTION_ACCOUNT_MISMATCH",
                    "Connection account or mode mismatched refund obligation.",
                    dbNow);
            return null;
        }
        PaymentCredentialsPayload creds = decryptConnectionCredentials(tenantId, conn, credsCache);
        return new ClaimedRefundPlan(r, conn, creds, workerId);
    }

    private SingleReconcileResult reconcileSinglePlan(ClaimedRefundPlan plan) {
        assertOutsideTransaction();
        RefundRecord refund = plan.refund();
        PaymentCredentialsPayload creds = plan.credentials();

        if (refund.providerRefundId() != null) {
            FetchRefundOutcome fetched =
                    providerPort.fetchRefund(plan.connection().mode(), creds, refund.providerRefundId());
            if (fetched instanceof FetchRefundOutcome.Found found) {
                return applyReconciledSummary(plan, found.refund());
            }
            if (fetched instanceof FetchRefundOutcome.LookupFailed failed) {
                return handleReconcileRetryOrExhaustion(plan, failed.safeCode(), failed.safeReason());
            }
        }

        FetchPaymentRefundsOutcome listOutcome =
                providerPort.fetchRefundsForPayment(plan.connection().mode(), creds, refund.providerPaymentId());
        if (listOutcome instanceof FetchPaymentRefundsOutcome.LookupFailed failed) {
            return handleReconcileRetryOrExhaustion(plan, failed.safeCode(), failed.safeReason());
        }
        if (listOutcome instanceof FetchPaymentRefundsOutcome.NotFound) {
            return handleReconcileRetryOrExhaustion(
                    plan, "REFUND_NOT_FOUND_ON_GATEWAY", "Gateway payment returned 404 during refund lookup.");
        }

        List<ProviderRefundSummary> matches =
                findExactMatches(((FetchPaymentRefundsOutcome.Found) listOutcome).refunds(), refund);
        if (matches.size() > 1) {
            return escalateAmbiguityException(
                    plan,
                    RefundOutcomeUncertainty.AMBIGUOUS_MULTIPLE_MATCHES,
                    "AMBIGUOUS_MULTIPLE_PROVIDER_REFUNDS",
                    "Multiple provider refunds matched receipt " + refund.providerReceipt() + ".");
        }
        if (matches.isEmpty()) {
            return handleReconcileRetryOrExhaustion(
                    plan,
                    "PROVIDER_REFUND_NOT_OBSERVED_YET",
                    "No matching gateway refund observed yet; preserving obligation without blind duplicate POST.");
        }
        return applyReconciledSummary(plan, matches.getFirst());
    }

    private SingleReconcileResult applyReconciledSummary(ClaimedRefundPlan plan, ProviderRefundSummary summary) {
        RefundRecord refund = plan.refund();
        OutcomeApplyResult res = outcomeProcessor.applyProviderSummaryWithFence(
                refund.tenantId(),
                refund.id(),
                plan.workerId(),
                refund.leaseGeneration(),
                summary,
                ActorType.SYSTEM,
                "refund-reconcile:" + plan.workerId(),
                refund.orderId().toString());
        if (res.fenced()) {
            return SingleReconcileResult.FENCED;
        }
        if (res.exceptionRecorded()) {
            return SingleReconcileResult.EXCEPTION;
        }
        return res.refund().isTerminal() ? SingleReconcileResult.RESOLVED : SingleReconcileResult.RETRIED;
    }

    private SingleReconcileResult handleReconcileRetryOrExhaustion(
            ClaimedRefundPlan plan, String safeCode, String safeReason) {
        RefundRecord refund = plan.refund();
        RefundRecord bumped = new RefundRecord(
                refund.id(),
                refund.tenantId(),
                refund.orderId(),
                refund.paymentTransactionId(),
                refund.connectionId(),
                refund.providerPaymentId(),
                refund.mode(),
                refund.expectedExternalAccountId(),
                refund.refundChannel(),
                refund.operationKey(),
                refund.providerReceipt(),
                refund.providerRefundId(),
                refund.amountPaise(),
                refund.currency(),
                refund.status(),
                refund.executionStage(),
                refund.outcomeUncertainty(),
                refund.providerRefundStatus(),
                refund.exceptionRequired(),
                refund.reasonCode(),
                refund.reason(),
                refund.initiatedBy(),
                refund.attempts() + 1,
                refund.maxAttempts(),
                refund.nextRetryAt(),
                refund.leaseOwner(),
                refund.leaseGeneration(),
                refund.leaseUntil(),
                refund.lastErrorCode(),
                refund.lastError(),
                refund.lastReconciledAt(),
                refund.resolvedAt(),
                refund.version(),
                refund.createdAt(),
                refund.updatedAt());
        boolean updated = scheduleRetryWithFence(
                bumped,
                plan.workerId(),
                RefundStatus.SUBMITTED,
                RefundExecutionStage.RECONCILIATION_REQUIRED,
                refund.outcomeUncertainty() == RefundOutcomeUncertainty.NONE
                        ? RefundOutcomeUncertainty.RECONCILIATION_FAILED
                        : refund.outcomeUncertainty(),
                safeCode,
                safeReason);
        if (!updated) {
            return SingleReconcileResult.FENCED;
        }
        return bumped.attempts() >= bumped.maxAttempts()
                ? SingleReconcileResult.EXCEPTION
                : SingleReconcileResult.RETRIED;
    }

    private SingleReconcileResult escalateAmbiguityException(
            ClaimedRefundPlan plan, RefundOutcomeUncertainty uncertainty, String code, String reason) {
        RefundRecord refund = plan.refund();
        boolean updated = Boolean.TRUE.equals(tenantTxExecutor.executeInTenantTransaction(refund.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(refund.tenantId());
            int rows = refundRepository.applyLeaseFencedOutcome(
                    refund.tenantId(),
                    refund.id(),
                    plan.workerId(),
                    refund.leaseGeneration(),
                    RefundStatus.SUBMITTED,
                    RefundExecutionStage.MANUAL_REVIEW_REQUIRED,
                    uncertainty,
                    null,
                    null,
                    true,
                    refund.attempts() + 1,
                    null,
                    SafeMetadataSanitizer.sanitizeSummary(code, 64),
                    SafeMetadataSanitizer.sanitizeSummary(reason, 255),
                    dbNow,
                    null,
                    dbNow);
            if (rows == 1) {
                recordAudit(refund, "PAYMENT_REFUND_EXCEPTION", AuditResult.FAILURE, code, dbNow);
            }
            return rows == 1;
        }));
        if (!updated) {
            return SingleReconcileResult.FENCED;
        }
        incrementCounter("reconcile", "exception");
        return SingleReconcileResult.EXCEPTION;
    }

    private boolean scheduleRetryWithFence(
            RefundRecord refund,
            String workerId,
            RefundStatus targetStatus,
            RefundExecutionStage nonTerminalStage,
            RefundOutcomeUncertainty uncertainty,
            String errorCode,
            String errorReason) {
        boolean exhausted = refund.attempts() >= refund.maxAttempts();
        return Boolean.TRUE.equals(tenantTxExecutor.executeInTenantTransaction(refund.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(refund.tenantId());
            Instant nextRetryAt =
                    exhausted ? null : dbNow.plusSeconds(Math.min(300L, 2L << Math.min(8, refund.attempts())));
            int rows = refundRepository.applyLeaseFencedOutcome(
                    refund.tenantId(),
                    refund.id(),
                    workerId,
                    refund.leaseGeneration(),
                    targetStatus,
                    exhausted ? RefundExecutionStage.MANUAL_REVIEW_REQUIRED : nonTerminalStage,
                    uncertainty,
                    null,
                    null,
                    exhausted,
                    refund.attempts(),
                    nextRetryAt,
                    SafeMetadataSanitizer.sanitizeSummary(errorCode, 64),
                    SafeMetadataSanitizer.sanitizeSummary(errorReason, 255),
                    dbNow,
                    null,
                    dbNow);
            if (rows == 1 && exhausted) {
                recordAudit(refund, "PAYMENT_REFUND_RECONCILIATION_EXHAUSTED", AuditResult.FAILURE, errorCode, dbNow);
            }
            return rows == 1;
        }));
    }

    private void markLocalPersistFailureBestEffort(RefundRecord refund, String workerId, String message) {
        try {
            tenantTxExecutor.executeInNewTenantTransaction(refund.tenantId(), () -> {
                Instant dbNow = connectionRepository.dbClockNow(refund.tenantId());
                refundRepository.applyLeaseFencedOutcome(
                        refund.tenantId(),
                        refund.id(),
                        workerId,
                        refund.leaseGeneration(),
                        RefundStatus.SUBMITTED,
                        RefundExecutionStage.RECONCILIATION_REQUIRED,
                        RefundOutcomeUncertainty.LOCAL_PERSIST_FAILED,
                        null,
                        null,
                        false,
                        refund.attempts(),
                        dbNow.plusSeconds(15),
                        "LOCAL_PERSIST_FAILED",
                        SafeMetadataSanitizer.sanitizeSummary(message, 255),
                        dbNow,
                        null,
                        dbNow);
                return null;
            });
        } catch (RuntimeException ignored) {
            // Lease expiry routes IN_PROGRESS claim safely through GET reconciliation.
        }
    }

    private void escalateClaimInCurrentTx(RefundRecord r, String workerId, String code, String reason, Instant dbNow) {
        refundRepository.applyLeaseFencedOutcome(
                r.tenantId(),
                r.id(),
                workerId,
                r.leaseGeneration(),
                RefundStatus.SUBMITTED,
                RefundExecutionStage.MANUAL_REVIEW_REQUIRED,
                RefundOutcomeUncertainty.CONFLICTING_TERMINAL_STATE,
                null,
                null,
                true,
                r.attempts(),
                null,
                SafeMetadataSanitizer.sanitizeSummary(code, 64),
                SafeMetadataSanitizer.sanitizeSummary(reason, 255),
                dbNow,
                null,
                dbNow);
        recordAudit(r, "PAYMENT_REFUND_EXCEPTION", AuditResult.FAILURE, code, dbNow);
    }

    private PaymentCredentialsPayload decryptConnectionCredentials(
            UUID tenantId, PaymentConnection conn, Map<UUID, PaymentCredentialsPayload> cache) {
        return cache.computeIfAbsent(
                conn.id(),
                id -> cryptoService.decryptCredentials(
                        tenantId,
                        conn.id(),
                        conn.credentialVersion(),
                        conn.webhookSecretVersion(),
                        conn.mode(),
                        conn.encryptedCredentials(),
                        conn.encryptedWebhookSecret()));
    }

    private static List<ProviderRefundSummary> findExactMatches(
            List<ProviderRefundSummary> candidates, RefundRecord refund) {
        if (candidates == null || candidates.isEmpty() || refund.providerReceipt() == null) {
            return List.of();
        }
        return candidates.stream()
                .filter(c -> refund.providerReceipt().equals(c.receipt()))
                .filter(c -> refund.providerPaymentId().equals(c.providerPaymentId()))
                .filter(c -> c.amountPaise() == refund.amountPaise())
                .filter(c -> refund.currency().equalsIgnoreCase(c.currency()))
                .toList();
    }

    private void recordAudit(RefundRecord refund, String action, AuditResult result, String code, Instant dbNow) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("refundId", refund.id().toString());
        meta.put("orderId", refund.orderId().toString());
        meta.put("errorCode", String.valueOf(code));
        meta.put("amountPaise", refund.amountPaise());
        auditRecorder.recordTenant(new TenantAuditEntry(
                refund.tenantId(),
                "system:refund-worker",
                ActorType.SYSTEM,
                null,
                action,
                "refund:" + refund.id(),
                result,
                meta,
                dbNow,
                refund.orderId().toString()));
    }

    private void recordBacklogMetrics(UUID tenantId) {
        tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            RefundBacklogStats stats = refundRepository.backlogStats(tenantId, dbNow);
            lastRequestedBacklog.set(stats.requestedCount());
            lastSubmittedPendingBacklog.set(stats.submittedPendingCount());
            lastAmbiguousBacklog.set(stats.ambiguousCount());
            lastExceptionBacklog.set(stats.exceptionCount());
            lastOldestUnresolvedAgeSeconds.set(stats.oldestUnresolvedAgeSeconds());
            return null;
        });
    }

    private void registerGauges() {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.gauge("commerceos.payments.refunds.backlog.requested", lastRequestedBacklog);
        meterRegistry.gauge("commerceos.payments.refunds.backlog.submitted_pending", lastSubmittedPendingBacklog);
        meterRegistry.gauge("commerceos.payments.refunds.backlog.ambiguous", lastAmbiguousBacklog);
        meterRegistry.gauge("commerceos.payments.refunds.backlog.exceptions", lastExceptionBacklog);
        meterRegistry.gauge(
                "commerceos.payments.refunds.oldest_unresolved_age_seconds", lastOldestUnresolvedAgeSeconds);
    }

    private void incrementCounter(String stage, String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.payments.refunds.operations", "stage", stage, "outcome", outcome)
                    .increment();
        }
    }

    private static void assertOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("External refund gateway calls must never run inside a DB transaction");
        }
    }

    private record ClaimedRefundPlan(
            RefundRecord refund,
            PaymentConnection connection,
            PaymentCredentialsPayload credentials,
            String workerId) {}

    private enum SingleExecResult {
        SUCCEEDED,
        PENDING,
        AMBIGUOUS,
        FAILED,
        RETRIED,
        EXCEPTION,
        FENCED
    }

    private enum SingleReconcileResult {
        RESOLVED,
        RETRIED,
        EXCEPTION,
        FENCED
    }

    private record ExecutionBatchTotals(
            int claimed,
            int succeeded,
            int pending,
            int ambiguous,
            int failed,
            int retried,
            int exceptions,
            int fenced) {}

    private record ReconcileBatchTotals(int claimed, int resolved, int retried, int exceptions, int fenced) {}
}
