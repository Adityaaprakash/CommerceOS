-- CommerceOS Phase 7B.1: Merchant Shipping Connections (Envelope-Encrypted Credentials),
-- Webhook Secret Rotation Grace Window, and Pre-Tenant rls_lookup_owner Lookup.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.shipping_connections (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    connection_ref varchar(64) NOT NULL
        CHECK (connection_ref ~ '^sconn_[A-Za-z0-9_-]{8,56}$'),
    provider varchar(32) NOT NULL
        CHECK (provider IN ('SHIPROCKET')),
    mode varchar(16) NOT NULL
        CHECK (mode IN ('TEST', 'LIVE')),
    external_account_id varchar(128) NOT NULL
        CHECK (length(btrim(external_account_id)) BETWEEN 1 AND 128),
    pickup_location_name varchar(128) NOT NULL
        CHECK (length(btrim(pickup_location_name)) BETWEEN 1 AND 128),
    email_masked varchar(128) NOT NULL
        CHECK (length(btrim(email_masked)) BETWEEN 4 AND 128),
    encrypted_credentials text NOT NULL
        CHECK (length(encrypted_credentials) > 0),
    encrypted_webhook_secret text NULL,
    webhook_secret_version bigint NOT NULL DEFAULT 1
        CHECK (webhook_secret_version >= 1),
    previous_encrypted_webhook_secret text NULL,
    previous_webhook_secret_version bigint NULL
        CHECK (previous_webhook_secret_version IS NULL OR previous_webhook_secret_version >= 1),
    previous_webhook_secret_expires_at timestamptz NULL,
    encryption_key_id varchar(64) NOT NULL
        CHECK (length(btrim(encryption_key_id)) BETWEEN 1 AND 64),
    credential_version bigint NOT NULL DEFAULT 1
        CHECK (credential_version >= 1),
    status varchar(24) NOT NULL
        CHECK (status IN ('ACTIVE', 'DISABLED')),
    validation_status varchar(24) NOT NULL DEFAULT 'UNVERIFIED'
        CHECK (validation_status IN ('UNVERIFIED', 'VERIFIED', 'INVALID')),
    last_validated_at timestamptz NULL,
    last_validation_error varchar(255) NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_shipping_connections_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_shipping_connections_tenant_ref UNIQUE (tenant_id, connection_ref),
    CONSTRAINT chk_shipping_connections_prev_webhook
        CHECK (
            (
                previous_encrypted_webhook_secret IS NULL
                AND previous_webhook_secret_version IS NULL
                AND previous_webhook_secret_expires_at IS NULL
            )
            OR (
                previous_encrypted_webhook_secret IS NOT NULL
                AND previous_webhook_secret_version IS NOT NULL
                AND previous_webhook_secret_expires_at IS NOT NULL
            )
        ),
    CONSTRAINT chk_shipping_connections_timestamps CHECK (updated_at >= created_at)
);

-- Enforce at most one active merchant shipping connection per (tenant, provider, mode).
CREATE UNIQUE INDEX uk_shipping_connections_active_mode
    ON public.shipping_connections (tenant_id, provider, mode)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_shipping_connections_tenant_provider_mode
    ON public.shipping_connections (tenant_id, provider, mode, status, created_at DESC, id DESC);

ALTER TABLE public.shipping_connections ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shipping_connections FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shipping_connections
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.shipping_connections FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.shipping_connections TO app_runtime;

-- Narrow pre-tenant routing lookup for unauthenticated opaque shipping webhook URLs (/webhooks/shipping/{connectionRef}).
-- Exposes ONLY routing metadata (zero encrypted_credentials or encrypted_webhook_secret).
GRANT SELECT (id, tenant_id, connection_ref, provider, mode, status) ON TABLE public.shipping_connections TO rls_lookup_owner;

CREATE POLICY rls_lookup_shipping_connections_ref ON public.shipping_connections
    FOR SELECT
    TO rls_lookup_owner
    USING (true);

SET LOCAL ROLE rls_lookup_owner;

CREATE FUNCTION public.resolve_shipping_connection_by_ref(p_connection_ref text)
RETURNS TABLE (
    tenant_id uuid,
    tenant_status varchar(24),
    connection_id uuid,
    connection_ref varchar(64),
    provider varchar(32),
    mode varchar(16),
    connection_status varchar(24)
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT
        c.tenant_id AS tenant_id,
        t.status AS tenant_status,
        c.id AS connection_id,
        c.connection_ref AS connection_ref,
        c.provider AS provider,
        c.mode AS mode,
        c.status AS connection_status
    FROM public.shipping_connections c
    INNER JOIN public.tenants t ON t.id = c.tenant_id
    WHERE p_connection_ref IS NOT NULL
      AND length(btrim(p_connection_ref)) BETWEEN 8 AND 64
      AND c.connection_ref = btrim(p_connection_ref)
    LIMIT 1;
$$;

REVOKE ALL ON FUNCTION public.resolve_shipping_connection_by_ref(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_shipping_connection_by_ref(text) TO app_runtime;

RESET ROLE;
