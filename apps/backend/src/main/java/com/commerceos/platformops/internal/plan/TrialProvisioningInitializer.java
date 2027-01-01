package com.commerceos.platformops.internal.plan;

import com.commerceos.platformops.application.PlanCatalogService;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.tenancy.TenantProvisionedEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.MDC;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Initializes exactly one server-controlled {@code TRIALING} subscription inside the authoritative
 * tenant provisioning transaction without coupling {@code tenancy} to {@code platformops}.
 * Fails closed if the configured default plan is missing or inactive so provisioning rolls back
 * atomically. Does not grant runtime feature entitlements ({@code BLOCKED_BY_PENDING_PHASE_10E}).
 */
@Component
public class TrialProvisioningInitializer {

    private final PlanCatalogService planCatalogService;
    private final SubscriptionJdbcRepository subscriptionRepository;
    private final TrialProperties trialProperties;
    private final AuditRecorder auditRecorder;

    public TrialProvisioningInitializer(
            PlanCatalogService planCatalogService,
            SubscriptionJdbcRepository subscriptionRepository,
            TrialProperties trialProperties,
            AuditRecorder auditRecorder) {
        this.planCatalogService = Objects.requireNonNull(planCatalogService, "planCatalogService must not be null");
        this.subscriptionRepository =
                Objects.requireNonNull(subscriptionRepository, "subscriptionRepository must not be null");
        this.trialProperties = Objects.requireNonNull(trialProperties, "trialProperties must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
    }

    @EventListener
    public void onTenantProvisioned(TenantProvisionedEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        PlanDefinition plan = planCatalogService
                .findActivePlan(trialProperties.defaultPlanCode())
                .orElseThrow(() -> new IllegalStateException(
                        "Configured default trial plan is missing or inactive: " + trialProperties.defaultPlanCode()));

        Instant periodStart = event.occurredAt();
        Instant trialEnd = periodStart.plus(Duration.ofDays(trialProperties.durationDays()));
        java.util.Optional<java.util.UUID> createdId = subscriptionRepository.ensureInitialTrialSubscription(
                event.tenantId(),
                plan.id(),
                plan.code(),
                plan.version(),
                plan.monthlyPricePaise(),
                plan.pricingProvisional(),
                periodStart,
                trialEnd,
                periodStart);
        if (createdId.isPresent()) {
            subscriptionRepository.insertTermsHistoryInTx(
                    event.tenantId(),
                    createdId.get(),
                    "TRIAL_STARTED",
                    plan,
                    periodStart,
                    trialEnd,
                    null,
                    "TRIALING",
                    null,
                    ActorType.SYSTEM.name(),
                    "system:tenant-provisioning",
                    "Initial server-controlled trial",
                    periodStart);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("planCode", plan.code());
            metadata.put("planVersion", plan.version());
            metadata.put("state", "TRIALING");
            metadata.put("trialDays", trialProperties.durationDays());
            metadata.put("trialEnd", trialEnd.toString());
            metadata.put("provisionalCommercialPolicy", plan.pricingProvisional());
            metadata.put("entitlementEnforcementGate", "BLOCKED_BY_PENDING_PHASE_10E");

            auditRecorder.recordTenant(new TenantAuditEntry(
                    event.tenantId(),
                    "system:tenant-provisioning",
                    ActorType.SYSTEM,
                    null,
                    "TRIAL_SUBSCRIPTION_INITIALIZED",
                    "subscription:initial",
                    AuditResult.SUCCESS,
                    metadata,
                    periodStart,
                    MDC.get("traceId")));
        }
    }
}
