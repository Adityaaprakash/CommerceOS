-- CommerceOS Phase 10D.3: Isolated Global Platform Billing Webhook Inbox & Narrow Lookup
-- Forward-only migration executed strictly as migration_owner.
-- Completely isolated from merchant commerce public.webhook_events.
-- Global table (non-tenant FORCE RLS) matching public.platform_outbox_events / platform_audit_logs:
-- resolved_tenant_id is populated strictly after server-side lookup via
-- public.resolve_subscription_by_external_id (never from untrusted payload notes).

CREATE TABLE public.platform_webhook_events (
    id uuid PRIMARY KEY,
    provider varchar(32) NOT NULL
        CHECK (provider IN ('RAZORPAY')),
    environment varchar(16) NOT NULL
        CHECK (environment IN ('TEST', 'LIVE')),
    provider_event_id varchar(128) NOT NULL
        CHECK (length(btrim(provider_event_id)) BETWEEN 1 AND 128),
    event_type varchar(64) NOT NULL
        CHECK (length(btrim(event_type)) BETWEEN 1 AND 64),
    external_subscription_id varchar(128) NULL,
    provider_payment_id varchar(128) NULL,
    payload_hash char(64) NOT NULL
        CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    encrypted_payload text NULL,
    encryption_key_id varchar(64) NOT NULL
        CHECK (length(btrim(encryption_key_id)) BETWEEN 1 AND 64),
    status varchar(28) NOT NULL
        CHECK (status IN ('RECEIVED', 'PROCESSING', 'PROCESSED', 'FAILED', 'IGNORED', 'RECONCILIATION_REQUIRED')),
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
    resolved_tenant_id uuid NULL,
    resolved_subscription_id uuid NULL,
    received_at timestamptz NOT NULL,
    processed_at timestamptz NULL,
    last_error varchar(255) NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_platform_webhook_events_dedup UNIQUE (provider, environment, provider_event_id),
    CONSTRAINT chk_platform_webhook_events_lease
        CHECK (
            (status = 'PROCESSING' AND lease_owner IS NOT NULL AND lease_until IS NOT NULL)
            OR (status <> 'PROCESSING')
        ),
    CONSTRAINT chk_platform_webhook_events_timestamps
        CHECK (updated_at >= created_at)
);

CREATE INDEX idx_platform_webhook_events_pending
    ON public.platform_webhook_events (next_retry_at ASC, received_at ASC, id ASC)
    WHERE status = 'RECEIVED';

CREATE INDEX idx_platform_webhook_events_stale_lease
    ON public.platform_webhook_events (lease_until ASC, id ASC)
    WHERE status = 'PROCESSING';

CREATE INDEX idx_platform_webhook_events_ext_sub
    ON public.platform_webhook_events (provider, external_subscription_id, received_at DESC)
    WHERE external_subscription_id IS NOT NULL;

CREATE INDEX idx_platform_webhook_events_received
    ON public.platform_webhook_events (received_at DESC, id DESC);

REVOKE ALL ON TABLE public.platform_webhook_events FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.platform_webhook_events TO app_runtime;

-- Narrow pre-tenant routing lookup for authenticated platform billing webhooks.
-- Exposes ONLY subscription routing metadata (zero pricing secrets, notes, or credentials).
GRANT SELECT (id, tenant_id, provider, external_subscription_id, state, version)
    ON TABLE public.subscriptions TO rls_lookup_owner;

CREATE POLICY rls_lookup_subscriptions_ext_id ON public.subscriptions
    FOR SELECT
    TO rls_lookup_owner
    USING (true);

SET LOCAL ROLE rls_lookup_owner;

CREATE FUNCTION public.resolve_subscription_by_external_id(p_provider text, p_external_id text)
RETURNS TABLE (
    tenant_id uuid,
    tenant_status varchar(24),
    subscription_id uuid,
    state varchar(32),
    version bigint
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT
        s.tenant_id AS tenant_id,
        t.status AS tenant_status,
        s.id AS subscription_id,
        s.state AS state,
        s.version AS version
    FROM public.subscriptions s
    INNER JOIN public.tenants t ON t.id = s.tenant_id
    WHERE p_provider IS NOT NULL
      AND p_external_id IS NOT NULL
      AND length(btrim(p_external_id)) BETWEEN 1 AND 128
      AND s.provider = upper(btrim(p_provider))
      AND s.external_subscription_id = btrim(p_external_id)
    LIMIT 1;
$$;

REVOKE ALL ON FUNCTION public.resolve_subscription_by_external_id(text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_subscription_by_external_id(text, text) TO app_runtime;

RESET ROLE;
