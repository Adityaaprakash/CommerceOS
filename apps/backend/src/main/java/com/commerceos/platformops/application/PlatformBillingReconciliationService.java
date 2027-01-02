package com.commerceos.platformops.application;

import com.commerceos.platformops.application.SubscriptionLifecyclePolicy.TransitionAuthority;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator.EventObservation;
import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.FetchSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.ProviderSubscriptionSnapshot;
import com.commerceos.platformops.internal.billing.SubscriptionBillingOperationJdbcRepository;
import com.commerceos.platformops.internal.billing.SubscriptionBillingOperationJdbcRepository.BillingOperationRecord;
import com.commerceos.platformops.internal.plan.PlanCatalogRepository;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.SubscriptionDetailRecord;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.TransitionUpdateCommand;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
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
    private final SubscriptionJdbcRepository subscriptionRepository;
    private final PlanCatalogRepository planCatalogRepository;
    private final OutboxPublisher outboxPublisher;
    private final PlatformBillingProperties properties;
    private final PlatformSubscriptionProviderPort providerPort;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;

    public PlatformBillingReconciliationService(
            PlatformBillingWebhookProcessor webhookProcessor,
            SubscriptionBillingOperationJdbcRepository operationRepository,
            SubscriptionJdbcRepository subscriptionRepository,
            PlanCatalogRepository planCatalogRepository,
            OutboxPublisher outboxPublisher,
            PlatformBillingProperties properties,
            PlatformSubscriptionProviderPort providerPort,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder) {
        this.webhookProcessor = Objects.requireNonNull(webhookProcessor, "webhookProcessor must not be null");
        this.operationRepository = Objects.requireNonNull(operationRepository, "operationRepository must not be null");
        this.subscriptionRepository =
                Objects.requireNonNull(subscriptionRepository, "subscriptionRepository must not be null");
        this.planCatalogRepository =
                Objects.requireNonNull(planCatalogRepository, "planCatalogRepository must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.providerPort = Objects.requireNonNull(providerPort, "providerPort must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
    }

    public record ReconcileOperationsOutcome(int scanned, int reconciled, int escalated, int unavailable) {}

    public record GraceAndPreDebitOutcome(int graceExpired, int preDebitQueued) {}

    public GraceAndPreDebitOutcome processGraceAndPreDebitForTenant(
            UUID tenantId, String workerId, int batchSize, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        int graceExpired = expireDueGraceSubscriptions(tenantId, workerId, batchSize, now);
        int preDebitQueued = queueDuePreDebitNotifications(tenantId, batchSize, now);
        return new GraceAndPreDebitOutcome(graceExpired, preDebitQueued);
    }

    private int expireDueGraceSubscriptions(UUID tenantId, String workerId, int batchSize, Instant now) {
        List<SubscriptionDetailRecord> due = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> subscriptionRepository.findGraceExpiredInTenant(tenantId, now, batchSize));
        int count = 0;
        for (SubscriptionDetailRecord sub : due) {
            if (!PlatformBillingEventTranslator.isGraceExpired(sub.state(), sub.graceEnd(), now)) {
                continue;
            }
            Boolean expired = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                // Deterministic lock order: tenants (FOR UPDATE) -> subscriptions (FOR UPDATE).
                tenantDirectory.lockTenantById(tenantId);
                var locked =
                        subscriptionRepository.lockByIdInTx(tenantId, sub.id()).orElse(null);
                if (locked == null
                        || !PlatformBillingEventTranslator.isGraceExpired(locked.state(), locked.graceEnd(), now)) {
                    return false;
                }
                var plan = planCatalogRepository.findById(locked.planId()).orElse(null);
                var updated = subscriptionRepository.applyTransitionInTx(new TransitionUpdateCommand(
                        tenantId,
                        locked.id(),
                        locked.version(),
                        SubscriptionState.EXPIRED,
                        locked.periodStart(),
                        locked.periodEnd(),
                        locked.trialEnd(),
                        locked.graceEnd(),
                        locked.lastPaidPeriodStart(),
                        locked.lastPaidPeriodEnd(),
                        locked.lastProviderPaymentId(),
                        locked.providerStatus(),
                        locked.cancelAtPeriodEnd(),
                        locked.cancelledAt(),
                        now,
                        "GRACE_PERIOD_EXPIRED",
                        now));
                if (updated.isEmpty()) {
                    return false;
                }
                boolean enteredRestricted = tenantDirectory.transitionTenantToRestrictedIfActive(tenantId, now);
                if (plan != null) {
                    subscriptionRepository.insertTermsHistoryInTx(
                            tenantId,
                            locked.id(),
                            "EXPIRED",
                            plan,
                            locked.periodStart(),
                            locked.periodEnd(),
                            locked.state().name(),
                            SubscriptionState.EXPIRED.name(),
                            "grace-expiry:" + workerId + ":" + locked.id(),
                            "SYSTEM",
                            workerId,
                            "GRACE_PERIOD_EXPIRED",
                            now);
                }
                if (enteredRestricted) {
                    auditRecorder.recordTenant(new TenantAuditEntry(
                            tenantId,
                            workerId,
                            ActorType.SYSTEM,
                            null,
                            "TENANT_RESTRICTED_GRACE_EXPIRED",
                            "tenant:" + tenantId,
                            AuditResult.SUCCESS,
                            Map.of(
                                    "subscriptionId",
                                    locked.id().toString(),
                                    "reason",
                                    "GRACE_PERIOD_EXPIRED",
                                    "expiredAt",
                                    now.toString()),
                            now,
                            locked.id().toString()));
                    auditRecorder.recordPlatform(new PlatformAuditEntry(
                            "platform-billing-worker:" + workerId,
                            ActorType.SYSTEM,
                            "PLATFORM_TENANT_RESTRICTED_GRACE_EXPIRED",
                            "tenants/" + tenantId,
                            tenantId,
                            AuditResult.SUCCESS,
                            Map.of("subscriptionId", locked.id().toString(), "expiredAt", now.toString()),
                            now,
                            locked.id().toString()));
                }
                outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                        tenantId,
                        null,
                        "Subscription",
                        locked.id().toString(),
                        updated.get().version(),
                        "billing.grace_expired",
                        1,
                        Map.of(
                                "subscriptionId",
                                locked.id().toString(),
                                "expiredAt",
                                now.toString(),
                                "tenantRestricted",
                                enteredRestricted),
                        null,
                        null));
                return true;
            });
            if (Boolean.TRUE.equals(expired)) {
                count++;
            }
        }
        return count;
    }

    private int queueDuePreDebitNotifications(UUID tenantId, int batchSize, Instant now) {
        var rec = properties.recovery();
        Instant windowEnd = now.plusSeconds(rec.preDebitLeadHours() * 3_600L);
        List<SubscriptionDetailRecord> candidates = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> subscriptionRepository.findPreDebitEligibleInTenant(tenantId, windowEnd, batchSize));
        int count = 0;
        for (SubscriptionDetailRecord sub : candidates) {
            if (!PlatformBillingEventTranslator.isPreDebitDue(
                    sub.state(), sub.nextChargeAt(), rec.preDebitLeadHours(), now)) {
                continue;
            }
            String ref = "predebit:" + sub.id() + ":" + sub.nextChargeAt().getEpochSecond();
            boolean requiresAfa = sub.unitPricePaise() != null && sub.unitPricePaise() > rec.afaThresholdPaise();
            Integer queued = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                int rows =
                        subscriptionRepository.markPreDebitQueuedInTx(tenantId, sub.id(), sub.nextChargeAt(), ref, now);
                if (rows == 1) {
                    outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                            tenantId,
                            null,
                            "Subscription",
                            sub.id().toString(),
                            sub.version() + 1,
                            "billing.pre_debit_due",
                            1,
                            Map.of(
                                    "subscriptionId",
                                    sub.id().toString(),
                                    "preDebitReference",
                                    ref,
                                    "scheduledFor",
                                    sub.nextChargeAt().toString(),
                                    "requiresAfa",
                                    requiresAfa),
                            null,
                            null));
                }
                return rows;
            });
            if (queued != null && queued == 1) {
                count++;
            }
        }
        return count;
    }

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
        int scanned = ops.size();
        java.util.Set<String> checkedExtIds = new java.util.HashSet<>();
        for (BillingOperationRecord op : ops) {
            if (op.externalSubscriptionId() == null
                    || op.externalSubscriptionId().isBlank()) {
                escalated += escalateUnknownWithoutExternalId(op, workerId);
                continue;
            }
            checkedExtIds.add(op.externalSubscriptionId());
            // Provider network I/O runs strictly OUTSIDE any DB transaction.
            FetchSubscriptionOutcome outcome = providerPort.fetchSubscription(op.externalSubscriptionId());
            if (outcome instanceof FetchSubscriptionOutcome.Found found) {
                if (applyFetchedSnapshot(op.tenantId(), op.subscriptionId(), op.id(), found.snapshot(), workerId)) {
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
        ReconcileOperationsOutcome subOutcome = reconcileRecoverableSubscription(tenantId, workerId, checkedExtIds);
        return new ReconcileOperationsOutcome(
                scanned + subOutcome.scanned(),
                reconciled + subOutcome.reconciled(),
                escalated,
                unavailable + subOutcome.unavailable());
    }

    private ReconcileOperationsOutcome reconcileRecoverableSubscription(
            UUID tenantId, String workerId, java.util.Set<String> checkedExtIds) {
        // Also reconcile PAST_DUE / PAUSED effective subscriptions whose original initiation op is already CONFIRMED.
        SubscriptionDetailRecord recoverable = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> subscriptionRepository
                        .findEffectiveOrLatestDetail(tenantId)
                        .filter(s -> (s.state() == SubscriptionState.PAST_DUE || s.state() == SubscriptionState.PAUSED)
                                && s.externalSubscriptionId() != null
                                && !checkedExtIds.contains(s.externalSubscriptionId()))
                        .orElse(null));
        if (recoverable == null) {
            return new ReconcileOperationsOutcome(0, 0, 0, 0);
        }
        FetchSubscriptionOutcome outcome = providerPort.fetchSubscription(recoverable.externalSubscriptionId());
        if (outcome instanceof FetchSubscriptionOutcome.Found found) {
            int rec = applyFetchedSnapshot(tenantId, recoverable.id(), null, found.snapshot(), workerId) ? 1 : 0;
            return new ReconcileOperationsOutcome(1, rec, 0, 0);
        }
        int unavail = outcome instanceof FetchSubscriptionOutcome.Unavailable ? 1 : 0;
        return new ReconcileOperationsOutcome(1, 0, 0, unavail);
    }

    private boolean applyFetchedSnapshot(
            UUID tenantId, UUID subscriptionId, UUID operationId, ProviderSubscriptionSnapshot snap, String workerId) {
        String eventType = mapStatusToSyntheticEvent(snap.status());
        if (eventType == null) {
            return false;
        }
        if (operationId != null
                && ("subscription.cancelled".equals(eventType) || "subscription.expired".equals(eventType))) {
            tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                operationRepository.markRejectedByReconciliationInTx(
                        tenantId,
                        operationId,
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
                snap.chargeAt(),
                null,
                Instant.now(),
                snap.paidCount(),
                hasPaidEvidence);
        String refId = operationId != null ? operationId.toString() : subscriptionId.toString();
        var result = webhookProcessor.applyObservationForTenant(
                tenantId,
                subscriptionId,
                obs,
                "reconcile:" + workerId + ":" + refId,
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
