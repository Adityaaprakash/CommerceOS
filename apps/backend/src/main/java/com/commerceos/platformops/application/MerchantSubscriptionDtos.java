package com.commerceos.platformops.application;

import com.commerceos.platformops.application.MerchantOnboardingDtos.TrialSubscriptionView;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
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

    @Schema(
            description =
                    "Request to initiate a SaaS subscription or plan change. Commercial terms (price, currency, tax, providerPlanId) are resolved strictly server-side; unknown fields are rejected.")
    public record InitiateSubscriptionChangeRequest(
            @NotBlank(message = "planCode is required.")
            @Size(max = 32, message = "planCode must not exceed 32 characters.")
            String planCode,

            @Min(value = 1, message = "planVersion must be >= 1.")
            Integer planVersion) {}

    @Schema(
            description =
                    "Outcome of an isolated platform SaaS subscription initiation (remains pending until verified webhook/reconciliation)")
    public record SubscriptionOperationResponse(
            UUID operationId,
            UUID subscriptionId,
            String operationKind,
            String status,
            String targetPlanCode,
            int targetPlanVersion,
            String billingInterval,
            String currency,
            long unitPricePaise,
            boolean pricingProvisional,
            String provider,
            String providerEnvironment,
            String externalSubscriptionId,
            String providerStatus,
            String authorizationUrl,
            String failureCode,
            String failureDetail,
            Instant expiresAt,
            boolean idempotentReplay,
            String entitlementEnforcementGate) {}
}
