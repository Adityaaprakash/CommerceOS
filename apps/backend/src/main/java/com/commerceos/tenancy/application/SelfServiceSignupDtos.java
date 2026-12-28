package com.commerceos.tenancy.application;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * OpenAPI 3.1 contracts for self-service merchant signup ({@code POST /api/v1/platform/signup}).
 * Unknown/privileged fields (roles, permissions, tenantId, trialDays, entitlements, publication)
 * are strictly rejected by Jackson {@code FAIL_ON_UNKNOWN_PROPERTIES}.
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
}
