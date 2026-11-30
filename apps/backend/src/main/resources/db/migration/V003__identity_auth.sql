-- CommerceOS Phase 2A Identity Pools, Sessions, Verification Tokens & MFA Schema
-- Executed strictly by `migration_owner` after V001__foundation.sql and V002__shared_audit_outbox.sql.
-- Enforces strict ADR-003 physical separation across:
--   1. merchant_* (global merchant accounts)
--   2. platform_* (isolated internal platform operator accounts)
--   3. shopper_*  (tenant-scoped storefront customer identities)
--
-- Phase 2B Deferral Notice for shopper_* tables:
--   `shopper_identities`, `shopper_sessions`, and `shopper_verification_tokens` already enforce
--   `tenant_id uuid NOT NULL`, `UNIQUE (tenant_id, id)`, and composite `(tenant_id, ...)` foreign keys.
--   Because the `tenants` table and `app.tenant_id` session variable context are created in Phase 2B,
--   the following Phase 2B migration MUST attach:
--     1. `FOREIGN KEY (tenant_id) REFERENCES public.tenants(id)` on all three `shopper_*` tables
--     2. `ALTER TABLE ... ENABLE ROW LEVEL SECURITY` + `FORCE ROW LEVEL SECURITY`
--     3. Tenant isolation `USING` / `WITH CHECK` policies matching
--        `tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid`
--   Until Phase 2B activates trusted domain/tenant resolution, application HTTP paths reject unresolved
--   shopper tenant contexts fail-closed.

-- ============================================================================
-- 1. Global Merchant Identity Pool (`merchant_*`)
-- ============================================================================

CREATE TABLE public.merchant_users (
    id uuid PRIMARY KEY,
    normalized_email varchar(320) NOT NULL,
    password_hash varchar(255) NOT NULL,
    display_name varchar(120) NOT NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('ACTIVE', 'SUSPENDED', 'DISABLED')),
    verified_at timestamptz NULL,
    last_login_at timestamptz NULL,
    credential_version bigint NOT NULL DEFAULT 1 CHECK (credential_version >= 1),
    mfa_enabled boolean NOT NULL DEFAULT false,
    mfa_mandatory boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_merchant_users_normalized_email UNIQUE (normalized_email),
    CONSTRAINT chk_merchant_users_email_norm CHECK (
        normalized_email = lower(btrim(normalized_email)) AND length(normalized_email) >= 3
    )
);

CREATE TABLE public.merchant_sessions (
    id uuid PRIMARY KEY,
    merchant_user_id uuid NOT NULL REFERENCES public.merchant_users(id),
    token_hash char(64) NOT NULL,
    csrf_token_hash char(64) NOT NULL,
    auth_state varchar(32) NOT NULL
        CHECK (auth_state IN ('AUTHENTICATED', 'MFA_CHALLENGE', 'MFA_ENROLL_REQUIRED')),
    mfa_verified_at timestamptz NULL,
    last_seen_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    absolute_expires_at timestamptz NOT NULL,
    revoked_at timestamptz NULL,
    revocation_reason varchar(64) NULL,
    rotation_family uuid NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_merchant_sessions_token_hash UNIQUE (token_hash),
    CONSTRAINT chk_merchant_sessions_expiry CHECK (absolute_expires_at >= created_at)
);

CREATE INDEX idx_merchant_sessions_user_active
    ON public.merchant_sessions (merchant_user_id, revoked_at, absolute_expires_at);

CREATE INDEX idx_merchant_sessions_active_expiry
    ON public.merchant_sessions (expires_at)
    WHERE revoked_at IS NULL;

CREATE TABLE public.merchant_verification_tokens (
    id uuid PRIMARY KEY,
    merchant_user_id uuid NOT NULL REFERENCES public.merchant_users(id),
    purpose varchar(32) NOT NULL
        CHECK (purpose IN ('VERIFY_EMAIL', 'RESET_PASSWORD')),
    token_hash char(64) NOT NULL,
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz NULL,
    revoked_at timestamptz NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_merchant_verification_tokens_hash UNIQUE (token_hash)
);

CREATE INDEX idx_merchant_verification_tokens_open
    ON public.merchant_verification_tokens (merchant_user_id, purpose)
    WHERE consumed_at IS NULL AND revoked_at IS NULL;

CREATE TABLE public.merchant_mfa_factors (
    id uuid PRIMARY KEY,
    merchant_user_id uuid NOT NULL REFERENCES public.merchant_users(id),
    type varchar(24) NOT NULL
        CHECK (type IN ('TOTP', 'WEBAUTHN')),
    status varchar(24) NOT NULL
        CHECK (status IN ('PENDING', 'ACTIVE', 'REVOKED')),
    encrypted_secret text NOT NULL,
    last_verified_step bigint NULL,
    verified_at timestamptz NULL,
    expires_at timestamptz NULL,
    recovery_code_hashes jsonb NOT NULL DEFAULT '[]'::jsonb,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);

CREATE UNIQUE INDEX uk_merchant_mfa_factors_active
    ON public.merchant_mfa_factors (merchant_user_id, type)
    WHERE status = 'ACTIVE';

CREATE UNIQUE INDEX uk_merchant_mfa_factors_pending
    ON public.merchant_mfa_factors (merchant_user_id, type)
    WHERE status = 'PENDING';

-- ============================================================================
-- 2. Isolated Platform Operator Identity Pool (`platform_*`)
-- ============================================================================

CREATE TABLE public.platform_users (
    id uuid PRIMARY KEY,
    normalized_email varchar(320) NOT NULL,
    password_hash varchar(255) NOT NULL,
    display_name varchar(120) NOT NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('ACTIVE', 'SUSPENDED', 'DISABLED')),
    verified_at timestamptz NULL,
    last_login_at timestamptz NULL,
    credential_version bigint NOT NULL DEFAULT 1 CHECK (credential_version >= 1),
    mfa_enabled boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_platform_users_normalized_email UNIQUE (normalized_email),
    CONSTRAINT chk_platform_users_email_norm CHECK (
        normalized_email = lower(btrim(normalized_email)) AND length(normalized_email) >= 3
    )
);

CREATE TABLE public.platform_sessions (
    id uuid PRIMARY KEY,
    platform_user_id uuid NOT NULL REFERENCES public.platform_users(id),
    token_hash char(64) NOT NULL,
    csrf_token_hash char(64) NOT NULL,
    auth_state varchar(32) NOT NULL
        CHECK (auth_state IN ('AUTHENTICATED', 'MFA_CHALLENGE', 'MFA_ENROLL_REQUIRED')),
    mfa_verified_at timestamptz NULL,
    last_seen_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    absolute_expires_at timestamptz NOT NULL,
    revoked_at timestamptz NULL,
    revocation_reason varchar(64) NULL,
    rotation_family uuid NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_platform_sessions_token_hash UNIQUE (token_hash),
    CONSTRAINT chk_platform_sessions_expiry CHECK (absolute_expires_at >= created_at)
);

CREATE INDEX idx_platform_sessions_user_active
    ON public.platform_sessions (platform_user_id, revoked_at, absolute_expires_at);

CREATE INDEX idx_platform_sessions_active_expiry
    ON public.platform_sessions (expires_at)
    WHERE revoked_at IS NULL;

CREATE TABLE public.platform_verification_tokens (
    id uuid PRIMARY KEY,
    platform_user_id uuid NOT NULL REFERENCES public.platform_users(id),
    purpose varchar(32) NOT NULL
        CHECK (purpose IN ('RESET_PASSWORD')),
    token_hash char(64) NOT NULL,
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz NULL,
    revoked_at timestamptz NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_platform_verification_tokens_hash UNIQUE (token_hash)
);

CREATE INDEX idx_platform_verification_tokens_open
    ON public.platform_verification_tokens (platform_user_id, purpose)
    WHERE consumed_at IS NULL AND revoked_at IS NULL;

CREATE TABLE public.platform_mfa_factors (
    id uuid PRIMARY KEY,
    platform_user_id uuid NOT NULL REFERENCES public.platform_users(id),
    type varchar(24) NOT NULL
        CHECK (type IN ('TOTP', 'WEBAUTHN')),
    status varchar(24) NOT NULL
        CHECK (status IN ('PENDING', 'ACTIVE', 'REVOKED')),
    encrypted_secret text NOT NULL,
    last_verified_step bigint NULL,
    verified_at timestamptz NULL,
    expires_at timestamptz NULL,
    recovery_code_hashes jsonb NOT NULL DEFAULT '[]'::jsonb,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL
);

CREATE UNIQUE INDEX uk_platform_mfa_factors_active
    ON public.platform_mfa_factors (platform_user_id, type)
    WHERE status = 'ACTIVE';

CREATE UNIQUE INDEX uk_platform_mfa_factors_pending
    ON public.platform_mfa_factors (platform_user_id, type)
    WHERE status = 'PENDING';

-- ============================================================================
-- 3. Tenant-Scoped Shopper Identity Pool (`shopper_*`, Phase 2B FK + RLS pending)
-- ============================================================================

CREATE TABLE public.shopper_identities (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    normalized_email varchar(320) NOT NULL,
    password_hash varchar(255) NOT NULL,
    display_name varchar(120) NOT NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('ACTIVE', 'SUSPENDED', 'DISABLED')),
    verified_at timestamptz NULL,
    last_login_at timestamptz NULL,
    credential_version bigint NOT NULL DEFAULT 1 CHECK (credential_version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_shopper_identities_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_shopper_identities_tenant_email UNIQUE (tenant_id, normalized_email),
    CONSTRAINT chk_shopper_identities_email_norm CHECK (
        normalized_email = lower(btrim(normalized_email)) AND length(normalized_email) >= 3
    )
);

CREATE TABLE public.shopper_sessions (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    shopper_identity_id uuid NOT NULL,
    token_hash char(64) NOT NULL,
    csrf_token_hash char(64) NOT NULL,
    auth_state varchar(32) NOT NULL DEFAULT 'AUTHENTICATED'
        CHECK (auth_state = 'AUTHENTICATED'),
    mfa_verified_at timestamptz NULL,
    last_seen_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    absolute_expires_at timestamptz NOT NULL,
    revoked_at timestamptz NULL,
    revocation_reason varchar(64) NULL,
    rotation_family uuid NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_shopper_sessions_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_shopper_sessions_token_hash UNIQUE (token_hash),
    CONSTRAINT fk_shopper_sessions_identity FOREIGN KEY (tenant_id, shopper_identity_id)
        REFERENCES public.shopper_identities(tenant_id, id),
    CONSTRAINT chk_shopper_sessions_expiry CHECK (absolute_expires_at >= created_at)
);

CREATE INDEX idx_shopper_sessions_identity_active
    ON public.shopper_sessions (tenant_id, shopper_identity_id, revoked_at, absolute_expires_at);

CREATE INDEX idx_shopper_sessions_active_expiry
    ON public.shopper_sessions (expires_at)
    WHERE revoked_at IS NULL;

CREATE TABLE public.shopper_verification_tokens (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    shopper_identity_id uuid NULL,
    normalized_email varchar(320) NOT NULL,
    purpose varchar(32) NOT NULL
        CHECK (purpose IN ('VERIFY_EMAIL', 'RESET_PASSWORD', 'GUEST_TRACKING_OTP', 'PRIVACY_VERIFY')),
    token_hash char(64) NOT NULL,
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz NULL,
    revoked_at timestamptz NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_shopper_verification_tokens_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_shopper_verification_tokens_hash UNIQUE (token_hash),
    CONSTRAINT fk_shopper_verification_tokens_identity FOREIGN KEY (tenant_id, shopper_identity_id)
        REFERENCES public.shopper_identities(tenant_id, id),
    CONSTRAINT chk_shopper_verification_tokens_email_norm CHECK (
        normalized_email = lower(btrim(normalized_email)) AND length(normalized_email) >= 3
    )
);

CREATE INDEX idx_shopper_verification_tokens_open
    ON public.shopper_verification_tokens (tenant_id, shopper_identity_id, purpose)
    WHERE consumed_at IS NULL AND revoked_at IS NULL;

-- ============================================================================
-- 4. Least-Privilege Runtime Grants (`PUBLIC` revoked, zero DELETE/TRUNCATE)
-- ============================================================================

REVOKE ALL ON TABLE public.merchant_users FROM PUBLIC;
REVOKE ALL ON TABLE public.merchant_sessions FROM PUBLIC;
REVOKE ALL ON TABLE public.merchant_verification_tokens FROM PUBLIC;
REVOKE ALL ON TABLE public.merchant_mfa_factors FROM PUBLIC;

REVOKE ALL ON TABLE public.platform_users FROM PUBLIC;
REVOKE ALL ON TABLE public.platform_sessions FROM PUBLIC;
REVOKE ALL ON TABLE public.platform_verification_tokens FROM PUBLIC;
REVOKE ALL ON TABLE public.platform_mfa_factors FROM PUBLIC;

REVOKE ALL ON TABLE public.shopper_identities FROM PUBLIC;
REVOKE ALL ON TABLE public.shopper_sessions FROM PUBLIC;
REVOKE ALL ON TABLE public.shopper_verification_tokens FROM PUBLIC;

GRANT SELECT, INSERT, UPDATE ON TABLE public.merchant_users TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.merchant_sessions TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.merchant_verification_tokens TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.merchant_mfa_factors TO app_runtime;

GRANT SELECT, INSERT, UPDATE ON TABLE public.platform_users TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.platform_sessions TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.platform_verification_tokens TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.platform_mfa_factors TO app_runtime;

-- Phase 2A shopper DDL grants SELECT, INSERT, UPDATE strictly for repository persistence and
-- controlled test fixtures; public shopper HTTP paths remain fail-closed until Phase 2B adds
-- trusted domain resolution, tenants(id) foreign keys, and FORCE ROW LEVEL SECURITY.
GRANT SELECT, INSERT, UPDATE ON TABLE public.shopper_identities TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.shopper_sessions TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.shopper_verification_tokens TO app_runtime;
