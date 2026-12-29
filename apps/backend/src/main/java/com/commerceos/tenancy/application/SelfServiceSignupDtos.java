package com.commerceos.tenancy.application;

import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * OpenAPI 3.1 contracts for self-service merchant signup and atomic provisioning under
 * {@code /api/v1/platform/signup}. Unknown/privileged fields (roles, permissions, tenantId,
 * trialDays, entitlements, publication) are strictly rejected by Jackson
 * {@code FAIL_ON_UNKNOWN_PROPERTIES}.
 */
public final class SelfServiceSignupDtos {

    private SelfServiceSignupDtos() {}

    @Schema(description = "Self-service merchant signup payload creating an unverified merchant identity and intent.")
    public record SelfServiceSignupRequest(
            @NotBlank(message = "Owner display name is required.")
            @Size(min = 2, max = 120, message = "Owner display name must be 2 to 120 characters.")
            String ownerDisplayName,

            @NotBlank(message = "Email is required.")
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email,

            @NotBlank(message = "Password is required.")
            @Size(max = 128, message = "Password must not exceed 128 characters.")
            String password,

            @NotBlank(message = "Store display name is required.")
            @Size(min = 2, max = 120, message = "Store display name must be 2 to 120 characters.")
            String storeDisplayName,

            @NotBlank(message = "Subdomain is required.")
            @Size(min = 3, max = 63, message = "Subdomain must be 3 to 63 characters.")
            String subdomain,

            @NotNull(message = "Terms acceptance is required.")
            Boolean termsAccepted) {

        @Override
        public String toString() {
            return "SelfServiceSignupRequest[subdomain=" + subdomain + ", termsAccepted=" + termsAccepted
                    + ", email=[REDACTED], password=[REDACTED]]";
        }
    }

    @Schema(description = "Non-enumerating acceptance response for self-service merchant signup.")
    public record SelfServiceSignupAcceptedResponse(boolean accepted, String status, String message) {}

    @Schema(
            description =
                    "Ownership-verified atomic tenant provisioning payload. Authenticate via active verified MERCHANT session or verified email + password when MFA is not yet enrolled.")
    public record SelfServiceProvisionRequest(
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email,

            @Size(max = 128, message = "Password must not exceed 128 characters.")
            String password,

            @Size(min = 3, max = 63, message = "Subdomain must be 3 to 63 characters.")
            String subdomain,

            @Size(min = 2, max = 120, message = "Store display name must be 2 to 120 characters.")
            String storeDisplayName,

            @Size(max = 64, message = "Timezone must not exceed 64 characters.")
            String timezone,

            Boolean termsAccepted) {

        @Override
        public String toString() {
            return "SelfServiceProvisionRequest[subdomain=" + subdomain + ", timezone=" + timezone + ", termsAccepted="
                    + termsAccepted + ", email=[REDACTED], password=[REDACTED]]";
        }
    }

    @Schema(description = "Result of atomic self-service workspace provisioning (storefront remains unpublished).")
    public record SelfServiceProvisionResponse(
            UUID tenantId,
            String slug,
            String primaryHost,
            TenantStatus status,
            boolean storefrontPublished,
            String ownerRole,
            boolean mfaEnrollmentRequired,
            boolean idempotentReplay) {}
}
