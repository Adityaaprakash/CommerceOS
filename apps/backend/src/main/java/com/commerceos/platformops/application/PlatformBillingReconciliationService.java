package com.commerceos.platformops.application;

import com.commerceos.platformops.application.SubscriptionLifecyclePolicy.TransitionAuthority;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator.EventObservation;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.FetchSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.ProviderSubscriptionSnapshot;
import com.commerceos.platformops.internal.billing.SubscriptionBillingOperationJdbcRepository;
import com.commerceos.platformops.internal.billing.SubscriptionBillingOperationJdbcRepository.BillingOperationRecord;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Reconciles missed webhooks and ambiguous/pending subscription billing operations against the
 * authoritative platform provider API. All provider HTTP calls execute strictly outside DB
 * transactions; ambiguous initiations lacking an external subscription ID are escalated to
 * {@code RECONCILIATION_REQUIRED} without blind {@code POST} retries.
 */
@Service
public class PlatformBillingReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(PlatformBillingReconciliationService.class);

    private final PlatformBillingWebhookProcessor webhookProcessor;
    private final SubscriptionBillingOperationJdbcRepository operationRepository;
    private final PlatformSubscriptionProviderPort providerPort;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;

    public PlatformBillingReconciliationService(
            PlatformBillingWebhookProcessor webhookProcessor,
            SubscriptionBillingOperationJdbcRepository operationRepository,
            PlatformSubscriptionProviderPort providerPort,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder) {
        this.webhookProcessor = Objects.requireNonNull(webhookProcessor, "webhookProcessor must not be null");
        this.operationRepository = Objects.requireNonNull(operationRepository, "operationRepository must not be null");
        this.providerPort = Objects.requireNonNull(providerPort, "providerPort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
    }

    public record ReconcileOperationsOutcome(int scanned, int reconciled, int escalated, int unavailable) {}

    public PlatformBillingWebhookProcessor.BatchOutcome reconcileDueWebhooks(String workerId, int batchSize) {
        return webhookProcessor.processDueEvents(workerId, batchSize);
    }

    public ReconcileOperationsOutcome reconcileTenantOperations(UUID tenantId, String workerId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        List<BillingOperationRecord> ops = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> operationRepository.findOperationsNeedingReconciliation(tenantId, batchSize));
        int reconciled = 0;
        int escalated = 0;
        int unavailable = 0;
        for (BillingOperationRecord op : ops) {
            if (op.externalSubscriptionId() == null
                    || op.externalSubscriptionId().isBlank()) {
                escalated += escalateUnknownWithoutExternalId(op, workerId);
                continue;
            }
            // Provider network I/O runs strictly OUTSIDE any DB transaction.
            FetchSubscriptionOutcome outcome = providerPort.fetchSubscription(op.externalSubscriptionId());
            if (outcome instanceof FetchSubscriptionOutcome.Found found) {
                if (applyFetchedSnapshot(op, found.snapshot(), workerId)) {
                    reconciled++;
                }
            } else if (outcome instanceof FetchSubscriptionOutcome.NotFound) {
                tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                    operationRepository.markRejectedByReconciliationInTx(
                            tenantId,
                            op.id(),
                            "not_found",
                            "PROVIDER_SUBSCRIPTION_NOT_FOUND",
                            "Provider reported subscription does not exist during reconciliation.",
                            Instant.now());
                    return null;
                });
                reconciled++;
            } else {
                unavailable++;
            }
        }
        return new ReconcileOperationsOutcome(ops.size(), reconciled, escalated, unavailable);
    }

    private boolean applyFetchedSnapshot(
            BillingOperationRecord op, ProviderSubscriptionSnapshot snap, String workerId) {
        String eventType = mapStatusToSyntheticEvent(snap.status());
        if (eventType == null) {
            return false;
        }
        if ("subscription.cancelled".equals(eventType) || "subscription.expired".equals(eventType)) {
            tenantTxExecutor.executeInTenantTransaction(op.tenantId(), () -> {
                operationRepository.markRejectedByReconciliationInTx(
                        op.tenantId(),
                        op.id(),
                        snap.status(),
                        "PROVIDER_SUBSCRIPTION_" + snap.status().toUpperCase(Locale.ROOT),
                        "Provider reported terminal status " + snap.status() + " before activation.",
                        Instant.now());
                return null;
            });
            return true;
        }
        boolean hasPaidEvidence = "active".equalsIgnoreCase(snap.status()) && snap.paidCount() >= 1;
        EventObservation obs = new EventObservation(
                eventType,
                snap.status(),
                snap.providerPlanId(),
                null,
                hasPaidEvidence ? "captured" : null,
                snap.currentStart(),
                snap.currentEnd(),
                null,
                Instant.now(),
                snap.paidCount(),
                hasPaidEvidence);
        var result = webhookProcessor.applyObservationForTenant(
                op.tenantId(),
                op.subscriptionId(),
                obs,
                "reconcile:" + workerId + ":" + op.id(),
                TransitionAuthority.RECONCILIATION_JOB);
        return "PROCESSED".equals(result.status());
    }

    private int escalateUnknownWithoutExternalId(BillingOperationRecord op, String workerId) {
        if ("RECONCILIATION_REQUIRED".equals(op.status())) {
            return 0;
        }
        tenantTxExecutor.executeInTenantTransaction(op.tenantId(), () -> {
            Instant now = Instant.now();
            operationRepository.markReconciliationRequiredInTx(
                    op.tenantId(),
                    op.id(),
                    "MISSING_EXTERNAL_SUBSCRIPTION_ID",
                    "Initiation outcome unknown with no external subscription ID; manual check required.",
                    now);
            auditRecorder.recordPlatform(new PlatformAuditEntry(
                    "platform-billing-reconciler:" + workerId,
                    ActorType.SYSTEM,
                    "PLATFORM_BILLING_MANUAL_RECONCILIATION_REQUIRED",
                    "subscription_billing_operations/" + op.id(),
                    op.tenantId(),
                    AuditResult.FAILURE,
                    Map.of("operationKey", op.operationKey(), "status", op.status()),
                    now,
                    op.id().toString()));
            return null;
        });
        log.warn("Escalated ambiguous billing op {} without external ID for tenant {}", op.id(), op.tenantId());
        return 1;
    }

    private static String mapStatusToSyntheticEvent(String providerStatus) {
        if (providerStatus == null) {
            return null;
        }
        return switch (providerStatus.trim().toLowerCase(Locale.ROOT)) {
            case "active" -> "subscription.activated";
            case "pending" -> "subscription.pending";
            case "halted" -> "subscription.halted";
            case "paused" -> "subscription.paused";
            case "cancelled" -> "subscription.cancelled";
            case "completed" -> "subscription.completed";
            case "expired" -> "subscription.expired";
            default -> null;
        };
    }
}
