package com.commerceos.platformops.application;

import com.commerceos.platformops.application.MerchantOnboardingDtos.TrialSubscriptionView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.BillingInvoiceView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.MerchantSubscriptionResponse;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.PlanCatalogItemView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.PlanEntitlementView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.QuotaUsageMetricView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.SubscriptionOperationSummaryView;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.SubscriptionRecoveryResponse;
import com.commerceos.platformops.application.MerchantSubscriptionDtos.SubscriptionTermsSnapshotView;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.internal.billing.BillingInvoiceJdbcRepository;
import com.commerceos.platformops.internal.billing.PlatformBillingProperties;
import com.commerceos.platformops.internal.billing.SubscriptionBillingOperationJdbcRepository;
import com.commerceos.platformops.internal.billing.SubscriptionBillingOperationJdbcRepository.BillingOperationRecord;
import com.commerceos.platformops.internal.entitlement.MerchantQuotaTelemetryService;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.SubscriptionDetailRecord;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.TermsHistoryRecord;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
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
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Tenant-scoped merchant SaaS subscription read facade requiring {@code OWNER}
 * ({@link WorkspacePermission#BILLING_MANAGE}). Delegates runtime gate status to
 * {@link EntitlementChecker} and never exposes provider secrets or commerce records.
 */
@Service
public class MerchantSubscriptionService {

    private static final int TERMS_HISTORY_LIMIT = 20;

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final SubscriptionJdbcRepository subscriptionRepository;
    private final SubscriptionBillingOperationJdbcRepository operationRepository;
    private final BillingInvoiceJdbcRepository invoiceRepository;
    private final PlatformBillingReconciliationService reconciliationService;
    private final PlatformBillingProperties billingProperties;
    private final PlanCatalogService planCatalogService;
    private final EntitlementChecker entitlementChecker;
    private final MerchantQuotaTelemetryService quotaTelemetryService;
    private final Clock clock;

    public MerchantSubscriptionService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            SubscriptionJdbcRepository subscriptionRepository,
            SubscriptionBillingOperationJdbcRepository operationRepository,
            BillingInvoiceJdbcRepository invoiceRepository,
            PlatformBillingReconciliationService reconciliationService,
            PlatformBillingProperties billingProperties,
            PlanCatalogService planCatalogService,
            EntitlementChecker entitlementChecker,
            MerchantQuotaTelemetryService quotaTelemetryService,
            Clock clock) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.subscriptionRepository =
                Objects.requireNonNull(subscriptionRepository, "subscriptionRepository must not be null");
        this.operationRepository = Objects.requireNonNull(operationRepository, "operationRepository must not be null");
        this.invoiceRepository = Objects.requireNonNull(invoiceRepository, "invoiceRepository must not be null");
        this.reconciliationService =
                Objects.requireNonNull(reconciliationService, "reconciliationService must not be null");
        this.billingProperties = Objects.requireNonNull(billingProperties, "billingProperties must not be null");
        this.planCatalogService = Objects.requireNonNull(planCatalogService, "planCatalogService must not be null");
        this.entitlementChecker = Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null");
        this.quotaTelemetryService =
                Objects.requireNonNull(quotaTelemetryService, "quotaTelemetryService must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public SubscriptionRecoveryResponse recoverSubscription(AuthenticatedActor actor, UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Recovery must execute outside ambient DB transactions.");
        }
        var caller = authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.BILLING_MANAGE);
        if (caller.systemRole() != SystemRole.OWNER) {
            throw CommerceOsException.forbidden("Only the workspace OWNER may trigger subscription recovery.");
        }
        if (actor == null || !actor.mfaEnabled()) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED, "Authenticator MFA is required for billing recovery.");
        }
        var outcome = reconciliationService.reconcileTenantOperations(
                tenantId, "owner-" + caller.merchantUserId().toString().substring(0, 8), 10);
        String currentState = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> subscriptionRepository
                        .findEffectiveOrLatestDetail(tenantId)
                        .map(s -> s.state().name())
                        .orElse("NONE"));
        String gateStatus = entitlementChecker.resolveEnforcementGateStatus(tenantId);
        return new SubscriptionRecoveryResponse(
                outcome.scanned(),
                outcome.reconciled(),
                outcome.escalated(),
                outcome.unavailable(),
                currentState,
                gateStatus);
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
        String gateStatus = entitlementChecker.resolveEnforcementGateStatus(tenantId);
        String workspaceStatus = quotaTelemetryService.readWorkspaceStatus(tenantId);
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
                    "NOT_SETUP",
                    null,
                    null,
                    "NOT_SCHEDULED",
                    null,
                    false,
                    0,
                    null,
                    null,
                    null,
                    List.of(),
                    0L,
                    true,
                    List.of("START_SUBSCRIPTION"),
                    availablePlans,
                    List.of(),
                    gateStatus,
                    workspaceStatus,
                    List.of());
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
                gateStatus);

        List<SubscriptionTermsSnapshotView> history =
                subscriptionRepository.findTermsHistory(tenantId, sub.id(), TERMS_HISTORY_LIMIT).stream()
                        .map(MerchantSubscriptionService::toHistoryView)
                        .toList();
        SubscriptionOperationSummaryView pendingOp = operationRepository
                .findActiveOperation(tenantId)
                .map(MerchantSubscriptionService::toOpSummary)
                .orElse(null);
        List<BillingInvoiceView> invoices = invoiceRepository.listByTenant(tenantId, 20).stream()
                .map(SaasBillingInvoiceService::toView)
                .toList();
        boolean requiresAfa = sub.unitPricePaise() != null
                && sub.unitPricePaise() > billingProperties.recovery().afaThresholdPaise();

        List<String> nextActions = SubscriptionLifecyclePolicy.availableMerchantActions(
                sub.state(), sub.cancelAtPeriodEnd(), pendingOp != null);

        List<QuotaUsageMetricView> usageQuotas = quotaTelemetryService.readQuotaMetrics(tenantId, sub.planId());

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
                sub.mandateStatus(),
                sub.mandateAuthorizedAt(),
                sub.nextChargeAt(),
                sub.preDebitStatus(),
                sub.preDebitScheduledFor(),
                requiresAfa,
                sub.renewalFailureCount(),
                sub.nextRetryAt(),
                sub.graceStartedAt(),
                pendingOp,
                invoices,
                sub.version(),
                sub.pricingProvisional(),
                nextActions,
                availablePlans,
                history,
                gateStatus,
                workspaceStatus,
                usageQuotas);
    }

    private static SubscriptionOperationSummaryView toOpSummary(BillingOperationRecord op) {
        return new SubscriptionOperationSummaryView(
                op.id(),
                op.status(),
                op.targetPlanCode(),
                op.targetPlanVersion(),
                op.externalSubscriptionId(),
                op.providerStatus(),
                op.authorizationUrl(),
                op.uncertaintyReason(),
                op.expiresAt());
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
