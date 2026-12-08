-- CommerceOS Phase 6C.1: Durable Razorpay Webhook Inbox, Secret Rotation Grace Window,
-- and Narrow Pre-Tenant Connection Lookup Owned by rls_lookup_owner.
-- Forward-only migration executed strictly as migration_owner.

ALTER TABLE public.payment_connections
    ADD COLUMN webhook_secret_version bigint NOT NULL DEFAULT 1
        CHECK (webhook_secret_version >= 1),
    ADD COLUMN previous_encrypted_webhook_secret text NULL,
    ADD COLUMN previous_webhook_secret_version bigint NULL
        CHECK (previous_webhook_secret_version IS NULL OR previous_webhook_secret_version >= 1),
    ADD COLUMN previous_webhook_secret_expires_at timestamptz NULL,
    ADD CONSTRAINT chk_payment_connections_prev_webhook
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
        );

UPDATE public.payment_connections
SET webhook_secret_version = credential_version
WHERE encrypted_webhook_secret IS NOT NULL
  AND webhook_secret_version <> credential_version;

CREATE TABLE public.webhook_events (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    connection_id uuid NOT NULL,
    connection_ref varchar(64) NOT NULL
        CHECK (length(btrim(connection_ref)) BETWEEN 8 AND 64),
    provider varchar(32) NOT NULL
        CHECK (provider IN ('RAZORPAY')),
    mode varchar(16) NOT NULL
        CHECK (mode IN ('TEST', 'LIVE')),
    external_account_id varchar(128) NOT NULL
        CHECK (length(btrim(external_account_id)) BETWEEN 1 AND 128),
    provider_event_id varchar(128) NOT NULL
        CHECK (length(btrim(provider_event_id)) BETWEEN 1 AND 128),
    event_type varchar(64) NOT NULL
        CHECK (length(btrim(event_type)) BETWEEN 1 AND 64),
    provider_order_id varchar(128) NULL,
    provider_payment_id varchar(128) NULL,
    payload_hash char(64) NOT NULL
        CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    encrypted_payload text NULL,
    encryption_key_id varchar(64) NOT NULL
        CHECK (length(btrim(encryption_key_id)) BETWEEN 1 AND 64),
    signature_verified_version bigint NOT NULL
        CHECK (signature_verified_version >= 1),
    status varchar(24) NOT NULL
        CHECK (status IN ('RECEIVED', 'PROCESSING', 'PROCESSED', 'FAILED', 'IGNORED')),
    conflict_detected boolean NOT NULL DEFAULT false,
    conflict_count integer NOT NULL DEFAULT 0
        CHECK (conflict_count >= 0),
    attempts integer NOT NULL DEFAULT 0
        CHECK (attempts >= 0),
    max_attempts integer NOT NULL DEFAULT 8
        CHECK (max_attempts >= 1),
    next_retry_at timestamptz NULL,
    lease_owner varchar(64) NULL,
    lease_generation bigint NOT NULL DEFAULT 0
        CHECK (lease_generation >= 0),
    lease_until timestamptz NULL,
    received_at timestamptz NOT NULL,
    processed_at timestamptz NULL,
    last_error varchar(255) NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_webhook_events_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_webhook_events_dedup UNIQUE (tenant_id, provider, connection_id, provider_event_id),
    CONSTRAINT fk_webhook_events_tenant_connection
        FOREIGN KEY (tenant_id, connection_id)
        REFERENCES public.payment_connections(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_webhook_events_lease
        CHECK (
            (status = 'PROCESSING' AND lease_owner IS NOT NULL AND lease_until IS NOT NULL)
            OR (status <> 'PROCESSING')
        ),
    CONSTRAINT chk_webhook_events_timestamps
        CHECK (updated_at >= created_at)
);

CREATE INDEX idx_webhook_events_pending
    ON public.webhook_events (tenant_id, next_retry_at ASC, received_at ASC, id ASC)
    WHERE status = 'RECEIVED';

CREATE INDEX idx_webhook_events_stale_lease
    ON public.webhook_events (tenant_id, lease_until ASC, id ASC)
    WHERE status = 'PROCESSING';

CREATE INDEX idx_webhook_events_received
    ON public.webhook_events (tenant_id, received_at DESC, id DESC);

ALTER TABLE public.webhook_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.webhook_events FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.webhook_events
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.webhook_events FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.webhook_events TO app_runtime;

-- Narrow pre-tenant routing lookup for unauthenticated opaque webhook URLs (/webhooks/commerce-payments/{connectionRef}).
-- Exposes ONLY routing metadata (zero encrypted_credentials or encrypted_webhook_secret).
GRANT SELECT (id, status) ON TABLE public.tenants TO rls_lookup_owner;
GRANT SELECT (id, tenant_id, connection_ref, provider, mode, status) ON TABLE public.payment_connections TO rls_lookup_owner;

CREATE POLICY rls_lookup_payment_connections_ref ON public.payment_connections
    FOR SELECT
    TO rls_lookup_owner
    USING (true);

SET LOCAL ROLE rls_lookup_owner;

CREATE FUNCTION public.resolve_payment_connection_by_ref(p_connection_ref text)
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
    FROM public.payment_connections c
    INNER JOIN public.tenants t ON t.id = c.tenant_id
    WHERE p_connection_ref IS NOT NULL
      AND length(btrim(p_connection_ref)) BETWEEN 8 AND 64
      AND c.connection_ref = btrim(p_connection_ref)
    LIMIT 1;
$$;

REVOKE ALL ON FUNCTION public.resolve_payment_connection_by_ref(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_payment_connection_by_ref(text) TO app_runtime;

RESET ROLE;
