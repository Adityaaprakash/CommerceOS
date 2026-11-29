-- CommerceOS Phase 1C Foundational Audit & Transactional Outbox Schema
-- Executed strictly by `migration_owner` after V001__foundation.sql.
-- Note: `audit_logs` and `outbox_events` carry `tenant_id NOT NULL` now; FK to `tenants(id)` and
-- PostgreSQL `FORCE ROW LEVEL SECURITY` policies are attached in Phase 2B when `tenants` is created.

CREATE TABLE public.audit_logs (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    actor_id varchar(128) NULL,
    actor_type varchar(32) NOT NULL
        CHECK (actor_type IN ('SHOPPER', 'MERCHANT_USER', 'PLATFORM_USER', 'SYSTEM', 'WEBHOOK')),
    support_grant_id uuid NULL,
    action varchar(128) NOT NULL,
    resource varchar(255) NOT NULL,
    result varchar(32) NOT NULL
        CHECK (result IN ('SUCCESS', 'FAILURE', 'DENIED')),
    safe_diff jsonb NOT NULL DEFAULT '{}'::jsonb,
    occurred_at timestamptz NOT NULL,
    correlation_id varchar(128) NULL,
    CONSTRAINT uk_audit_logs_tenant_id UNIQUE (tenant_id, id)
);

CREATE INDEX idx_audit_logs_tenant_occurred_at
    ON public.audit_logs (tenant_id, occurred_at DESC, id DESC);

CREATE TABLE public.platform_audit_logs (
    id uuid PRIMARY KEY,
    actor_id varchar(128) NULL,
    actor_type varchar(32) NOT NULL
        CHECK (actor_type IN ('MERCHANT_USER', 'PLATFORM_USER', 'SYSTEM', 'WEBHOOK', 'ANONYMOUS')),
    action varchar(128) NOT NULL,
    resource varchar(255) NOT NULL,
    target_tenant_id uuid NULL,
    result varchar(32) NOT NULL
        CHECK (result IN ('SUCCESS', 'FAILURE', 'DENIED')),
    safe_diff jsonb NOT NULL DEFAULT '{}'::jsonb,
    occurred_at timestamptz NOT NULL,
    correlation_id varchar(128) NULL
);

CREATE INDEX idx_platform_audit_logs_occurred_at
    ON public.platform_audit_logs (occurred_at DESC, id DESC);

CREATE TABLE public.outbox_events (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    event_id uuid NOT NULL,
    aggregate_type varchar(128) NOT NULL,
    aggregate_id varchar(128) NOT NULL,
    aggregate_version bigint NOT NULL DEFAULT 0 CHECK (aggregate_version >= 0),
    type varchar(128) NOT NULL,
    schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version >= 1),
    safe_payload jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamptz NOT NULL,
    available_at timestamptz NOT NULL,
    state varchar(24) NOT NULL
        CHECK (state IN ('PENDING', 'PROCESSING', 'FAILED', 'PUBLISHED', 'DEAD_LETTER')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    max_attempts integer NOT NULL DEFAULT 5 CHECK (max_attempts >= 1),
    claimed_by varchar(128) NULL,
    claim_token uuid NULL,
    lease_until timestamptz NULL,
    last_error_code varchar(64) NULL,
    last_error_summary varchar(500) NULL,
    published_at timestamptz NULL,
    dead_lettered_at timestamptz NULL,
    CONSTRAINT uk_outbox_events_tenant_event_id UNIQUE (tenant_id, event_id),
    CONSTRAINT uk_outbox_events_tenant_id UNIQUE (tenant_id, id)
);

CREATE INDEX idx_outbox_events_claimable
    ON public.outbox_events (available_at, id)
    WHERE state IN ('PENDING', 'FAILED');

CREATE INDEX idx_outbox_events_expired_lease
    ON public.outbox_events (lease_until, id)
    WHERE state = 'PROCESSING';

CREATE TABLE public.platform_outbox_events (
    id uuid PRIMARY KEY,
    event_id uuid NOT NULL,
    aggregate_type varchar(128) NOT NULL,
    aggregate_id varchar(128) NOT NULL,
    aggregate_version bigint NOT NULL DEFAULT 0 CHECK (aggregate_version >= 0),
    type varchar(128) NOT NULL,
    schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version >= 1),
    safe_payload jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamptz NOT NULL,
    available_at timestamptz NOT NULL,
    state varchar(24) NOT NULL
        CHECK (state IN ('PENDING', 'PROCESSING', 'FAILED', 'PUBLISHED', 'DEAD_LETTER')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    max_attempts integer NOT NULL DEFAULT 5 CHECK (max_attempts >= 1),
    claimed_by varchar(128) NULL,
    claim_token uuid NULL,
    lease_until timestamptz NULL,
    last_error_code varchar(64) NULL,
    last_error_summary varchar(500) NULL,
    published_at timestamptz NULL,
    dead_lettered_at timestamptz NULL,
    CONSTRAINT uk_platform_outbox_events_event_id UNIQUE (event_id)
);

CREATE INDEX idx_platform_outbox_events_claimable
    ON public.platform_outbox_events (available_at, id)
    WHERE state IN ('PENDING', 'FAILED');

CREATE INDEX idx_platform_outbox_events_expired_lease
    ON public.platform_outbox_events (lease_until, id)
    WHERE state = 'PROCESSING';

-- Strict runtime permissions (BR-DATA-02 / ADR-006):
-- Audit tables are append-only for app_runtime (SELECT, INSERT only — zero UPDATE/DELETE/TRUNCATE).
-- Outbox tables allow SELECT, INSERT, UPDATE for claim/retry/completion (zero DELETE/TRUNCATE at runtime).
REVOKE ALL ON TABLE public.audit_logs FROM PUBLIC;
REVOKE ALL ON TABLE public.platform_audit_logs FROM PUBLIC;
REVOKE ALL ON TABLE public.outbox_events FROM PUBLIC;
REVOKE ALL ON TABLE public.platform_outbox_events FROM PUBLIC;

GRANT SELECT, INSERT ON TABLE public.audit_logs TO app_runtime;
GRANT SELECT, INSERT ON TABLE public.platform_audit_logs TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.outbox_events TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.platform_outbox_events TO app_runtime;
