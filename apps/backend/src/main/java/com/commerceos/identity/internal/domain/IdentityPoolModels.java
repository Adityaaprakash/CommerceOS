package com.commerceos.identity.internal.domain;

import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Internal persistence and domain models for isolated identity pools.
 */
public final class IdentityPoolModels {

    private IdentityPoolModels() {}

    public enum IdentityStatus {
        ACTIVE,
        SUSPENDED,
        DISABLED
    }

    public enum TokenPurpose {
        VERIFY_EMAIL,
        RESET_PASSWORD
    }

    public enum MfaFactorStatus {
        PENDING,
        ACTIVE,
        REVOKED
    }

    public record IdentityAccount(
            UUID id,
            AuthAudience audience,
            UUID tenantId,
            String normalizedEmail,
            String passwordHash,
            String displayName,
            IdentityStatus status,
            Instant verifiedAt,
            Instant lastLoginAt,
            long credentialVersion,
            boolean mfaEnabled,
            boolean mfaMandatory) {

        public boolean requiresMfaEnrollment() {
            return audience == AuthAudience.PLATFORM || (audience == AuthAudience.MERCHANT && mfaMandatory);
        }

        @Override
        public String toString() {
            return "IdentityAccount[id=" + id + ", audience=" + audience + ", tenantId=" + tenantId + ", status="
                    + status + ", mfaEnabled=" + mfaEnabled + ", passwordHash=[REDACTED]]";
        }
    }

    public record SessionRecord(
            UUID id,
            AuthAudience audience,
            UUID userId,
            UUID tenantId,
            String tokenHash,
            String csrfTokenHash,
            AuthSessionState authState,
            Instant mfaVerifiedAt,
            Instant lastSeenAt,
            Instant expiresAt,
            Instant absoluteExpiresAt,
            Instant revokedAt,
            String revocationReason,
            UUID rotationFamily,
            Instant createdAt,
            IdentityStatus identityStatus,
            boolean mfaEnabled,
            boolean mfaMandatory,
            Instant verifiedAt,
            String normalizedEmail,
            String displayName) {
        @Override
        public String toString() {
            return "SessionRecord[id=" + id + ", audience=" + audience + ", userId=" + userId + ", authState="
                    + authState + ", tokenHash=[REDACTED], csrfTokenHash=[REDACTED]]";
        }
    }

    public record ConsumedVerificationToken(
            UUID id, AuthAudience audience, UUID userId, UUID tenantId, String normalizedEmail, TokenPurpose purpose) {}

    public record RecoveryCodeEntry(String hash, Instant usedAt) {
        @JsonIgnore
        public boolean isUnused() {
            return usedAt == null;
        }
    }

    public record MfaFactorRecord(
            UUID id,
            AuthAudience audience,
            UUID userId,
            String type,
            MfaFactorStatus status,
            String encryptedSecret,
            Long lastVerifiedStep,
            Instant verifiedAt,
            Instant expiresAt,
            List<RecoveryCodeEntry> recoveryCodes) {
        @Override
        public String toString() {
            return "MfaFactorRecord[id=" + id + ", audience=" + audience + ", userId=" + userId + ", status=" + status
                    + ", encryptedSecret=[REDACTED], recoveryCodes=[REDACTED]]";
        }
    }
}
