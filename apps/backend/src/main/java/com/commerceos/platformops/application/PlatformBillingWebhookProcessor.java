package com.commerceos.platformops.application;

import com.commerceos.platformops.application.PlatformBillingWebhookService.MinimizedBillingPayload;
import com.commerceos.platformops.application.SubscriptionLifecyclePolicy.TransitionAuthority;
import com.commerceos.platformops.application.SubscriptionLifecyclePolicy.TransitionRequest;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator.Action;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator.CurrentSubscriptionSnapshot;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator.EventObservation;
import com.commerceos.platformops.internal.billing.PlatformBillingEventTranslator.TranslationDecision;
import com.commerceos.platformops.internal.billing.PlatformBillingPayloadCodec;
import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
import com.commerceos.platformops.internal.billing.PlatformWebhookEventJdbcRepository;
import com.commerceos.platformops.internal.billing.PlatformWebhookEventJdbcRepository.PlatformWebhookEventRecord;
import com.commerceos.platformops.internal.billing.PlatformWebhookEventJdbcRepository.SubscriptionRoutingLookup;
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
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Durable asynchronous processor for {@code public.platform_webhook_events}. Resolves tenant
 * ownership strictly via {@code resolve_subscription_by_external_id}, applies guarded lifecycle
 * transitions inside short tenant-scoped transactions, fences worker completions by lease
 * generation, and routes unknown references or plan mismatches to {@code RECONCILIATION_REQUIRED}.
 */
@Service
public class PlatformBillingWebhookProcessor {

    private static final Logger log = LoggerFactory.getLogger(PlatformBillingWebhookProcessor.class);

    private final PlatformWebhookEventJdbcRepository webhookRepository;
    private final PlatformBillingPayloadCodec payloadCodec;
    private final SubscriptionJdbcRepository subscriptionRepository;
    private final SubscriptionBillingOperationJdbcRepository operationRepository;
    private final PlanCatalogRepository planCatalogRepository;
    private final SaasBillingInvoiceService invoiceService;
    private final OutboxPublisher outboxPublisher;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final PlatformBillingProperties properties;
    private final ObjectMapper objectMapper;
    private final AuditRecorder auditRecorder;
    private final MeterRegistry meterRegistry;

    public PlatformBillingWebhookProcessor(
            PlatformWebhookEventJdbcRepository webhookRepository,
            PlatformBillingPayloadCodec payloadCodec,
            SubscriptionJdbcRepository subscriptionRepository,
            SubscriptionBillingOperationJdbcRepository operationRepository,
            PlanCatalogRepository planCatalogRepository,
            SaasBillingInvoiceService invoiceService,
            OutboxPublisher outboxPublisher,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            PlatformBillingProperties properties,
            ObjectMapper objectMapper,
            AuditRecorder auditRecorder,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.webhookRepository = Objects.requireNonNull(webhookRepository, "webhookRepository must not be null");
        this.payloadCodec = Objects.requireNonNull(payloadCodec, "payloadCodec must not be null");
        this.subscriptionRepository =
                Objects.requireNonNull(subscriptionRepository, "subscriptionRepository must not be null");
        this.operationRepository = Objects.requireNonNull(operationRepository, "operationRepository must not be null");
        this.planCatalogRepository =
                Objects.requireNonNull(planCatalogRepository, "planCatalogRepository must not be null");
        this.invoiceService = Objects.requireNonNull(invoiceService, "invoiceService must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public record BatchOutcome(
            int claimed, int processed, int ignored, int reconciliationRequired, int retried, int failed) {}

    record ApplyOutcome(String status, String errorSummary, UUID tenantId, UUID subscriptionId) {}

    public BatchOutcome processDueEvents(String leaseOwner, int batchLimit) {
        Objects.requireNonNull(leaseOwner, "leaseOwner must not be null");
        Instant dbNow = webhookRepository.dbClockNow();
        List<PlatformWebhookEventRecord> claimed = webhookRepository.claimDueEvents(
                leaseOwner, dbNow.plus(properties.webhook().staleLeaseDuration()), dbNow, Math.max(1, batchLimit));
        int processed = 0;
        int ignored = 0;
        int recon = 0;
        int retried = 0;
        int failed = 0;
        for (PlatformWebhookEventRecord event : claimed) {
            String outcome = processSingleClaimedEvent(event, leaseOwner);
            switch (outcome) {
                case "PROCESSED" -> processed++;
                case "IGNORED" -> ignored++;
                case "RECONCILIATION_REQUIRED" -> recon++;
                case "RETRIED" -> retried++;
                case "FAILED" -> failed++;
                default -> {
                    // Lease lost to another worker.
                }
            }
        }
        return new BatchOutcome(claimed.size(), processed, ignored, recon, retried, failed);
    }

    private String processSingleClaimedEvent(PlatformWebhookEventRecord event, String leaseOwner) {
        try {
            MinimizedBillingPayload payload = decodePayload(event);
            if (payload.externalSubscriptionId() == null) {
                return markUnmatched(event, leaseOwner, payload, "MISSING_EXTERNAL_SUBSCRIPTION_ID");
            }
            Optional<SubscriptionRoutingLookup> routingOpt = webhookRepository.resolveSubscriptionByExternalId(
                    event.provider(), payload.externalSubscriptionId());
            if (routingOpt.isEmpty()) {
                return markUnmatched(event, leaseOwner, payload, "UNKNOWN_EXTERNAL_SUBSCRIPTION_ID");
            }
            SubscriptionRoutingLookup routing = routingOpt.get();
            ApplyOutcome result = tenantTxExecutor.executeInTenantTransaction(
                    routing.tenantId(),
                    () -> applyInTenantTx(
                            routing, payload, event.providerEventId(), TransitionAuthority.VERIFIED_PROVIDER_EVENT));
            return completeWithFence(event, leaseOwner, result);
        } catch (RuntimeException ex) {
            return handleProcessingFailure(event, leaseOwner, ex);
        }
    }

    ApplyOutcome applyObservationForTenant(
            UUID tenantId,
            UUID subscriptionId,
            EventObservation observation,
            String eventRef,
            TransitionAuthority authority) {
        SubscriptionRoutingLookup routing = new SubscriptionRoutingLookup(tenantId, "ACTIVE", subscriptionId, null, 0L);
        MinimizedBillingPayload payload = new MinimizedBillingPayload(
                eventRef,
                observation.eventType(),
                observation.eventOccurredAt() == null
                        ? null
                        : observation.eventOccurredAt().getEpochSecond(),
                null,
                observation.providerPlanId(),
                observation.providerStatus(),
                observation.currentStart() == null
                        ? null
                        : observation.currentStart().getEpochSecond(),
                observation.currentEnd() == null
                        ? null
                        : observation.currentEnd().getEpochSecond(),
                observation.chargeAt() == null ? null : observation.chargeAt().getEpochSecond(),
                observation.endedAt() == null ? null : observation.endedAt().getEpochSecond(),
                observation.paidCount(),
                observation.providerPaymentId(),
                observation.paymentStatus(),
                null,
                null);
        return tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> applyInTenantTx(routing, payload, eventRef, authority));
    }

    private ApplyOutcome applyInTenantTx(
            SubscriptionRoutingLookup routing,
            MinimizedBillingPayload payload,
            String eventRef,
            TransitionAuthority authority) {
        Instant dbNow = webhookRepository.dbClockNow();
        UUID tenantId = routing.tenantId();
        // Deterministic lock order: tenants (FOR UPDATE) -> subscriptions (FOR UPDATE).
        tenantDirectory.lockTenantById(tenantId);
        SubscriptionDetailRecord sub = subscriptionRepository
                .lockByIdInTx(tenantId, routing.subscriptionId())
                .orElse(null);
        if (sub == null) {
            return new ApplyOutcome(
                    "RECONCILIATION_REQUIRED", "SUBSCRIPTION_ROW_MISSING", tenantId, routing.subscriptionId());
        }
        Optional<BillingOperationRecord> pendingOp = findMatchingOperation(tenantId, sub);
        String expectedPlanId =
                pendingOp.map(BillingOperationRecord::providerPlanId).orElse(sub.providerPlanId());

        CurrentSubscriptionSnapshot current = new CurrentSubscriptionSnapshot(
                sub.state(),
                sub.billingInterval(),
                sub.periodStart(),
                sub.periodEnd(),
                sub.lastPaidPeriodStart(),
                sub.lastPaidPeriodEnd(),
                sub.lastProviderPaymentId(),
                sub.graceEnd(),
                sub.lastTransitionAt(),
                expectedPlanId);
        EventObservation obs = toObservation(payload);
        TranslationDecision decision = PlatformBillingEventTranslator.evaluate(current, obs, dbNow);
        return executeDecision(sub, pendingOp.orElse(null), obs, decision, eventRef, authority, dbNow);
    }

    private ApplyOutcome executeDecision(
            SubscriptionDetailRecord sub,
            BillingOperationRecord pendingOp,
            EventObservation obs,
            TranslationDecision decision,
            String eventRef,
            TransitionAuthority authority,
            Instant dbNow) {
        if (decision.action() == Action.IGNORE_NOOP) {
            return new ApplyOutcome("IGNORED", decision.reason(), sub.tenantId(), sub.id());
        }
        if (decision.action() == Action.RECONCILIATION_REQUIRED) {
            auditRecorder.recordPlatform(new PlatformAuditEntry(
                    "platform-billing-worker",
                    ActorType.SYSTEM,
                    "PLATFORM_BILLING_RECONCILIATION_REQUIRED",
                    "subscriptions/" + sub.id(),
                    sub.tenantId(),
                    AuditResult.FAILURE,
                    Map.of("reason", decision.reason(), "eventRef", eventRef),
                    dbNow,
                    eventRef));
            return new ApplyOutcome("RECONCILIATION_REQUIRED", decision.reason(), sub.tenantId(), sub.id());
        }
        if (decision.action() == Action.RECORD_MANDATE_AUTHORIZED) {
            subscriptionRepository.updateMandateStatusInTx(
                    sub.tenantId(), sub.id(), "AUTHORIZED", dbNow, null, obs.providerStatus(), dbNow);
            outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                    sub.tenantId(),
                    null,
                    "Subscription",
                    sub.id().toString(),
                    sub.version() + 1,
                    "billing.mandate_authorized",
                    1,
                    Map.of("subscriptionId", sub.id().toString(), "eventRef", eventRef),
                    null,
                    null));
            return new ApplyOutcome("PROCESSED", null, sub.tenantId(), sub.id());
        }
        if (decision.action() == Action.REFRESH_RENEWAL) {
            return applyActivationOrRenewal(sub, pendingOp, obs, decision, eventRef, dbNow);
        }
        SubscriptionLifecyclePolicy.assertTransitionAllowed(new TransitionRequest(
                sub.state(), decision.targetState(), authority, obs.hasVerifiedPaymentEvidence()));
        if (decision.targetState() == SubscriptionState.ACTIVE) {
            return applyActivationOrRenewal(sub, pendingOp, obs, decision, eventRef, dbNow);
        }
        return applyLifecycleStateUpdate(sub, obs, decision, eventRef, dbNow);
    }

    private ApplyOutcome applyActivationOrRenewal(
            SubscriptionDetailRecord sub,
            BillingOperationRecord pendingOp,
            EventObservation obs,
            TranslationDecision decision,
            String eventRef,
            Instant dbNow) {
        UUID effectivePlanId = pendingOp != null ? pendingOp.targetPlanId() : sub.planId();
        var plan = planCatalogRepository
                .findById(effectivePlanId)
                .orElseThrow(() -> new IllegalStateException("Plan definition missing for " + effectivePlanId));
        var updated = subscriptionRepository
                .applyConfirmedActivationWithPlanInTx(
                        sub.tenantId(),
                        sub.id(),
                        sub.version(),
                        plan,
                        obs.providerPlanId(),
                        obs.providerStatus(),
                        decision.periodStart(),
                        decision.periodEnd(),
                        obs.chargeAt(),
                        obs.providerPaymentId(),
                        decision.reason(),
                        dbNow)
                .orElseThrow(
                        () -> new IllegalStateException("Concurrent subscription update conflict for " + sub.id()));
        if (pendingOp != null) {
            operationRepository.markConfirmedInTx(sub.tenantId(), pendingOp.id(), obs.providerStatus(), dbNow);
        }
        String extInvId = obs.providerPaymentId() != null ? obs.providerPaymentId() : eventRef;
        invoiceService.issueConfirmedInvoiceInTx(
                updated, plan, updated.periodStart(), updated.periodEnd(), obs.providerPaymentId(), extInvId, dbNow);
        subscriptionRepository.insertTermsHistoryInTx(
                sub.tenantId(),
                sub.id(),
                mapHistoryEventKind(decision, sub.state()),
                plan,
                updated.periodStart(),
                updated.periodEnd(),
                sub.state().name(),
                updated.state().name(),
                eventRef,
                "WEBHOOK",
                "platform-billing-worker",
                decision.reason(),
                dbNow);
        if (tenantDirectory.restoreTenantActiveFromRestrictedIfEligible(sub.tenantId(), dbNow)) {
            auditRecorder.recordTenant(new TenantAuditEntry(
                    sub.tenantId(),
                    "platform-billing-worker",
                    ActorType.SYSTEM,
                    null,
                    "TENANT_RESTRICTED_RECOVERED",
                    "tenant:" + sub.tenantId(),
                    AuditResult.SUCCESS,
                    Map.of("subscriptionId", sub.id().toString(), "planCode", plan.code(), "eventRef", eventRef),
                    dbNow,
                    eventRef));
            outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                    sub.tenantId(),
                    null,
                    "Tenant",
                    sub.tenantId().toString(),
                    updated.version(),
                    "tenant.restricted_recovered",
                    1,
                    Map.of(
                            "subscriptionId",
                            sub.id().toString(),
                            "planCode",
                            plan.code(),
                            "recoveredAt",
                            dbNow.toString()),
                    null,
                    null));
        }
        recordTenantAudit(sub, updated.state().name(), decision.reason(), eventRef, dbNow);
        return new ApplyOutcome("PROCESSED", null, sub.tenantId(), sub.id());
    }

    private ApplyOutcome applyLifecycleStateUpdate(
            SubscriptionDetailRecord sub,
            EventObservation obs,
            TranslationDecision decision,
            String eventRef,
            Instant dbNow) {
        var plan = planCatalogRepository
                .findById(sub.planId())
                .orElseThrow(() -> new IllegalStateException("Plan definition missing for " + sub.planId()));
        boolean cancelAtPeriodEnd = decision.targetState() == SubscriptionState.CANCELLED || sub.cancelAtPeriodEnd();
        var updated = subscriptionRepository
                .applyTransitionInTx(new TransitionUpdateCommand(
                        sub.tenantId(),
                        sub.id(),
                        sub.version(),
                        decision.targetState(),
                        decision.periodStart(),
                        decision.periodEnd(),
                        sub.trialEnd(),
                        decision.graceEnd(),
                        sub.lastPaidPeriodStart(),
                        sub.lastPaidPeriodEnd(),
                        sub.lastProviderPaymentId(),
                        obs.providerStatus(),
                        cancelAtPeriodEnd,
                        decision.cancelledAt() != null ? decision.cancelledAt() : sub.cancelledAt(),
                        decision.expiredAt() != null ? decision.expiredAt() : sub.expiredAt(),
                        decision.reason(),
                        dbNow))
                .orElseThrow(
                        () -> new IllegalStateException("Concurrent subscription update conflict for " + sub.id()));
        subscriptionRepository.insertTermsHistoryInTx(
                sub.tenantId(),
                sub.id(),
                mapHistoryEventKind(decision, sub.state()),
                plan,
                updated.periodStart(),
                updated.periodEnd(),
                sub.state().name(),
                updated.state().name(),
                eventRef,
                "WEBHOOK",
                "platform-billing-worker",
                decision.reason(),
                dbNow);
        recordPostTransitionSideEffects(sub, updated, decision, eventRef, dbNow);
        recordTenantAudit(sub, updated.state().name(), decision.reason(), eventRef, dbNow);
        return new ApplyOutcome("PROCESSED", null, sub.tenantId(), sub.id());
    }

    private void recordPostTransitionSideEffects(
            SubscriptionDetailRecord prev,
            SubscriptionDetailRecord updated,
            TranslationDecision decision,
            String eventRef,
            Instant dbNow) {
        if (decision.targetState() == SubscriptionState.PAST_DUE) {
            var rec = properties.recovery();
            Instant nextRetry = PlatformBillingEventTranslator.computeBoundedRetryAt(
                    prev.renewalFailureCount() + 1, rec.baseRetryHours(), rec.maxRetryHours(), dbNow);
            subscriptionRepository.recordRenewalFailureInTx(
                    prev.tenantId(), prev.id(), dbNow, decision.graceEnd(), nextRetry, dbNow);
            outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                    prev.tenantId(),
                    null,
                    "Subscription",
                    prev.id().toString(),
                    updated.version(),
                    "billing.renewal_failed",
                    1,
                    Map.of(
                            "subscriptionId", prev.id().toString(),
                            "graceEnd", String.valueOf(decision.graceEnd()),
                            "nextRetryAt", nextRetry.toString(),
                            "eventRef", eventRef),
                    null,
                    null));
        } else if (decision.targetState() == SubscriptionState.CANCELLED) {
            subscriptionRepository.updateMandateStatusInTx(
                    prev.tenantId(), prev.id(), "CANCELLED", dbNow, null, updated.providerStatus(), dbNow);
            outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                    prev.tenantId(),
                    null,
                    "Subscription",
                    prev.id().toString(),
                    updated.version(),
                    "billing.subscription_cancelled",
                    1,
                    Map.of("subscriptionId", prev.id().toString(), "eventRef", eventRef),
                    null,
                    null));
        } else if (decision.targetState() == SubscriptionState.EXPIRED
                && tenantDirectory.transitionTenantToRestrictedIfActive(prev.tenantId(), dbNow)) {
            auditRecorder.recordTenant(new TenantAuditEntry(
                    prev.tenantId(),
                    "platform-billing-worker",
                    ActorType.SYSTEM,
                    null,
                    "TENANT_RESTRICTED_SUBSCRIPTION_EXPIRED",
                    "tenant:" + prev.tenantId(),
                    AuditResult.SUCCESS,
                    Map.of("subscriptionId", prev.id().toString(), "reason", decision.reason(), "eventRef", eventRef),
                    dbNow,
                    eventRef));
            outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                    prev.tenantId(),
                    null,
                    "Subscription",
                    prev.id().toString(),
                    updated.version(),
                    "billing.grace_expired",
                    1,
                    Map.of(
                            "subscriptionId",
                            prev.id().toString(),
                            "expiredAt",
                            dbNow.toString(),
                            "tenantRestricted",
                            true),
                    null,
                    null));
        }
    }

    private static String mapHistoryEventKind(TranslationDecision decision, SubscriptionState previousState) {
        if (decision.action() == Action.REFRESH_RENEWAL) {
            return "RENEWED";
        }
        return switch (decision.targetState()) {
            case ACTIVE -> previousState == SubscriptionState.PAUSED ? "RESUMED" : "ACTIVATED";
            case PAST_DUE -> "PAST_DUE";
            case PAUSED -> "PAUSED";
            case CANCELLED -> "CANCELLED";
            case EXPIRED -> "EXPIRED";
            default -> "PLAN_CHANGED";
        };
    }

    private Optional<BillingOperationRecord> findMatchingOperation(UUID tenantId, SubscriptionDetailRecord sub) {
        if (sub.pendingOperationId() != null) {
            return operationRepository.findById(tenantId, sub.pendingOperationId());
        }
        if (sub.externalSubscriptionId() != null && sub.provider() != null) {
            return operationRepository.findByExternalSubscriptionId(
                    tenantId, sub.provider(), sub.externalSubscriptionId());
        }
        return Optional.empty();
    }

    private String markUnmatched(
            PlatformWebhookEventRecord event, String leaseOwner, MinimizedBillingPayload payload, String reason) {
        Instant dbNow = webhookRepository.dbClockNow();
        auditRecorder.recordPlatform(new PlatformAuditEntry(
                "platform-billing-worker",
                ActorType.SYSTEM,
                "PLATFORM_BILLING_UNMATCHED_WEBHOOK",
                "platform_webhook_events/" + event.id(),
                null,
                AuditResult.FAILURE,
                Map.of(
                        "providerEventId", event.providerEventId(),
                        "eventType", event.eventType(),
                        "reason", reason),
                dbNow,
                event.providerEventId()));
        int updated = webhookRepository.markCompletedWithLease(
                event.id(), leaseOwner, event.leaseGeneration(), "RECONCILIATION_REQUIRED", null, null, reason, dbNow);
        incrementOutcome("reconciliation_required");
        return updated == 1 ? "RECONCILIATION_REQUIRED" : "LEASE_LOST";
    }

    private String completeWithFence(PlatformWebhookEventRecord event, String leaseOwner, ApplyOutcome result) {
        Instant dbNow = webhookRepository.dbClockNow();
        int updated = webhookRepository.markCompletedWithLease(
                event.id(),
                leaseOwner,
                event.leaseGeneration(),
                result.status(),
                result.tenantId(),
                result.subscriptionId(),
                result.errorSummary(),
                dbNow);
        if (updated == 1) {
            incrementOutcome(result.status().toLowerCase());
            return result.status();
        }
        return "LEASE_LOST";
    }

    private String handleProcessingFailure(PlatformWebhookEventRecord event, String leaseOwner, RuntimeException ex) {
        Instant dbNow = webhookRepository.dbClockNow();
        int nextAttempt = event.attempts() + 1;
        boolean terminal = nextAttempt >= event.maxAttempts();
        int baseSec = properties.webhook().baseRetrySeconds();
        int maxSec = properties.webhook().maxRetrySeconds();
        long delaySec = Math.min(maxSec, (long) baseSec * (1L << Math.min(nextAttempt, 10)));
        Instant nextRetry = terminal ? null : dbNow.plusSeconds(delaySec);
        String safeMsg = SafeMetadataSanitizer.sanitizeSummary(ex.getMessage(), 240);
        log.warn("Platform billing webhook {} processing failed (attempt {}): {}", event.id(), nextAttempt, safeMsg);
        int updated = webhookRepository.scheduleRetryOrTerminalFailureWithLease(
                event.id(), leaseOwner, event.leaseGeneration(), terminal, nextRetry, safeMsg, dbNow);
        if (updated != 1) {
            return "LEASE_LOST";
        }
        incrementOutcome(terminal ? "failed" : "retried");
        return terminal ? "FAILED" : "RETRIED";
    }

    private MinimizedBillingPayload decodePayload(PlatformWebhookEventRecord event) {
        String json = payloadCodec.decode(
                event.id(), event.provider(), event.environment(), event.encryptedPayload(), event.encryptionKeyId());
        return objectMapper.readValue(json, MinimizedBillingPayload.class);
    }

    private static EventObservation toObservation(MinimizedBillingPayload p) {
        boolean verifiedPayment = isVerifiedPayment(p);
        return new EventObservation(
                p.eventType(),
                p.providerStatus(),
                p.providerPlanId(),
                p.providerPaymentId(),
                p.paymentStatus(),
                toInstant(p.currentStartEpochSeconds()),
                toInstant(p.currentEndEpochSeconds()),
                toInstant(p.chargeAtEpochSeconds()),
                toInstant(p.endedAtEpochSeconds()),
                toInstant(p.eventCreatedAtEpochSeconds()),
                p.paidCount() == null ? 0 : p.paidCount(),
                verifiedPayment);
    }

    private static boolean isVerifiedPayment(MinimizedBillingPayload p) {
        if ("captured".equalsIgnoreCase(p.paymentStatus())) {
            return true;
        }
        return "active".equalsIgnoreCase(p.providerStatus()) && p.paidCount() != null && p.paidCount() >= 1;
    }

    private void recordTenantAudit(
            SubscriptionDetailRecord sub, String newState, String reason, String eventRef, Instant dbNow) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                sub.tenantId(),
                "platform-billing-worker",
                ActorType.SYSTEM,
                null,
                "SUBSCRIPTION_LIFECYCLE_UPDATED",
                "subscriptions/" + sub.id(),
                AuditResult.SUCCESS,
                Map.of(
                        "previousState", sub.state().name(),
                        "newState", newState,
                        "reason", reason),
                dbNow,
                eventRef));
    }

    private void incrementOutcome(String outcome) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("commerceos.billing.webhooks.processed", "outcome", outcome)
                    .increment();
        }
    }

    private static Instant toInstant(Long epochSeconds) {
        return epochSeconds == null || epochSeconds <= 0L ? null : Instant.ofEpochSecond(epochSeconds);
    }
}
