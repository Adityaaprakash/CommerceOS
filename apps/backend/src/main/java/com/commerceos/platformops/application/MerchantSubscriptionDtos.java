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

    @Schema(description = "Read-only summary of the latest active or ambiguous subscription billing operation")
    public record SubscriptionOperationSummaryView(
            UUID operationId,
            String status,
            String targetPlanCode,
            int targetPlanVersion,
            String externalSubscriptionId,
            String providerStatus,
            String authorizationUrl,
            String uncertaintyReason,
            Instant expiresAt) {}

    @Schema(description = "Immutable B2B SaaS subscription invoice summary (GST provisional until CA review R-05)")
    public record BillingInvoiceView(
            UUID id,
            String invoiceNumber,
            String fiscalSeries,
            String planCode,
            int planVersion,
            String billingInterval,
            Instant periodStart,
            Instant periodEnd,
            String currency,
            long baseAmountPaise,
            int taxRateBps,
            long cgstPaise,
            long sgstPaise,
            long igstPaise,
            long taxPaise,
            long totalAmountPaise,
            String supplyType,
            String merchantGstin,
            String placeOfSupply,
            String sacCode,
            boolean gstProvisional,
            String state,
            Instant issuedAt,
            Instant paidAt,
            boolean pdfAvailable) {}

    @Schema(description = "Short-lived private presigned download URL for a B2B SaaS billing invoice PDF")
    public record BillingInvoiceDownloadResponse(
            UUID invoiceId,
            String invoiceNumber,
            String contentType,
            String downloadUrl,
            Instant expiresAt,
            boolean gstProvisional) {}

    @Schema(description = "Result of an owner-triggered authoritative provider subscription recovery check")
    public record SubscriptionRecoveryResponse(
            int operationsScanned,
            int operationsReconciled,
            int operationsEscalated,
            int operationsUnavailable,
            String currentSubscriptionState,
            String entitlementEnforcementGate) {}

    @Schema(description = "Authoritative plan quota usage metric and threshold state for a workspace resource")
    public record QuotaUsageMetricView(
            String resourceKey,
            String label,
            String period,
            long usedValue,
            Long limitValue,
            String unit,
            Integer percentUsed,
            boolean featureEnabled,
            boolean warningThresholdReached,
            boolean limitReached,
            boolean exceededAfterDowngrade) {}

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
            String mandateStatus,
            Instant mandateAuthorizedAt,
            Instant nextChargeAt,
            String preDebitStatus,
            Instant preDebitScheduledFor,
            boolean preDebitRequiresAfa,
            int renewalFailureCount,
            Instant nextRetryAt,
            Instant graceStartedAt,
            SubscriptionOperationSummaryView pendingOperation,
            List<BillingInvoiceView> invoices,
            long version,
            boolean pricingProvisional,
            List<String> availableNextActions,
            List<PlanCatalogItemView> availablePlans,
            List<SubscriptionTermsSnapshotView> termsHistory,
            String entitlementEnforcementGate,

            @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED)
            String workspaceStatus,

            @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED)
            List<QuotaUsageMetricView> usageQuotas) {}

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
