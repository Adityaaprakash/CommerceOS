package com.commerceos.identity.internal.persistence;

import com.commerceos.identity.internal.domain.IdentityPoolModels.ConsumedVerificationToken;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityAccount;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityStatus;
import com.commerceos.identity.internal.domain.IdentityPoolModels.MfaFactorRecord;
import com.commerceos.identity.internal.domain.IdentityPoolModels.MfaFactorStatus;
import com.commerceos.identity.internal.domain.IdentityPoolModels.RecoveryCodeEntry;
import com.commerceos.identity.internal.domain.IdentityPoolModels.SessionRecord;
import com.commerceos.identity.internal.domain.IdentityPoolModels.TokenPurpose;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * JDBC repository isolating shopper, merchant, and platform identity persistence.
 * Enforces non-null {@code tenantId} on all {@link AuthAudience#SHOPPER} operations.
 */
@Repository
public class IdentityJdbcRepository {

    private static final TypeReference<List<RecoveryCodeEntry>> RECOVERY_LIST_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final JsonMapper jsonMapper;

    public IdentityJdbcRepository(JdbcClient jdbcClient, JsonMapper jsonMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public Optional<IdentityAccount> findByEmail(AuthAudience audience, UUID tenantId, String normalizedEmail) {
        requireTenantIfShopper(audience, tenantId);
        return jdbcClient
                .sql(PoolSqlRegistry.selectIdentityByEmail(audience))
                .param("email", normalizedEmail)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapAccount(audience, rs))
                .optional();
    }

    public Optional<IdentityAccount> findById(AuthAudience audience, UUID tenantId, UUID userId) {
        requireTenantIfShopper(audience, tenantId);
        return jdbcClient
                .sql(PoolSqlRegistry.selectIdentityById(audience))
                .param("userId", userId)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapAccount(audience, rs))
                .optional();
    }

    public List<IdentityAccount> findShoppersByIds(UUID tenantId, List<UUID> shopperIdentityIds) {
        requireTenantIfShopper(AuthAudience.SHOPPER, tenantId);
        if (shopperIdentityIds == null || shopperIdentityIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, normalized_email, password_hash, display_name,
                               status, verified_at, last_login_at, credential_version,
                               false AS mfa_enabled, false AS mfa_mandatory
                        FROM public.shopper_identities
                        WHERE tenant_id = :tenantId AND id = ANY(:userIds)
                        """)
                .param("tenantId", tenantId)
                .param("userIds", shopperIdentityIds.toArray(UUID[]::new))
                .query((rs, rowNum) -> mapAccount(AuthAudience.SHOPPER, rs))
                .list();
    }

    public Optional<IdentityAccount> lockById(AuthAudience audience, UUID tenantId, UUID userId) {
        requireTenantIfShopper(audience, tenantId);
        return jdbcClient
                .sql(PoolSqlRegistry.lockIdentityById(audience))
                .param("userId", userId)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> mapAccount(audience, rs))
                .optional();
    }

    public boolean insertIdentity(
            AuthAudience audience,
            UUID id,
            UUID tenantId,
            String normalizedEmail,
            String passwordHash,
            String displayName,
            Instant verifiedAt,
            boolean mfaMandatory,
            Instant now) {
        requireTenantIfShopper(audience, tenantId);
        int rows = jdbcClient
                .sql(PoolSqlRegistry.insertIdentity(audience))
                .param("id", id)
                .param("tenantId", tenantId)
                .param("email", normalizedEmail)
                .param("passwordHash", passwordHash)
                .param("displayName", displayName)
                .param("status", IdentityStatus.ACTIVE.name())
                .param("verifiedAt", toUtcOffset(verifiedAt))
                .param("mfaMandatory", mfaMandatory)
                .param("now", toUtcOffset(now))
                .update();
        return rows == 1;
    }

    public void updateLoginMetadata(
            AuthAudience audience, UUID tenantId, UUID userId, String upgradedPasswordHash, Instant now) {
        requireTenantIfShopper(audience, tenantId);
        jdbcClient
                .sql(PoolSqlRegistry.updateLoginMetadata(audience))
                .param("userId", userId)
                .param("tenantId", tenantId)
                .param("upgradedHash", upgradedPasswordHash)
                .param("now", toUtcOffset(now))
                .update();
    }

    public void updatePasswordAndRevokeSessions(
            AuthAudience audience, UUID tenantId, UUID userId, String newPasswordHash, Instant now) {
        requireTenantIfShopper(audience, tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql(PoolSqlRegistry.updatePasswordAndBumpCredentialVersion(audience))
                .param("userId", userId)
                .param("tenantId", tenantId)
                .param("passwordHash", newPasswordHash)
                .param("now", utcNow)
                .update();

        jdbcClient
                .sql(PoolSqlRegistry.revokeAllUserSessions(audience))
                .param("userId", userId)
                .param("tenantId", tenantId)
                .param("now", utcNow)
                .param("reason", "PASSWORD_RESET")
                .update();

        jdbcClient
                .sql(PoolSqlRegistry.revokeOpenTokens(audience))
                .param("userId", userId)
                .param("tenantId", tenantId)
                .param("purpose", TokenPurpose.RESET_PASSWORD.name())
                .param("now", utcNow)
                .update();
    }

    public void markVerified(AuthAudience audience, UUID tenantId, UUID userId, Instant now) {
        requireTenantIfShopper(audience, tenantId);
        jdbcClient
                .sql(PoolSqlRegistry.markIdentityVerified(audience))
                .param("userId", userId)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .update();
    }

    public void updateStatus(AuthAudience audience, UUID tenantId, UUID userId, IdentityStatus status, Instant now) {
        requireTenantIfShopper(audience, tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql(PoolSqlRegistry.updateIdentityStatus(audience))
                .param("userId", userId)
                .param("tenantId", tenantId)
                .param("status", status.name())
                .param("now", utcNow)
                .update();
        if (status != IdentityStatus.ACTIVE) {
            jdbcClient
                    .sql(PoolSqlRegistry.revokeAllUserSessions(audience))
                    .param("userId", userId)
                    .param("tenantId", tenantId)
                    .param("now", utcNow)
                    .param("reason", "IDENTITY_" + status.name())
                    .update();
        }
    }

    public void updateShopperDisplayNameIfActive(
            UUID tenantId, UUID shopperIdentityId, String displayName, Instant now) {
        requireTenantIfShopper(AuthAudience.SHOPPER, tenantId);
        jdbcClient
                .sql("""
                        UPDATE public.shopper_identities
                        SET display_name = :displayName, updated_at = :now
                        WHERE tenant_id = :tenantId AND id = :userId AND status = 'ACTIVE'
                        """)
                .param("tenantId", tenantId)
                .param("userId", shopperIdentityId)
                .param("displayName", displayName)
                .param("now", toUtcOffset(now))
                .update();
    }

    public boolean anonymizeShopperIdentity(
            UUID tenantId, UUID shopperIdentityId, String anonymizedDisplayName, Instant now) {
        requireTenantIfShopper(AuthAudience.SHOPPER, tenantId);
        Optional<IdentityAccount> lockedOpt = lockById(AuthAudience.SHOPPER, tenantId, shopperIdentityId);
        if (lockedOpt.isEmpty()) {
            return false;
        }
        IdentityAccount locked = lockedOpt.get();
        OffsetDateTime utcNow = toUtcOffset(now);
        String anonymizedEmail = "anonymized-" + shopperIdentityId + "@anonymized.invalid";
        String erasedPasswordHash = "!erased!" + shopperIdentityId;

        if (locked.status() != IdentityStatus.DISABLED
                || !anonymizedEmail.equals(locked.normalizedEmail())
                || locked.verifiedAt() != null) {
            jdbcClient
                    .sql("""
                            UPDATE public.shopper_identities
                            SET normalized_email = :anonymizedEmail,
                                display_name = :displayName,
                                password_hash = :passwordHash,
                                status = 'DISABLED',
                                verified_at = NULL,
                                last_login_at = NULL,
                                credential_version = credential_version + 1,
                                updated_at = :now
                            WHERE tenant_id = :tenantId AND id = :userId
                            """)
                    .param("tenantId", tenantId)
                    .param("userId", shopperIdentityId)
                    .param("anonymizedEmail", anonymizedEmail)
                    .param("displayName", anonymizedDisplayName)
                    .param("passwordHash", erasedPasswordHash)
                    .param("now", utcNow)
                    .update();
        }

        jdbcClient
                .sql(PoolSqlRegistry.revokeAllUserSessions(AuthAudience.SHOPPER))
                .param("userId", shopperIdentityId)
                .param("tenantId", tenantId)
                .param("now", utcNow)
                .param("reason", "DPDP_ANONYMIZED")
                .update();

        jdbcClient
                .sql("""
                        UPDATE public.shopper_verification_tokens
                        SET revoked_at = COALESCE(revoked_at, :now),
                            normalized_email = :anonymizedEmail
                        WHERE tenant_id = :tenantId AND shopper_identity_id = :userId
                        """)
                .param("tenantId", tenantId)
                .param("userId", shopperIdentityId)
                .param("anonymizedEmail", anonymizedEmail)
                .param("now", utcNow)
                .update();
        return true;
    }

    public void insertSession(
            AuthAudience audience,
            UUID sessionId,
            UUID tenantId,
            UUID userId,
            String tokenHash,
            String csrfTokenHash,
            AuthSessionState authState,
            Instant mfaVerifiedAt,
            Instant expiresAt,
            Instant absoluteExpiresAt,
            UUID rotationFamily,
            Instant now) {
        requireTenantIfShopper(audience, tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql(PoolSqlRegistry.insertSession(audience))
                .param("id", sessionId)
                .param("tenantId", tenantId)
                .param("userId", userId)
                .param("tokenHash", tokenHash)
                .param("csrfTokenHash", csrfTokenHash)
                .param("authState", authState.name())
                .param("mfaVerifiedAt", toUtcOffset(mfaVerifiedAt))
                .param("lastSeenAt", utcNow)
                .param("expiresAt", toUtcOffset(expiresAt))
                .param("absoluteExpiresAt", toUtcOffset(absoluteExpiresAt))
                .param("rotationFamily", rotationFamily)
                .param("now", utcNow)
                .update();
    }

    public Optional<SessionRecord> findSessionByTokenHash(AuthAudience audience, UUID tenantId, String tokenHash) {
        requireTenantIfShopper(audience, tenantId);
        return jdbcClient
                .sql(PoolSqlRegistry.selectSessionByTokenHash(audience))
                .param("tenantId", tenantId)
                .param("tokenHash", tokenHash)
                .query((rs, rowNum) -> mapSession(audience, rs))
                .optional();
    }

    public void touchLastSeen(
            AuthAudience audience, UUID tenantId, UUID sessionId, Instant lastSeenAt, Instant newExpiresAt) {
        requireTenantIfShopper(audience, tenantId);
        jdbcClient
                .sql(PoolSqlRegistry.touchSessionLastSeen(audience))
                .param("tenantId", tenantId)
                .param("sessionId", sessionId)
                .param("lastSeenAt", toUtcOffset(lastSeenAt))
                .param("expiresAt", toUtcOffset(newExpiresAt))
                .update();
    }

    public void updateMerchantSessionAuthState(UUID sessionId, AuthSessionState authState, Instant now) {
        jdbcClient
                .sql(PoolSqlRegistry.updateMerchantSessionAuthState())
                .param("sessionId", sessionId)
                .param("authState", authState.name())
                .param("now", toUtcOffset(now))
                .update();
    }

    public boolean revokeSession(AuthAudience audience, UUID tenantId, UUID sessionId, Instant now, String reason) {
        requireTenantIfShopper(audience, tenantId);
        int updated = jdbcClient
                .sql(PoolSqlRegistry.revokeSingleSession(audience))
                .param("tenantId", tenantId)
                .param("sessionId", sessionId)
                .param("now", toUtcOffset(now))
                .param("reason", reason)
                .update();
        return updated == 1;
    }

    public void rotateSessionOrFail(
            AuthAudience audience,
            UUID tenantId,
            UUID oldSessionId,
            String revocationReason,
            UUID newSessionId,
            UUID userId,
            String newTokenHash,
            String newCsrfHash,
            AuthSessionState newAuthState,
            Instant mfaVerifiedAt,
            Instant newExpiresAt,
            Instant absoluteExpiresAt,
            UUID rotationFamily,
            Instant now) {
        boolean revoked = revokeSession(audience, tenantId, oldSessionId, now, revocationReason);
        if (!revoked) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Session is no longer active for rotation.");
        }
        insertSession(
                audience,
                newSessionId,
                tenantId,
                userId,
                newTokenHash,
                newCsrfHash,
                newAuthState,
                mfaVerifiedAt,
                newExpiresAt,
                absoluteExpiresAt,
                rotationFamily,
                now);
    }

    public void replaceVerificationToken(
            AuthAudience audience,
            UUID tenantId,
            UUID userId,
            String normalizedEmail,
            TokenPurpose purpose,
            UUID tokenId,
            String tokenHash,
            Instant expiresAt,
            Instant now) {
        requireTenantIfShopper(audience, tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql(PoolSqlRegistry.revokeOpenTokens(audience))
                .param("tenantId", tenantId)
                .param("userId", userId)
                .param("purpose", purpose.name())
                .param("now", utcNow)
                .update();

        jdbcClient
                .sql(PoolSqlRegistry.insertVerificationToken(audience))
                .param("id", tokenId)
                .param("tenantId", tenantId)
                .param("userId", userId)
                .param("email", normalizedEmail)
                .param("purpose", purpose.name())
                .param("tokenHash", tokenHash)
                .param("expiresAt", toUtcOffset(expiresAt))
                .param("now", utcNow)
                .update();
    }

    public Optional<UUID> findOpenTokenUserId(
            AuthAudience audience, UUID tenantId, TokenPurpose purpose, String tokenHash, Instant now) {
        requireTenantIfShopper(audience, tenantId);
        return jdbcClient
                .sql(PoolSqlRegistry.findOpenTokenUserId(audience))
                .param("tenantId", tenantId)
                .param("tokenHash", tokenHash)
                .param("purpose", purpose.name())
                .param("now", toUtcOffset(now))
                .query(UUID.class)
                .optional();
    }

    public Optional<ConsumedVerificationToken> consumeVerificationTokenAtomically(
            AuthAudience audience, UUID tenantId, TokenPurpose purpose, String tokenHash, Instant now) {
        requireTenantIfShopper(audience, tenantId);
        return jdbcClient
                .sql(PoolSqlRegistry.consumeTokenAtomically(audience))
                .param("tenantId", tenantId)
                .param("tokenHash", tokenHash)
                .param("purpose", purpose.name())
                .param("now", toUtcOffset(now))
                .query((rs, rowNum) -> new ConsumedVerificationToken(
                        rs.getObject("id", UUID.class),
                        audience,
                        rs.getObject("user_id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getString("normalized_email"),
                        TokenPurpose.valueOf(rs.getString("purpose"))))
                .optional();
    }

    public void revokeOpenTokens(AuthAudience audience, UUID tenantId, UUID userId, TokenPurpose purpose, Instant now) {
        requireTenantIfShopper(audience, tenantId);
        jdbcClient
                .sql(PoolSqlRegistry.revokeOpenTokens(audience))
                .param("tenantId", tenantId)
                .param("userId", userId)
                .param("purpose", purpose.name())
                .param("now", toUtcOffset(now))
                .update();
    }

    public void replacePendingMfaFactor(
            AuthAudience audience, UUID factorId, UUID userId, String encryptedSecret, Instant expiresAt, Instant now) {
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql(PoolSqlRegistry.revokePendingMfaFactors(audience))
                .param("userId", userId)
                .param("now", utcNow)
                .update();

        jdbcClient
                .sql(PoolSqlRegistry.insertPendingMfaFactor(audience))
                .param("id", factorId)
                .param("userId", userId)
                .param("encryptedSecret", encryptedSecret)
                .param("expiresAt", toUtcOffset(expiresAt))
                .param("now", utcNow)
                .update();
    }

    public Optional<MfaFactorRecord> lockMfaFactor(AuthAudience audience, UUID userId, MfaFactorStatus status) {
        return jdbcClient
                .sql(PoolSqlRegistry.selectMfaFactorForUpdate(audience, status.name()))
                .param("userId", userId)
                .query((rs, rowNum) -> mapMfaFactor(audience, rs))
                .optional();
    }

    public void activateMfaFactor(
            AuthAudience audience,
            UUID factorId,
            UUID userId,
            long initialVerifiedStep,
            List<RecoveryCodeEntry> recoveryEntries,
            Instant now) {
        String recoveryJson = jsonMapper.writeValueAsString(recoveryEntries);
        OffsetDateTime utcNow = toUtcOffset(now);
        int factorRows = jdbcClient
                .sql(PoolSqlRegistry.activateMfaFactor(audience))
                .param("factorId", factorId)
                .param("step", initialVerifiedStep)
                .param("recoveryJson", recoveryJson)
                .param("now", utcNow)
                .update();
        if (factorRows != 1) {
            throw CommerceOsException.of(ApiErrorCode.INVALID_MFA_CODE, "MFA enrollment challenge is no longer valid.");
        }
        jdbcClient
                .sql(PoolSqlRegistry.updateMfaEnabled(audience))
                .param("userId", userId)
                .param("enabled", true)
                .param("now", utcNow)
                .update();
    }

    public boolean advanceMfaStepAtomically(AuthAudience audience, UUID factorId, long matchedStep, Instant now) {
        int rows = jdbcClient
                .sql(PoolSqlRegistry.updateMfaStepIfFresh(audience))
                .param("factorId", factorId)
                .param("step", matchedStep)
                .param("now", toUtcOffset(now))
                .update();
        return rows == 1;
    }

    public void updateRecoveryCodes(
            AuthAudience audience, UUID factorId, List<RecoveryCodeEntry> recoveryEntries, Instant now) {
        String recoveryJson = jsonMapper.writeValueAsString(recoveryEntries);
        jdbcClient
                .sql(PoolSqlRegistry.updateMfaRecoveryCodes(audience))
                .param("factorId", factorId)
                .param("recoveryJson", recoveryJson)
                .param("now", toUtcOffset(now))
                .update();
    }

    private IdentityAccount mapAccount(AuthAudience audience, ResultSet rs) throws SQLException {
        return new IdentityAccount(
                rs.getObject("id", UUID.class),
                audience,
                rs.getObject("tenant_id", UUID.class),
                rs.getString("normalized_email"),
                rs.getString("password_hash"),
                rs.getString("display_name"),
                IdentityStatus.valueOf(rs.getString("status")),
                toInstant(rs.getObject("verified_at", OffsetDateTime.class)),
                toInstant(rs.getObject("last_login_at", OffsetDateTime.class)),
                rs.getLong("credential_version"),
                rs.getBoolean("mfa_enabled"),
                rs.getBoolean("mfa_mandatory"));
    }

    private SessionRecord mapSession(AuthAudience audience, ResultSet rs) throws SQLException {
        return new SessionRecord(
                rs.getObject("id", UUID.class),
                audience,
                rs.getObject("user_id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("token_hash"),
                rs.getString("csrf_token_hash"),
                AuthSessionState.valueOf(rs.getString("auth_state")),
                toInstant(rs.getObject("mfa_verified_at", OffsetDateTime.class)),
                toInstant(rs.getObject("last_seen_at", OffsetDateTime.class)),
                toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
                toInstant(rs.getObject("absolute_expires_at", OffsetDateTime.class)),
                toInstant(rs.getObject("revoked_at", OffsetDateTime.class)),
                rs.getString("revocation_reason"),
                rs.getObject("rotation_family", UUID.class),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                IdentityStatus.valueOf(rs.getString("identity_status")),
                rs.getBoolean("mfa_enabled"),
                rs.getBoolean("mfa_mandatory"),
                toInstant(rs.getObject("verified_at", OffsetDateTime.class)),
                rs.getString("normalized_email"),
                rs.getString("display_name"));
    }

    private MfaFactorRecord mapMfaFactor(AuthAudience audience, ResultSet rs) throws SQLException {
        String recoveryJson = rs.getString("recovery_json");
        List<RecoveryCodeEntry> codes = (recoveryJson == null || recoveryJson.isBlank())
                ? List.of()
                : jsonMapper.readValue(recoveryJson, RECOVERY_LIST_TYPE);
        Long step = rs.getObject("last_verified_step") != null ? rs.getLong("last_verified_step") : null;
        return new MfaFactorRecord(
                rs.getObject("id", UUID.class),
                audience,
                rs.getObject("user_id", UUID.class),
                rs.getString("type"),
                MfaFactorStatus.valueOf(rs.getString("status")),
                rs.getString("encrypted_secret"),
                step,
                toInstant(rs.getObject("verified_at", OffsetDateTime.class)),
                toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
                codes);
    }

    private static void requireTenantIfShopper(AuthAudience audience, UUID tenantId) {
        if (audience == AuthAudience.SHOPPER && tenantId == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Shopper operation requires verified tenant context.");
        }
        if (audience != AuthAudience.SHOPPER && tenantId != null) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Non-shopper pool cannot scope to fixed tenantId.");
        }
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
