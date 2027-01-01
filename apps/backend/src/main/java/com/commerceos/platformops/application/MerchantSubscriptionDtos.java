package com.commerceos.platformops.application;

import com.commerceos.platformops.application.MerchantOnboardingDtos.TrialSubscriptionView;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 DTOs for merchant SaaS subscription read contracts
 * ({@code /api/v1/merchant/subscription/**}). Exposes zero provider secrets, credentials, or
 * internal reconciliation tokens.
 */
public final class MerchantSubscriptionDtos {

    private MerchantSubscriptionDtos() {}

    @Schema(description = "Server-controlled feature entitlement entry for a SaaS plan")
    public record PlanEntitlementView(String featureCode, Long limitValue, boolean enabled) {}

    @Schema(description = "Authoritative versioned SaaS plan definition (provisional until commercial R-02 approval)")
    public record PlanCatalogItemView(
            String code,
            int version,
            String name,
            String billingInterval,
            String currency,
            long unitPricePaise,
            boolean trialEligible,
            boolean pricingProvisional,
            boolean availableForNewSubscriptions,
            List<PlanEntitlementView> entitlements) {}

    @Schema(description = "Immutable historical snapshot of subscription pricing and lifecycle transitions")
    public record SubscriptionTermsSnapshotView(
            UUID id,
            String eventKind,
            String planCode,
            int planVersion,
            String billingInterval,
            String currency,
            long baseAmountPaise,
            boolean pricingProvisional,
            Instant periodStart,
            Instant periodEnd,
            String previousState,
            String newState,
            String reason,
            Instant createdAt) {}

    @Schema(description = "Authorized read-only snapshot of a tenant's SaaS subscription and available plans")
    public record MerchantSubscriptionResponse(
            UUID tenantId,
            TrialSubscriptionView summary,
            Integer planVersion,
            String billingInterval,
            String currency,
            Long unitPricePaise,
            Instant lastPaidPeriodStart,
            Instant lastPaidPeriodEnd,
            boolean cancelAtPeriodEnd,
            Instant cancelledAt,
            Instant expiredAt,
            boolean providerLinked,
            String providerStatus,
            long version,
            boolean pricingProvisional,
            List<String> availableNextActions,
            List<PlanCatalogItemView> availablePlans,
            List<SubscriptionTermsSnapshotView> termsHistory,
            String entitlementEnforcementGate) {}
}
