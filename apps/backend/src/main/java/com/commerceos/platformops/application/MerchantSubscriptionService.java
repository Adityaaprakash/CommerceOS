package com.commerceos.platformops.application;

import com.commerceos.platformops.application.MerchantOnboardingDtos.TrialSubscriptionView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.MerchantSubscriptionResponse;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.PlanCatalogItemView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.PlanEntitlementView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.SubscriptionTermsSnapshotView;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.SubscriptionDetailRecord;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.TermsHistoryRecord;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Tenant-scoped merchant SaaS subscription read facade requiring {@code OWNER}
 * ({@link WorkspacePermission#BILLING_MANAGE}). Preserves {@code FailClosedEntitlementChecker}
 * ({@code BLOCKED_BY_PENDING_PHASE_10E}) and never exposes provider secrets or commerce records.
 */
@Service
public class MerchantSubscriptionService {

    private static final String ENTITLEMENT_GATE_10E = "BLOCKED_BY_PENDING_PHASE_10E";
    private static final int TERMS_HISTORY_LIMIT = 20;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final SubscriptionJdbcRepository subscriptionRepository;
    private final PlanCatalogService planCatalogService;
    private final Clock clock;

    public MerchantSubscriptionService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            SubscriptionJdbcRepository subscriptionRepository,
            PlanCatalogService planCatalogService,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.subscriptionRepository =
                Objects.requireNonNull(subscriptionRepository, "subscriptionRepository must not be null");
        this.planCatalogService = Objects.requireNonNull(planCatalogService, "planCatalogService must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public MerchantSubscriptionResponse getSubscription(AuthenticatedActor actor, UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        var caller = authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.BILLING_MANAGE);
        if (caller.systemRole() != SystemRole.OWNER) {
            throw com.commerceos.shared.error.CommerceOsException.forbidden(
                    "Only the workspace OWNER may access SaaS billing details.");
        }
        Instant now = clock.instant();
        List<PlanCatalogItemView> availablePlans = listSelectablePlanViews(now);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> buildResponse(tenantId, availablePlans));
    }

    public List<PlanCatalogItemView> listPlans(AuthenticatedActor actor, UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        var caller = authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.BILLING_MANAGE);
        if (caller.systemRole() != SystemRole.OWNER) {
            throw com.commerceos.shared.error.CommerceOsException.forbidden(
                    "Only the workspace OWNER may view SaaS plan pricing.");
        }
        return listSelectablePlanViews(clock.instant());
    }

    private MerchantSubscriptionResponse buildResponse(UUID tenantId, List<PlanCatalogItemView> availablePlans) {
        Optional<SubscriptionDetailRecord> optSub = subscriptionRepository.findEffectiveOrLatestDetail(tenantId);
        if (optSub.isEmpty()) {
            return new MerchantSubscriptionResponse(
                    tenantId,
                    null,
                    null,
                    null,
                    "INR",
                    null,
                    null,
                    null,
                    false,
                    null,
                    null,
                    false,
                    null,
                    0L,
                    true,
                    List.of("START_SUBSCRIPTION"),
                    availablePlans,
                    List.of(),
                    ENTITLEMENT_GATE_10E);
        }

        SubscriptionDetailRecord sub = optSub.get();
        Optional<PlanDefinition> planOpt = planCatalogService.findPlanById(sub.planId());
        String planCode = sub.planCodeSnapshot() != null
                ? sub.planCodeSnapshot()
                : planOpt.map(PlanDefinition::code).orElse("UNKNOWN");
        String planName = planOpt.map(PlanDefinition::name).orElse(planCode);
        Integer planVersion = sub.planVersionSnapshot() != null
                ? sub.planVersionSnapshot()
                : planOpt.map(PlanDefinition::version).orElse(null);

        TrialSubscriptionView summary = new TrialSubscriptionView(
                sub.id(),
                planCode,
                planName,
                sub.state().name(),
                sub.periodStart(),
                sub.periodEnd(),
                sub.trialEnd(),
                sub.graceEnd(),
                sub.pricingProvisional(),
                ENTITLEMENT_GATE_10E);

        List<SubscriptionTermsSnapshotView> history =
                subscriptionRepository.findTermsHistory(tenantId, sub.id(), TERMS_HISTORY_LIMIT).stream()
                        .map(MerchantSubscriptionService::toHistoryView)
                        .toList();

        List<String> nextActions = SubscriptionLifecyclePolicy.availableMerchantActions(
                sub.state(), sub.cancelAtPeriodEnd(), sub.pendingOperationId() != null);

        return new MerchantSubscriptionResponse(
                tenantId,
                summary,
                planVersion,
                sub.billingInterval().name(),
                sub.currency(),
                sub.unitPricePaise(),
                sub.lastPaidPeriodStart(),
                sub.lastPaidPeriodEnd(),
                sub.cancelAtPeriodEnd(),
                sub.cancelledAt(),
                sub.expiredAt(),
                sub.externalSubscriptionId() != null,
                sub.providerStatus(),
                sub.version(),
                sub.pricingProvisional(),
                nextActions,
                availablePlans,
                history,
                ENTITLEMENT_GATE_10E);
    }

    private List<PlanCatalogItemView> listSelectablePlanViews(Instant now) {
        return planCatalogService.listActivePlans().stream()
                .map(p -> new PlanCatalogItemView(
                        p.code(),
                        p.version(),
                        p.name(),
                        p.billingInterval().name(),
                        p.currency(),
                        p.monthlyPricePaise(),
                        p.trialEligible(),
                        p.pricingProvisional(),
                        p.isAvailableAt(now),
                        p.entitlements().stream()
                                .map(e -> new PlanEntitlementView(e.featureCode(), e.limitValue(), e.enabled()))
                                .toList()))
                .toList();
    }

    private static SubscriptionTermsSnapshotView toHistoryView(TermsHistoryRecord row) {
        return new SubscriptionTermsSnapshotView(
                row.id(),
                row.eventKind(),
                row.planCode(),
                row.planVersion(),
                row.billingInterval().name(),
                row.currency(),
                row.baseAmountPaise(),
                row.pricingProvisional(),
                row.periodStart(),
                row.periodEnd(),
                row.previousState(),
                row.newState(),
                row.reason(),
                row.createdAt());
    }
}
