package com.commerceos.platformops.application;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 DTOs for merchant operational onboarding readiness and isolated TEST checkout
 * ({@code /api/v1/merchant/onboarding/**}).
 */
public final class MerchantOnboardingDtos {

    private MerchantOnboardingDtos() {}

    @Schema(description = "Authoritative readiness item derived live from tenant PostgreSQL state")
    public record OnboardingChecklistItem(
            String id,
            String title,
            String status,
            boolean requiredForPublish,
            String detail,
            String actionPath,
            String externalGate) {}

    @Schema(description = "Eligible published product variant available for isolated TEST checkout")
    public record EligibleTestVariantView(
            UUID productId,
            UUID variantId,
            String productTitle,
            String sku,
            String optionSignature,
            long unitPricePaise,
            long availableQty) {}

    @Schema(description = "Safe summary of the latest isolated TEST order (never affects commercial metrics)")
    public record LastTestOrderView(
            UUID orderId,
            String orderNumber,
            String status,
            long grandTotalPaise,
            String currency,
            String providerOrderId,
            Instant createdAt) {}

    @Schema(description = "Authoritative read-only summary of the tenant's active or trialing subscription")
    public record TrialSubscriptionView(
            UUID subscriptionId,
            String planCode,
            String planName,
            String state,
            Instant periodStart,
            Instant periodEnd,
            Instant trialEnd,
            Instant graceEnd,
            boolean provisionalCommercialPolicy,
            String entitlementEnforcementGate) {}

    @Schema(description = "Tenant-scoped onboarding checklist and TEST checkout readiness snapshot")
    public record MerchantOnboardingReadinessResponse(
            UUID tenantId,
            List<OnboardingChecklistItem> items,
            boolean canRunTestCheckout,
            boolean allEngineeringChecksReady,
            Instant testCheckoutVerifiedAt,
            boolean storefrontPublished,
            String publicationGateStatus,
            String sampleServiceablePin,
            List<EligibleTestVariantView> eligibleTestVariants,
            LastTestOrderView lastTestOrder,
            TrialSubscriptionView trialSubscription,
            boolean canPublishStorefront,
            List<String> publishBlockers,
            String primaryHost,
            Instant publishedAt) {}

    @Schema(
            description =
                    "Empty confirmation payload for storefront publication. Client readiness or entitlement flags are strictly rejected.")
    public record PublishStorefrontRequest() {}

    @Schema(description = "Authoritative result of storefront publication evaluation and mutation")
    public record StorefrontPublicationResponse(
            UUID tenantId,
            boolean storefrontPublished,
            boolean idempotentReplay,
            String primaryHost,
            String publicationGateStatus,
            Instant publishedAt,
            String message) {}

    @Schema(description = "Request to run an isolated TEST-mode checkout using verified TEST Razorpay credentials")
    public record RunTestCheckoutRequest(
            @NotNull(message = "variantId is required.") UUID variantId,

            @Min(value = 1, message = "Quantity must be at least 1.")
            @Max(value = 5, message = "Quantity must not exceed 5.")
            int quantity,

            @NotBlank(message = "postalCode is required.")
            @Pattern(regexp = "^[1-9][0-9]{5}$", message = "Use a valid 6-digit Indian PIN code.")
            String postalCode,

            @Size(max = 8, message = "stateCode must not exceed 8 characters.")
            String stateCode) {}

    @Schema(description = "Result of an isolated TEST checkout run with automatic inventory hold release")
    public record TestCheckoutResultResponse(
            String status,
            UUID orderId,
            String orderNumber,
            UUID paymentAttemptId,
            String providerOrderId,
            long subtotalPaise,
            long shippingPaise,
            long grandTotalPaise,
            String currency,
            String paymentMode,
            boolean reservationReleased,
            boolean idempotentReplay,
            Instant testCheckoutVerifiedAt) {}
}
