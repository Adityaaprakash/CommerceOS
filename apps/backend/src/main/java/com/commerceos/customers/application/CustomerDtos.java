package com.commerceos.customers.application;

import com.commerceos.customers.domain.CustomerLifecycleStatus;
import com.commerceos.customers.domain.PrivacyDecision;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.customers.domain.PrivacyRequestStatus;
import com.commerceos.customers.domain.PrivacyRequestType;
import com.commerceos.customers.domain.PrivacyVerificationMethod;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * REST and OpenAPI contracts for shopper account profiles, addresses, merchant customer
 * directory, and DPDP privacy workflows.
 */
public final class CustomerDtos {

    private CustomerDtos() {}

    @Schema(description = "Authenticated shopper's tenant-scoped customer profile.")
    public record CustomerProfileResponse(
            UUID id,
            String normalizedEmail,
            String displayName,
            String phone,
            boolean marketingConsent,
            boolean emailVerified,
            CustomerLifecycleStatus status,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Request to update editable shopper profile attributes (requires If-Match).")
    public record UpdateCustomerProfileRequest(
            @Size(max = 120, message = "displayName must not exceed 120 characters.")
            String displayName,

            @Size(max = 24, message = "phone must not exceed 24 characters.")
            String phone,

            Boolean clearPhone,
            Boolean marketingConsent) {}

    @Schema(description = "Saved delivery address owned by the authenticated customer.")
    public record CustomerAddressResponse(
            UUID id,
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country,
            boolean defaultFlag,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "List of saved delivery addresses owned by the authenticated customer.")
    public record CustomerAddressListResponse(List<CustomerAddressResponse> items) {}

    @Schema(description = "Create a new customer delivery address.")
    public record CreateCustomerAddressRequest(
            @NotBlank(message = "recipientName is required.")
            @Size(max = 120, message = "recipientName must not exceed 120 characters.")
            String recipientName,

            @NotBlank(message = "phone is required.") @Size(max = 24, message = "phone must not exceed 24 characters.")
            String phone,

            @NotBlank(message = "line1 is required.")
            @Size(max = 200, message = "line1 must not exceed 200 characters.")
            String line1,

            @Size(max = 200, message = "line2 must not exceed 200 characters.")
            String line2,

            @NotBlank(message = "city is required.") @Size(max = 80, message = "city must not exceed 80 characters.")
            String city,

            @NotBlank(message = "stateCode is required.")
            @Size(max = 8, message = "stateCode must not exceed 8 characters.")
            String stateCode,

            @NotBlank(message = "postalCode is required.")
            @Size(min = 6, max = 6, message = "postalCode must be a 6-digit Indian PIN code.")
            String postalCode,

            @Size(max = 2, message = "country must be 'IN'.")
            String country,

            Boolean defaultFlag) {}

    @Schema(description = "Update an existing owned customer delivery address (requires If-Match).")
    public record UpdateCustomerAddressRequest(
            @Size(max = 120, message = "recipientName must not exceed 120 characters.")
            String recipientName,

            @Size(max = 24, message = "phone must not exceed 24 characters.")
            String phone,

            @Size(max = 200, message = "line1 must not exceed 200 characters.")
            String line1,

            @Size(max = 200, message = "line2 must not exceed 200 characters.")
            String line2,

            Boolean clearLine2,

            @Size(max = 80, message = "city must not exceed 80 characters.")
            String city,

            @Size(max = 8, message = "stateCode must not exceed 8 characters.")
            String stateCode,

            @Size(min = 6, max = 6, message = "postalCode must be a 6-digit Indian PIN code.")
            String postalCode,

            @Size(max = 2, message = "country must be 'IN'.")
            String country,

            Boolean defaultFlag) {}

    @Schema(description = "Operational merchant directory customer summary (masked contact fields).")
    public record MerchantCustomerSummaryResponse(
            UUID id,
            String displayName,
            String emailMasked,
            String phoneMasked,
            CustomerLifecycleStatus status,
            boolean emailVerified,
            boolean marketingConsent,
            int savedAddressCount,
            Instant anonymizedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Operational merchant customer detail without raw delivery address book dump.")
    public record MerchantCustomerDetailResponse(
            UUID id,
            String displayName,
            String normalizedEmail,
            String phone,
            CustomerLifecycleStatus status,
            boolean emailVerified,
            boolean marketingConsent,
            int savedAddressCount,
            Instant anonymizedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Cursor-paginated merchant customer directory response.")
    public record MerchantCustomerPageResponse(
            List<MerchantCustomerSummaryResponse> items, String nextCursor, boolean hasMore) {}

    @Schema(description = "Submit an idempotent DPDP privacy request from the authenticated shopper account.")
    public record SubmitPrivacyRequest(
            @NotNull(message = "type is required.") PrivacyRequestType type,

            @NotBlank(message = "operationKey is required.")
            @Size(max = 128, message = "operationKey must not exceed 128 characters.")
            String operationKey,

            @Size(max = 300, message = "correctionNote must not exceed 300 characters.")
            String correctionNote) {}

    @Schema(description = "Authorized merchant command to complete or reject a DPDP privacy request.")
    public record ProcessPrivacyRequest(
            @NotNull(message = "action is required.") PrivacyProcessingAction action,

            @Size(max = 300, message = "decisionReason must not exceed 300 characters.")
            String decisionReason) {}

    @Schema(description = "Sanitized DPDP privacy request representation without erased PII or raw exports.")
    public record PrivacyRequestResponse(
            UUID id,
            UUID customerId,
            PrivacyRequestType type,
            PrivacyRequestStatus status,
            PrivacyVerificationMethod verificationMethod,
            String operationKey,
            PrivacyDecision decision,
            String decisionReason,
            String processedBy,
            Map<String, Object> propagationSummary,
            Instant verifiedAt,
            Instant processingStartedAt,
            Instant completedAt,
            Instant rejectedAt,
            long version,
            Instant createdAt,
            Instant updatedAt,
            boolean idempotentReplay) {}

    @Schema(description = "Cursor-paginated list of DPDP privacy requests.")
    public record PrivacyRequestPageResponse(List<PrivacyRequestResponse> items, String nextCursor, boolean hasMore) {}

    @Schema(description = "Verified personal data export foundation excluding authentication secrets.")
    public record PersonalDataExportResponse(
            UUID requestId,
            UUID tenantId,
            Instant exportedAt,
            List<String> coveredModules,
            List<String> deferredFutureModules,
            CustomerProfileResponse profile,
            List<CustomerAddressResponse> addresses,
            ExportIdentitySummary identitySummary,
            List<PrivacyRequestResponse> privacyRequests,
            Map<String, List<Map<String, Object>>> additionalModuleData) {

        public PersonalDataExportResponse {
            additionalModuleData = additionalModuleData == null ? Map.of() : Map.copyOf(additionalModuleData);
        }

        public PersonalDataExportResponse(
                UUID requestId,
                UUID tenantId,
                Instant exportedAt,
                List<String> coveredModules,
                List<String> deferredFutureModules,
                CustomerProfileResponse profile,
                List<CustomerAddressResponse> addresses,
                ExportIdentitySummary identitySummary,
                List<PrivacyRequestResponse> privacyRequests) {
            this(
                    requestId,
                    tenantId,
                    exportedAt,
                    coveredModules,
                    deferredFutureModules,
                    profile,
                    addresses,
                    identitySummary,
                    privacyRequests,
                    Map.of());
        }
    }

    @Schema(description = "Permitted identity metadata included in DPDP exports without credentials/tokens.")
    public record ExportIdentitySummary(
            UUID shopperIdentityId, boolean emailVerified, Instant verifiedAt, Instant lastLoginAt) {}
}
