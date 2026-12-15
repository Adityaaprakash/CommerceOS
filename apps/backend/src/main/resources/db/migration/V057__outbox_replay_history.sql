-- Phase 7D.3: Dead-letter replay audit history, replay metadata, and narrow rls_lookup_owner resolvers.

ALTER TABLE public.outbox_events
    ADD COLUMN replay_count integer NOT NULL DEFAULT 0 CHECK (replay_count >= 0),
    ADD COLUMN last_replayed_at timestamptz NULL,
    ADD COLUMN last_replayed_by varchar(128) NULL,
    ADD COLUMN replay_target_consumer varchar(64) NULL,
    ADD COLUMN last_replay_reason varchar(500) NULL;

CREATE TABLE public.outbox_replay_history (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    outbox_event_id uuid NOT NULL,
    notification_log_id uuid NULL,
    target_consumer varchar(64) NOT NULL
        CHECK (target_consumer IN ('NOTIFICATION', 'ALL')),
    actor_id varchar(128) NOT NULL,
    reason varchar(500) NOT NULL,
    ticket_ref varchar(64) NULL,
    prior_state varchar(24) NOT NULL,
    prior_attempts integer NOT NULL CHECK (prior_attempts >= 0),
    prior_error_code varchar(64) NULL,
    prior_error_summary varchar(500) NULL,
    scheduled_state varchar(24) NOT NULL
        CHECK (scheduled_state IN ('PENDING')),
    correlation_id varchar(128) NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT fk_outbox_replay_history_outbox
        FOREIGN KEY (tenant_id, outbox_event_id)
        REFERENCES public.outbox_events(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_outbox_replay_history_notif
        FOREIGN KEY (tenant_id, notification_log_id)
        REFERENCES public.notification_logs(tenant_id, id)
        ON DELETE RESTRICT
);

CREATE INDEX idx_outbox_replay_history_tenant_outbox
    ON public.outbox_replay_history (tenant_id, outbox_event_id, created_at DESC, id DESC);

ALTER TABLE public.outbox_replay_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.outbox_replay_history FORCE ROW LEVEL SECURITY;

CREATE POLICY outbox_replay_history_tenant_isolation
    ON public.outbox_replay_history
    USING (tenant_id = current_setting('app.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true)::uuid);

REVOKE ALL ON TABLE public.outbox_replay_history FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.outbox_replay_history TO app_runtime;

-- Narrow read-only column grant & SECURITY DEFINER lookup for authoritative platform replay target resolution.
-- Deliberately excludes safe_payload so raw payloads/metadata cannot be bypassed outside tenant FORCE RLS context.
GRANT SELECT (
    id, tenant_id, event_id, aggregate_type, aggregate_id, type, schema_version,
    state, attempts, max_attempts, last_error_code, dead_lettered_at, created_at,
    replay_count, last_replayed_at
) ON TABLE public.outbox_events TO rls_lookup_owner;

CREATE POLICY outbox_rls_lookup_select ON public.outbox_events
    FOR SELECT
    TO rls_lookup_owner
    USING (true);

SET LOCAL ROLE rls_lookup_owner;

CREATE FUNCTION public.resolve_outbox_event_target(p_outbox_id uuid)
RETURNS TABLE (
    id uuid,
    tenant_id uuid,
    event_id uuid,
    aggregate_type varchar(128),
    aggregate_id varchar(128),
    event_type varchar(128),
    schema_version integer,
    state varchar(24),
    attempts integer,
    max_attempts integer,
    last_error_code varchar(64),
    dead_lettered_at timestamptz,
    created_at timestamptz,
    replay_count integer,
    last_replayed_at timestamptz
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT
        e.id,
        e.tenant_id,
        e.event_id,
        e.aggregate_type,
        e.aggregate_id,
        e.type AS event_type,
        e.schema_version,
        e.state,
        e.attempts,
        e.max_attempts,
        e.last_error_code,
        e.dead_lettered_at,
        e.created_at,
        e.replay_count,
        e.last_replayed_at
    FROM public.outbox_events e
    WHERE p_outbox_id IS NOT NULL
      AND e.id = p_outbox_id
    LIMIT 1;
$$;

CREATE FUNCTION public.list_platform_outbox_operations(
    p_state varchar(24),
    p_tenant_id uuid,
    p_limit integer
)
RETURNS TABLE (
    id uuid,
    tenant_id uuid,
    event_id uuid,
    aggregate_type varchar(128),
    aggregate_id varchar(128),
    event_type varchar(128),
    schema_version integer,
    state varchar(24),
    attempts integer,
    max_attempts integer,
    last_error_code varchar(64),
    dead_lettered_at timestamptz,
    created_at timestamptz,
    replay_count integer,
    last_replayed_at timestamptz
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT
        e.id,
        e.tenant_id,
        e.event_id,
        e.aggregate_type,
        e.aggregate_id,
        e.type AS event_type,
        e.schema_version,
        e.state,
        e.attempts,
        e.max_attempts,
        e.last_error_code,
        e.dead_lettered_at,
        e.created_at,
        e.replay_count,
        e.last_replayed_at
    FROM public.outbox_events e
    WHERE (p_state IS NULL OR e.state = p_state)
      AND (p_tenant_id IS NULL OR e.tenant_id = p_tenant_id)
    ORDER BY e.created_at DESC, e.id DESC
    LIMIT LEAST(GREATEST(COALESCE(p_limit, 50), 1), 100);
$$;

REVOKE ALL ON FUNCTION public.resolve_outbox_event_target(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_outbox_event_target(uuid) TO app_runtime;

REVOKE ALL ON FUNCTION public.list_platform_outbox_operations(varchar, uuid, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_platform_outbox_operations(varchar, uuid, integer) TO app_runtime;

RESET ROLE;
