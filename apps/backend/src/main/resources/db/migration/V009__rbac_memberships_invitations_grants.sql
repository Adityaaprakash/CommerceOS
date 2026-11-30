-- CommerceOS Phase 2C: Fixed-Role RBAC Memberships, Staff Invitations & Platform Support Grants
-- Forward-only migration executed strictly as migration_owner.

-- ============================================================================
-- 1. Tenant-Scoped Merchant Memberships (`memberships`, FORCE RLS)
-- ============================================================================

CREATE TABLE public.memberships (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    merchant_user_id uuid NOT NULL REFERENCES public.merchant_users(id),
    system_role varchar(24) NOT NULL
        CHECK (system_role IN ('OWNER', 'MANAGER', 'CATALOG', 'FULFILMENT', 'FINANCE')),
    extra_permissions text[] NOT NULL DEFAULT '{}'::text[],
    status varchar(24) NOT NULL
        CHECK (status IN ('ACTIVE', 'SUSPENDED', 'REVOKED')),
    invited_by uuid NULL REFERENCES public.merchant_users(id),
    revoked_by uuid NULL REFERENCES public.merchant_users(id),
    revoked_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_memberships_tenant_merchant UNIQUE (tenant_id, merchant_user_id),
    CONSTRAINT uk_memberships_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT chk_memberships_extra_allowed CHECK (
        extra_permissions <@ ARRAY['REFUND_INITIATE', 'FINANCE_EXPORT', 'THEME_PUBLISH']::text[]
    ),
    CONSTRAINT chk_memberships_extra_role CHECK (
        system_role = 'MANAGER' OR cardinality(extra_permissions) = 0
    ),
    CONSTRAINT chk_memberships_revoked_ts CHECK (
        (status = 'REVOKED') = (revoked_at IS NOT NULL)
    )
);

CREATE INDEX idx_memberships_merchant_status
    ON public.memberships (merchant_user_id, status);

CREATE INDEX idx_memberships_tenant_role_status
    ON public.memberships (tenant_id, system_role, status);

ALTER TABLE public.memberships ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.memberships FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.memberships
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.memberships FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.memberships TO app_runtime;

-- ============================================================================
-- 2. Tenant-Scoped Expiring Single-Use Staff Invitations (`staff_invitations`, FORCE RLS)
-- ============================================================================

CREATE TABLE public.staff_invitations (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    normalized_email varchar(320) NOT NULL,
    system_role varchar(24) NOT NULL
        CHECK (system_role IN ('OWNER', 'MANAGER', 'CATALOG', 'FULFILMENT', 'FINANCE')),
    extra_permissions text[] NOT NULL DEFAULT '{}'::text[],
    invited_by uuid NOT NULL REFERENCES public.merchant_users(id),
    invited_by_membership_id uuid NOT NULL,
    accepted_by_membership_id uuid NULL,
    token_hash char(64) NOT NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('PENDING', 'ACCEPTED', 'REVOKED', 'EXPIRED')),
    expires_at timestamptz NOT NULL,
    accepted_at timestamptz NULL,
    revoked_at timestamptz NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_staff_invitations_token_hash UNIQUE (token_hash),
    CONSTRAINT uk_staff_invitations_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_staff_invitations_inviter_membership
        FOREIGN KEY (tenant_id, invited_by_membership_id) REFERENCES public.memberships(tenant_id, id),
    CONSTRAINT fk_staff_invitations_accepter_membership
        FOREIGN KEY (tenant_id, accepted_by_membership_id) REFERENCES public.memberships(tenant_id, id),
    CONSTRAINT chk_staff_invitations_email_norm CHECK (
        normalized_email = lower(btrim(normalized_email)) AND length(normalized_email) >= 3
    ),
    CONSTRAINT chk_staff_invitations_extra_allowed CHECK (
        extra_permissions <@ ARRAY['REFUND_INITIATE', 'FINANCE_EXPORT', 'THEME_PUBLISH']::text[]
    ),
    CONSTRAINT chk_staff_invitations_extra_role CHECK (
        system_role = 'MANAGER' OR cardinality(extra_permissions) = 0
    ),
    CONSTRAINT chk_staff_invitations_token_hex CHECK (
        token_hash ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_staff_invitations_expiry CHECK (expires_at > created_at),
    CONSTRAINT chk_staff_invitations_accepted CHECK (
        (status = 'ACCEPTED') = (accepted_at IS NOT NULL AND accepted_by_membership_id IS NOT NULL)
    )
);

CREATE UNIQUE INDEX uk_staff_invitations_pending_email
    ON public.staff_invitations (tenant_id, normalized_email)
    WHERE status = 'PENDING';

CREATE INDEX idx_staff_invitations_tenant_status
    ON public.staff_invitations (tenant_id, status, expires_at);

ALTER TABLE public.staff_invitations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.staff_invitations FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.staff_invitations
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.staff_invitations FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.staff_invitations TO app_runtime;

-- ============================================================================
-- 3. Global Scoped Platform Support Grants (`support_grants`, <= 60 min lifetime)
-- ============================================================================

CREATE TABLE public.support_grants (
    id uuid PRIMARY KEY,
    operator_id uuid NOT NULL REFERENCES public.platform_users(id),
    target_tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    ticket_ref varchar(64) NOT NULL
        CHECK (length(btrim(ticket_ref)) BETWEEN 2 AND 64),
    reason varchar(500) NOT NULL
        CHECK (length(btrim(reason)) BETWEEN 5 AND 500),
    scopes text[] NOT NULL
        CHECK (cardinality(scopes) >= 1),
    status varchar(24) NOT NULL
        CHECK (status IN ('PENDING_APPROVAL', 'APPROVED', 'REVOKED')),
    requested_by uuid NOT NULL REFERENCES public.platform_users(id),
    approved_by uuid NULL REFERENCES public.platform_users(id),
    approved_at timestamptz NULL,
    expires_at timestamptz NOT NULL,
    revoked_by uuid NULL REFERENCES public.platform_users(id),
    revoked_at timestamptz NULL,
    revocation_reason varchar(255) NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT chk_support_grants_max_lifetime CHECK (
        expires_at > created_at AND expires_at <= created_at + interval '60 minutes'
    ),
    CONSTRAINT chk_support_grants_no_wildcard CHECK (
        NOT ('*' = ANY(scopes)) AND NOT ('ALL' = ANY(scopes))
    ),
    CONSTRAINT chk_support_grants_valid_scopes CHECK (
        scopes <@ ARRAY[
            'SUPPORT_TENANT_READ',
            'SUPPORT_ORDER_INSPECT',
            'SUPPORT_OUTBOX_REPLAY',
            'SUPPORT_WEBHOOK_INSPECT',
            'SUPPORT_AUDIT_READ',
            'SUPPORT_DOMAIN_DIAGNOSE'
        ]::text[]
    ),
    CONSTRAINT chk_support_grants_four_eyes CHECK (
        approved_by IS NULL OR (approved_by <> requested_by AND approved_by <> operator_id)
    ),
    CONSTRAINT chk_support_grants_approved_fields CHECK (
        status <> 'APPROVED' OR (approved_by IS NOT NULL AND approved_at IS NOT NULL)
    ),
    CONSTRAINT chk_support_grants_revoked_fields CHECK (
        (status = 'REVOKED') = (revoked_at IS NOT NULL)
    )
);

CREATE INDEX idx_support_grants_operator_tenant
    ON public.support_grants (operator_id, target_tenant_id, status, expires_at);

CREATE INDEX idx_support_grants_target_tenant
    ON public.support_grants (target_tenant_id, created_at DESC);

REVOKE ALL ON TABLE public.support_grants FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.support_grants TO app_runtime;

-- Link tenant audit_logs.support_grant_id to authoritative support_grants.id.
ALTER TABLE public.audit_logs
    ADD CONSTRAINT fk_audit_logs_support_grant FOREIGN KEY (support_grant_id) REFERENCES public.support_grants(id);

CREATE INDEX idx_audit_logs_support_grant
    ON public.audit_logs (tenant_id, support_grant_id)
    WHERE support_grant_id IS NOT NULL;
