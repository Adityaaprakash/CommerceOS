package com.commerceos.identity.internal.persistence;

import com.commerceos.shared.security.AuthAudience;

/**
 * Pool-partitioned static SQL statements enforcing complete physical isolation between
 * {@code merchant_*}, {@code platform_*}, and tenant-scoped {@code shopper_*} tables.
 */
final class PoolSqlRegistry {

    private PoolSqlRegistry() {}

    static String selectIdentityByEmail(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    SELECT id, NULL::uuid AS tenant_id, normalized_email, password_hash, display_name,
                           status, verified_at, last_login_at, credential_version, mfa_enabled, mfa_mandatory
                    FROM public.merchant_users
                    WHERE normalized_email = :email
                    """;
            case PLATFORM -> """
                    SELECT id, NULL::uuid AS tenant_id, normalized_email, password_hash, display_name,
                           status, verified_at, last_login_at, credential_version, mfa_enabled, true AS mfa_mandatory
                    FROM public.platform_users
                    WHERE normalized_email = :email
                    """;
            case SHOPPER -> """
                    SELECT id, tenant_id, normalized_email, password_hash, display_name,
                           status, verified_at, last_login_at, credential_version,
                           false AS mfa_enabled, false AS mfa_mandatory
                    FROM public.shopper_identities
                    WHERE tenant_id = :tenantId AND normalized_email = :email
                    """;
        };
    }

    static String selectIdentityById(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    SELECT id, NULL::uuid AS tenant_id, normalized_email, password_hash, display_name,
                           status, verified_at, last_login_at, credential_version, mfa_enabled, mfa_mandatory
                    FROM public.merchant_users
                    WHERE id = :userId
                    """;
            case PLATFORM -> """
                    SELECT id, NULL::uuid AS tenant_id, normalized_email, password_hash, display_name,
                           status, verified_at, last_login_at, credential_version, mfa_enabled, true AS mfa_mandatory
                    FROM public.platform_users
                    WHERE id = :userId
                    """;
            case SHOPPER -> """
                    SELECT id, tenant_id, normalized_email, password_hash, display_name,
                           status, verified_at, last_login_at, credential_version,
                           false AS mfa_enabled, false AS mfa_mandatory
                    FROM public.shopper_identities
                    WHERE tenant_id = :tenantId AND id = :userId
                    """;
        };
    }

    static String lockIdentityById(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    SELECT id, NULL::uuid AS tenant_id, normalized_email, password_hash, display_name,
                           status, verified_at, last_login_at, credential_version, mfa_enabled, mfa_mandatory
                    FROM public.merchant_users
                    WHERE id = :userId
                    FOR UPDATE
                    """;
            case PLATFORM -> """
                    SELECT id, NULL::uuid AS tenant_id, normalized_email, password_hash, display_name,
                           status, verified_at, last_login_at, credential_version, mfa_enabled, true AS mfa_mandatory
                    FROM public.platform_users
                    WHERE id = :userId
                    FOR UPDATE
                    """;
            case SHOPPER -> """
                    SELECT id, tenant_id, normalized_email, password_hash, display_name,
                           status, verified_at, last_login_at, credential_version,
                           false AS mfa_enabled, false AS mfa_mandatory
                    FROM public.shopper_identities
                    WHERE tenant_id = :tenantId AND id = :userId
                    FOR UPDATE
                    """;
        };
    }

    static String insertIdentity(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    INSERT INTO public.merchant_users (
                        id, normalized_email, password_hash, display_name, status, verified_at,
                        credential_version, mfa_enabled, mfa_mandatory, created_at, updated_at
                    ) VALUES (
                        :id, :email, :passwordHash, :displayName, :status, :verifiedAt,
                        1, false, :mfaMandatory, :now, :now
                    )
                    ON CONFLICT (normalized_email) DO NOTHING
                    """;
            case PLATFORM -> """
                    INSERT INTO public.platform_users (
                        id, normalized_email, password_hash, display_name, status, verified_at,
                        credential_version, mfa_enabled, created_at, updated_at
                    ) VALUES (
                        :id, :email, :passwordHash, :displayName, :status, :verifiedAt,
                        1, false, :now, :now
                    )
                    ON CONFLICT (normalized_email) DO NOTHING
                    """;
            case SHOPPER -> """
                    INSERT INTO public.shopper_identities (
                        id, tenant_id, normalized_email, password_hash, display_name, status, verified_at,
                        credential_version, created_at, updated_at
                    ) VALUES (
                        :id, :tenantId, :email, :passwordHash, :displayName, :status, :verifiedAt,
                        1, :now, :now
                    )
                    ON CONFLICT (tenant_id, normalized_email) DO NOTHING
                    """;
        };
    }

    static String updateLoginMetadata(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    UPDATE public.merchant_users
                    SET last_login_at = :now,
                        password_hash = COALESCE(:upgradedHash, password_hash),
                        updated_at = :now
                    WHERE id = :userId
                    """;
            case PLATFORM -> """
                    UPDATE public.platform_users
                    SET last_login_at = :now,
                        password_hash = COALESCE(:upgradedHash, password_hash),
                        updated_at = :now
                    WHERE id = :userId
                    """;
            case SHOPPER -> """
                    UPDATE public.shopper_identities
                    SET last_login_at = :now,
                        password_hash = COALESCE(:upgradedHash, password_hash),
                        updated_at = :now
                    WHERE tenant_id = :tenantId AND id = :userId
                    """;
        };
    }

    static String updatePasswordAndBumpCredentialVersion(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    UPDATE public.merchant_users
                    SET password_hash = :passwordHash,
                        credential_version = credential_version + 1,
                        updated_at = :now
                    WHERE id = :userId
                    """;
            case PLATFORM -> """
                    UPDATE public.platform_users
                    SET password_hash = :passwordHash,
                        credential_version = credential_version + 1,
                        updated_at = :now
                    WHERE id = :userId
                    """;
            case SHOPPER -> """
                    UPDATE public.shopper_identities
                    SET password_hash = :passwordHash,
                        credential_version = credential_version + 1,
                        updated_at = :now
                    WHERE tenant_id = :tenantId AND id = :userId
                    """;
        };
    }

    static String markIdentityVerified(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    UPDATE public.merchant_users
                    SET verified_at = COALESCE(verified_at, :now), updated_at = :now
                    WHERE id = :userId AND status = 'ACTIVE'
                    """;
            case PLATFORM -> """
                    UPDATE public.platform_users
                    SET verified_at = COALESCE(verified_at, :now), updated_at = :now
                    WHERE id = :userId AND status = 'ACTIVE'
                    """;
            case SHOPPER -> """
                    UPDATE public.shopper_identities
                    SET verified_at = COALESCE(verified_at, :now), updated_at = :now
                    WHERE tenant_id = :tenantId AND id = :userId AND status = 'ACTIVE'
                    """;
        };
    }

    static String updateIdentityStatus(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> "UPDATE public.merchant_users SET status = :status, updated_at = :now WHERE id = :userId";
            case PLATFORM -> "UPDATE public.platform_users SET status = :status, updated_at = :now WHERE id = :userId";
            case SHOPPER ->
                "UPDATE public.shopper_identities SET status = :status, updated_at = :now WHERE tenant_id = :tenantId AND id = :userId";
        };
    }

    static String updateMfaEnabled(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT ->
                "UPDATE public.merchant_users SET mfa_enabled = :enabled, updated_at = :now WHERE id = :userId";
            case PLATFORM ->
                "UPDATE public.platform_users SET mfa_enabled = :enabled, updated_at = :now WHERE id = :userId";
            case SHOPPER -> throw new IllegalArgumentException("SHOPPER pool does not support MFA");
        };
    }

    static String insertSession(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    INSERT INTO public.merchant_sessions (
                        id, merchant_user_id, token_hash, csrf_token_hash, auth_state, mfa_verified_at,
                        last_seen_at, expires_at, absolute_expires_at, rotation_family, created_at, updated_at
                    ) VALUES (
                        :id, :userId, :tokenHash, :csrfTokenHash, :authState, :mfaVerifiedAt,
                        :lastSeenAt, :expiresAt, :absoluteExpiresAt, :rotationFamily, :now, :now
                    )
                    """;
            case PLATFORM -> """
                    INSERT INTO public.platform_sessions (
                        id, platform_user_id, token_hash, csrf_token_hash, auth_state, mfa_verified_at,
                        last_seen_at, expires_at, absolute_expires_at, rotation_family, created_at, updated_at
                    ) VALUES (
                        :id, :userId, :tokenHash, :csrfTokenHash, :authState, :mfaVerifiedAt,
                        :lastSeenAt, :expiresAt, :absoluteExpiresAt, :rotationFamily, :now, :now
                    )
                    """;
            case SHOPPER -> """
                    INSERT INTO public.shopper_sessions (
                        id, tenant_id, shopper_identity_id, token_hash, csrf_token_hash, auth_state, mfa_verified_at,
                        last_seen_at, expires_at, absolute_expires_at, rotation_family, created_at, updated_at
                    ) VALUES (
                        :id, :tenantId, :userId, :tokenHash, :csrfTokenHash, 'AUTHENTICATED', NULL,
                        :lastSeenAt, :expiresAt, :absoluteExpiresAt, :rotationFamily, :now, :now
                    )
                    """;
        };
    }

    static String selectSessionByTokenHash(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    SELECT s.id, NULL::uuid AS tenant_id, s.merchant_user_id AS user_id,
                           s.token_hash, s.csrf_token_hash,
                           s.auth_state, s.mfa_verified_at, s.last_seen_at, s.expires_at, s.absolute_expires_at,
                           s.revoked_at, s.revocation_reason, s.rotation_family, s.created_at,
                           u.status AS identity_status, u.mfa_enabled, u.mfa_mandatory, u.verified_at,
                           u.normalized_email, u.display_name
                    FROM public.merchant_sessions s
                    JOIN public.merchant_users u ON u.id = s.merchant_user_id
                    WHERE s.token_hash = :tokenHash
                    """;
            case PLATFORM -> """
                    SELECT s.id, NULL::uuid AS tenant_id, s.platform_user_id AS user_id,
                           s.token_hash, s.csrf_token_hash,
                           s.auth_state, s.mfa_verified_at, s.last_seen_at, s.expires_at, s.absolute_expires_at,
                           s.revoked_at, s.revocation_reason, s.rotation_family, s.created_at,
                           u.status AS identity_status, u.mfa_enabled, true AS mfa_mandatory, u.verified_at,
                           u.normalized_email, u.display_name
                    FROM public.platform_sessions s
                    JOIN public.platform_users u ON u.id = s.platform_user_id
                    WHERE s.token_hash = :tokenHash
                    """;
            case SHOPPER -> """
                    SELECT s.id, s.tenant_id, s.shopper_identity_id AS user_id, s.token_hash, s.csrf_token_hash,
                           s.auth_state, s.mfa_verified_at, s.last_seen_at, s.expires_at, s.absolute_expires_at,
                           s.revoked_at, s.revocation_reason, s.rotation_family, s.created_at,
                           u.status AS identity_status, false AS mfa_enabled, false AS mfa_mandatory, u.verified_at,
                           u.normalized_email, u.display_name
                    FROM public.shopper_sessions s
                    JOIN public.shopper_identities u ON u.tenant_id = s.tenant_id AND u.id = s.shopper_identity_id
                    WHERE s.tenant_id = :tenantId AND s.token_hash = :tokenHash
                    """;
        };
    }

    static String touchSessionLastSeen(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    UPDATE public.merchant_sessions
                    SET last_seen_at = :lastSeenAt, expires_at = :expiresAt, updated_at = :lastSeenAt
                    WHERE id = :sessionId AND revoked_at IS NULL
                    """;
            case PLATFORM -> """
                    UPDATE public.platform_sessions
                    SET last_seen_at = :lastSeenAt, expires_at = :expiresAt, updated_at = :lastSeenAt
                    WHERE id = :sessionId AND revoked_at IS NULL
                    """;
            case SHOPPER -> """
                    UPDATE public.shopper_sessions
                    SET last_seen_at = :lastSeenAt, expires_at = :expiresAt, updated_at = :lastSeenAt
                    WHERE tenant_id = :tenantId AND id = :sessionId AND revoked_at IS NULL
                    """;
        };
    }

    static String updateMerchantSessionAuthState() {
        return """
                UPDATE public.merchant_sessions
                SET auth_state = :authState, updated_at = :now
                WHERE id = :sessionId AND revoked_at IS NULL
                """;
    }

    static String revokeSingleSession(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    UPDATE public.merchant_sessions
                    SET revoked_at = :now, revocation_reason = :reason, updated_at = :now
                    WHERE id = :sessionId AND revoked_at IS NULL
                    """;
            case PLATFORM -> """
                    UPDATE public.platform_sessions
                    SET revoked_at = :now, revocation_reason = :reason, updated_at = :now
                    WHERE id = :sessionId AND revoked_at IS NULL
                    """;
            case SHOPPER -> """
                    UPDATE public.shopper_sessions
                    SET revoked_at = :now, revocation_reason = :reason, updated_at = :now
                    WHERE tenant_id = :tenantId AND id = :sessionId AND revoked_at IS NULL
                    """;
        };
    }

    static String revokeAllUserSessions(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    UPDATE public.merchant_sessions
                    SET revoked_at = :now, revocation_reason = :reason, updated_at = :now
                    WHERE merchant_user_id = :userId AND revoked_at IS NULL
                    """;
            case PLATFORM -> """
                    UPDATE public.platform_sessions
                    SET revoked_at = :now, revocation_reason = :reason, updated_at = :now
                    WHERE platform_user_id = :userId AND revoked_at IS NULL
                    """;
            case SHOPPER -> """
                    UPDATE public.shopper_sessions
                    SET revoked_at = :now, revocation_reason = :reason, updated_at = :now
                    WHERE tenant_id = :tenantId AND shopper_identity_id = :userId AND revoked_at IS NULL
                    """;
        };
    }

    static String insertVerificationToken(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    INSERT INTO public.merchant_verification_tokens (
                        id, merchant_user_id, purpose, token_hash, expires_at, created_at
                    ) VALUES (
                        :id, :userId, :purpose, :tokenHash, :expiresAt, :now
                    )
                    """;
            case PLATFORM ->
                throw new IllegalArgumentException(
                        "PLATFORM email verification tokens are disabled; use administrative recovery.");
            case SHOPPER -> """
                    INSERT INTO public.shopper_verification_tokens (
                        id, tenant_id, shopper_identity_id, normalized_email,
                        purpose, token_hash, expires_at, created_at
                    ) VALUES (
                        :id, :tenantId, :userId, :email, :purpose, :tokenHash, :expiresAt, :now
                    )
                    """;
        };
    }

    static String revokeOpenTokens(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    UPDATE public.merchant_verification_tokens
                    SET revoked_at = :now
                    WHERE merchant_user_id = :userId
                      AND purpose = :purpose AND consumed_at IS NULL AND revoked_at IS NULL
                    """;
            case PLATFORM ->
                throw new IllegalArgumentException(
                        "PLATFORM email verification tokens are disabled; use administrative recovery.");
            case SHOPPER -> """
                    UPDATE public.shopper_verification_tokens
                    SET revoked_at = :now
                    WHERE tenant_id = :tenantId AND shopper_identity_id = :userId
                      AND purpose = :purpose AND consumed_at IS NULL AND revoked_at IS NULL
                    """;
        };
    }

    static String findOpenTokenUserId(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    SELECT merchant_user_id AS user_id
                    FROM public.merchant_verification_tokens
                    WHERE token_hash = :tokenHash
                      AND purpose = :purpose
                      AND consumed_at IS NULL
                      AND revoked_at IS NULL
                      AND expires_at > :now
                    """;
            case PLATFORM ->
                throw new IllegalArgumentException(
                        "PLATFORM email verification tokens are disabled; use administrative recovery.");
            case SHOPPER -> """
                    SELECT shopper_identity_id AS user_id
                    FROM public.shopper_verification_tokens
                    WHERE tenant_id = :tenantId
                      AND token_hash = :tokenHash
                      AND purpose = :purpose
                      AND consumed_at IS NULL
                      AND revoked_at IS NULL
                      AND expires_at > :now
                    """;
        };
    }

    static String consumeTokenAtomically(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    UPDATE public.merchant_verification_tokens t
                    SET consumed_at = :now
                    FROM public.merchant_users u
                    WHERE t.merchant_user_id = u.id
                      AND t.token_hash = :tokenHash
                      AND t.purpose = :purpose
                      AND t.consumed_at IS NULL
                      AND t.revoked_at IS NULL
                      AND t.expires_at > :now
                    RETURNING t.id, NULL::uuid AS tenant_id, t.merchant_user_id AS user_id,
                              u.normalized_email, t.purpose
                    """;
            case PLATFORM ->
                throw new IllegalArgumentException(
                        "PLATFORM email verification tokens are disabled; use administrative recovery.");
            case SHOPPER -> """
                    UPDATE public.shopper_verification_tokens
                    SET consumed_at = :now
                    WHERE tenant_id = :tenantId
                      AND token_hash = :tokenHash
                      AND purpose = :purpose
                      AND consumed_at IS NULL
                      AND revoked_at IS NULL
                      AND expires_at > :now
                    RETURNING id, tenant_id, shopper_identity_id AS user_id, normalized_email, purpose
                    """;
        };
    }

    static String revokePendingMfaFactors(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    UPDATE public.merchant_mfa_factors
                    SET status = 'REVOKED', updated_at = :now
                    WHERE merchant_user_id = :userId AND type = 'TOTP' AND status = 'PENDING'
                    """;
            case PLATFORM -> """
                    UPDATE public.platform_mfa_factors
                    SET status = 'REVOKED', updated_at = :now
                    WHERE platform_user_id = :userId AND type = 'TOTP' AND status = 'PENDING'
                    """;
            case SHOPPER -> throw new IllegalArgumentException("SHOPPER pool does not support MFA");
        };
    }

    static String insertPendingMfaFactor(AuthAudience audience) {
        return switch (audience) {
            case MERCHANT -> """
                    INSERT INTO public.merchant_mfa_factors (
                        id, merchant_user_id, type, status, encrypted_secret, expires_at,
                        recovery_code_hashes, created_at, updated_at
                    ) VALUES (
                        :id, :userId, 'TOTP', 'PENDING', :encryptedSecret, :expiresAt,
                        '[]'::jsonb, :now, :now
                    )
                    """;
            case PLATFORM -> """
                    INSERT INTO public.platform_mfa_factors (
                        id, platform_user_id, type, status, encrypted_secret, expires_at,
                        recovery_code_hashes, created_at, updated_at
                    ) VALUES (
                        :id, :userId, 'TOTP', 'PENDING', :encryptedSecret, :expiresAt,
                        '[]'::jsonb, :now, :now
                    )
                    """;
            case SHOPPER -> throw new IllegalArgumentException("SHOPPER pool does not support MFA");
        };
    }

    static String selectMfaFactorForUpdate(AuthAudience audience, String status) {
        String table =
                audience == AuthAudience.MERCHANT ? "public.merchant_mfa_factors" : "public.platform_mfa_factors";
        String fkCol = audience == AuthAudience.MERCHANT ? "merchant_user_id" : "platform_user_id";
        if (audience == AuthAudience.SHOPPER) {
            throw new IllegalArgumentException("SHOPPER pool does not support MFA");
        }
        return "SELECT id, "
                + fkCol
                + " AS user_id, type, status, encrypted_secret, last_verified_step, verified_at, expires_at, "
                + "CAST(recovery_code_hashes AS text) AS recovery_json "
                + "FROM "
                + table
                + " WHERE "
                + fkCol
                + " = :userId AND type = 'TOTP' AND status = '"
                + status
                + "' FOR UPDATE";
    }

    static String activateMfaFactor(AuthAudience audience) {
        String table =
                audience == AuthAudience.MERCHANT ? "public.merchant_mfa_factors" : "public.platform_mfa_factors";
        return "UPDATE "
                + table
                + " SET status = 'ACTIVE', verified_at = :now, expires_at = NULL, last_verified_step = :step, "
                + "recovery_code_hashes = CAST(:recoveryJson AS jsonb), updated_at = :now "
                + "WHERE id = :factorId AND status = 'PENDING'";
    }

    static String updateMfaStepIfFresh(AuthAudience audience) {
        String table =
                audience == AuthAudience.MERCHANT ? "public.merchant_mfa_factors" : "public.platform_mfa_factors";
        return "UPDATE "
                + table
                + " SET last_verified_step = :step, updated_at = :now "
                + "WHERE id = :factorId AND status = 'ACTIVE' AND (last_verified_step IS NULL OR last_verified_step < :step)";
    }

    static String updateMfaRecoveryCodes(AuthAudience audience) {
        String table =
                audience == AuthAudience.MERCHANT ? "public.merchant_mfa_factors" : "public.platform_mfa_factors";
        return "UPDATE "
                + table
                + " SET recovery_code_hashes = CAST(:recoveryJson AS jsonb), updated_at = :now "
                + "WHERE id = :factorId AND status = 'ACTIVE'";
    }
}
