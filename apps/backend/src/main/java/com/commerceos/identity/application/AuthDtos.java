package com.commerceos.identity.application;

import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.ShopperCartLoginMergePort.CartMergeSummary;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Immutable Phase 2A OpenAPI request and response contracts under {@code /api/v1/auth}.
 * Never includes credentials, password hashes, MFA secrets, or raw persistence tokens.
 */
public final class AuthDtos {

    private AuthDtos() {}

    @Schema(description = "CSRF synchronizer token bound to the current browser/session context.")
    public record CsrfTokenResponse(
            @Schema(description = "Submit in X-CSRF-Token request header for cookie-authenticated mutations.")
            String csrfToken,

            String headerName,
            AuthAudience audience) {}

    @Schema(description = "Self-service registration payload for shopper or merchant pools.")
    public record RegisterRequest(
            @NotBlank(message = "Email is required.")
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email,

            @NotBlank(message = "Password is required.")
            @Size(max = 128, message = "Password must not exceed 128 characters.")
            String password,

            @NotBlank(message = "Display name is required.")
            @Size(min = 2, max = 120, message = "Display name must be 2 to 120 characters.")
            String displayName) {
        @Override
        public String toString() {
            return "RegisterRequest[displayName=" + displayName + ", password=[REDACTED]]";
        }
    }

    @Schema(description = "Email + password login payload for the resolved audience origin.")
    public record LoginRequest(
            @NotBlank(message = "Email is required.")
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email,

            @NotBlank(message = "Password is required.")
            @Size(max = 128, message = "Password must not exceed 128 characters.")
            String password) {
        @Override
        public String toString() {
            return "LoginRequest[password=[REDACTED]]";
        }
    }

    @Schema(description = "Non-enumerating acknowledgment returned for registration, resend, and reset requests.")
    public record GenericAcceptedResponse(boolean accepted, String message) {}

    @Schema(description = "Audience-scoped current session inspection summary.")
    public record SessionResponse(
            boolean authenticated,
            AuthAudience audience,
            UUID userId,
            String displayName,
            String emailMasked,
            boolean emailVerified,
            AuthSessionState authState,
            boolean mfaEnabled,
            Instant mfaVerifiedAt,
            Instant stepUpExpiresAt,
            Instant idleExpiresAt,
            Instant absoluteExpiresAt,
            String csrfToken,
            CartMergeSummary cartMerge) {

        public SessionResponse(
                boolean authenticated,
                AuthAudience audience,
                UUID userId,
                String displayName,
                String emailMasked,
                boolean emailVerified,
                AuthSessionState authState,
                boolean mfaEnabled,
                Instant mfaVerifiedAt,
                Instant stepUpExpiresAt,
                Instant idleExpiresAt,
                Instant absoluteExpiresAt,
                String csrfToken) {
            this(
                    authenticated,
                    audience,
                    userId,
                    displayName,
                    emailMasked,
                    emailVerified,
                    authState,
                    mfaEnabled,
                    mfaVerifiedAt,
                    stepUpExpiresAt,
                    idleExpiresAt,
                    absoluteExpiresAt,
                    csrfToken,
                    null);
        }

        public SessionResponse withCartMerge(CartMergeSummary summary) {
            return new SessionResponse(
                    authenticated,
                    audience,
                    userId,
                    displayName,
                    emailMasked,
                    emailVerified,
                    authState,
                    mfaEnabled,
                    mfaVerifiedAt,
                    stepUpExpiresAt,
                    idleExpiresAt,
                    absoluteExpiresAt,
                    csrfToken,
                    summary);
        }
    }

    @Schema(description = "Single-use email verification payload.")
    public record VerifyEmailRequest(
            @NotBlank(message = "Verification token is required.")
            @Size(min = 16, max = 256, message = "Token format is invalid.")
            String token) {
        @Override
        public String toString() {
            return "VerifyEmailRequest[token=[REDACTED]]";
        }
    }

    @Schema(description = "Password recovery initiation / verification resend email payload.")
    public record EmailActionRequest(
            @NotBlank(message = "Email is required.")
            @Size(max = 320, message = "Email must not exceed 320 characters.")
            String email) {}

    @Schema(description = "Single-use password reset completion payload.")
    public record PasswordResetRequest(
            @NotBlank(message = "Reset token is required.")
            @Size(min = 16, max = 256, message = "Token format is invalid.")
            String token,

            @NotBlank(message = "New password is required.")
            @Size(max = 128, message = "Password must not exceed 128 characters.")
            String newPassword) {
        @Override
        public String toString() {
            return "PasswordResetRequest[token=[REDACTED], newPassword=[REDACTED]]";
        }
    }

    @Schema(description = "TOTP MFA enrollment initiation secret and authenticator provisioning URI (never cached).")
    public record MfaEnrollResponse(
            String manualEntrySecret, String provisioningUri, String issuer, Instant expiresAt) {
        @Override
        public String toString() {
            return "MfaEnrollResponse[issuer=" + issuer + ", expiresAt=" + expiresAt + ", secret=[REDACTED]]";
        }
    }

    @Schema(description = "6-digit TOTP authenticator code submission.")
    public record TotpCodeRequest(
            @NotBlank(message = "TOTP code is required.")
            @Pattern(regexp = "^[0-9]{6}$", message = "TOTP code must be exactly 6 digits.")
            String code) {
        @Override
        public String toString() {
            return "TotpCodeRequest[code=[REDACTED]]";
        }
    }

    @Schema(description = "MFA enrollment confirmation response returning single-display recovery codes.")
    public record MfaEnrollConfirmResponse(
            AuthSessionState authState, Instant mfaVerifiedAt, List<String> recoveryCodes, String csrfToken) {
        @Override
        public String toString() {
            return "MfaEnrollConfirmResponse[authState=" + authState + ", recoveryCodes=[REDACTED], csrf=[REDACTED]]";
        }
    }

    @Schema(description = "MFA recovery code login challenge submission.")
    public record MfaRecoveryRequest(
            @NotBlank(message = "Recovery code is required.")
            @Size(min = 8, max = 32, message = "Recovery code length is invalid.")
            String recoveryCode) {
        @Override
        public String toString() {
            return "MfaRecoveryRequest[recoveryCode=[REDACTED]]";
        }
    }

    @Schema(description = "Fresh MFA step-up elevation status.")
    public record MfaStepUpResponse(Instant mfaVerifiedAt, Instant stepUpExpiresAt, String csrfToken) {
        @Override
        public String toString() {
            return "MfaStepUpResponse[mfaVerifiedAt=" + mfaVerifiedAt + ", stepUpExpiresAt=" + stepUpExpiresAt
                    + ", csrf=[REDACTED]]";
        }
    }

    @Schema(description = "Regenerated single-use MFA recovery codes (prior codes invalidated).")
    public record RecoveryCodesResponse(List<String> recoveryCodes, String csrfToken) {
        @Override
        public String toString() {
            return "RecoveryCodesResponse[recoveryCodes=[REDACTED], csrf=[REDACTED]]";
        }
    }
}
