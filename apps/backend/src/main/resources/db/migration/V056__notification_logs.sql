-- Phase 7D.1/7D.2: Tenant-scoped transactional notification ledger & deduplication log.
-- PII minimization: recipient_ref stores HMAC-SHA256 / non-PII actor token; no plaintext email or rendered bodies stored.

CREATE TABLE public.notification_logs (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    event_id uuid NOT NULL,
    source_outbox_id uuid NULL,
    event_type varchar(128) NOT NULL,
    schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version >= 1),
    channel varchar(32) NOT NULL CHECK (channel IN ('EMAIL')),
    template_key varchar(120) NOT NULL,
    template_version integer NOT NULL DEFAULT 1 CHECK (template_version >= 1),
    dedup_key varchar(200) NOT NULL,
    recipient_ref varchar(160) NOT NULL,
    recipient_hint varchar(128) NULL,
    status varchar(24) NOT NULL
        CHECK (status IN (
            'PENDING',
            'PROCESSING',
            'RETRY_PENDING',
            'AMBIGUOUS',
            'ACCEPTED',
            'DEV_NOOP',
            'FAILED',
            'DEAD_LETTER',
            'SKIPPED'
        )),
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    max_attempts integer NOT NULL DEFAULT 5 CHECK (max_attempts >= 1),
    claim_token uuid NULL,
    claimed_by varchar(128) NULL,
    lease_until timestamptz NULL,
    next_attempt_at timestamptz NULL,
    provider_name varchar(64) NULL,
    provider_ref varchar(160) NULL,
    provider_idempotency_key varchar(160) NULL,
    outcome_certainty varchar(32) NOT NULL DEFAULT 'NONE'
        CHECK (outcome_certainty IN ('NONE', 'KNOWN_NOT_ACCEPTED', 'AMBIGUOUS', 'CONFIRMED_ACCEPTED')),
    sent_from_address varchar(320) NULL,
    reply_to_domain varchar(255) NULL,
    last_error_code varchar(64) NULL,
    last_error_summary varchar(500) NULL,
    accepted_at timestamptz NULL,
    dead_lettered_at timestamptz NULL,
    correlation_id varchar(128) NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_notification_logs_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_notification_logs_tenant_dedup UNIQUE (tenant_id, dedup_key),
    CONSTRAINT uk_notification_logs_tenant_event_ch_rcpt UNIQUE (tenant_id, event_id, channel, recipient_ref),
    CONSTRAINT fk_notification_logs_outbox
        FOREIGN KEY (tenant_id, source_outbox_id)
        REFERENCES public.outbox_events(tenant_id, id)
        ON DELETE RESTRICT
);

CREATE INDEX idx_notification_logs_tenant_created
    ON public.notification_logs (tenant_id, created_at DESC, id DESC);

CREATE INDEX idx_notification_logs_tenant_status
    ON public.notification_logs (tenant_id, status, next_attempt_at, id);

CREATE INDEX idx_notification_logs_source_outbox
    ON public.notification_logs (tenant_id, source_outbox_id)
    WHERE source_outbox_id IS NOT NULL;

CREATE OR REPLACE FUNCTION public.protect_accepted_notification_log()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF OLD.status = 'ACCEPTED' THEN
        RAISE EXCEPTION 'Accepted notification log row (%) is immutable and cannot be modified', OLD.id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_protect_accepted_notification_log
    BEFORE UPDATE ON public.notification_logs
    FOR EACH ROW
    EXECUTE FUNCTION public.protect_accepted_notification_log();

ALTER TABLE public.notification_logs ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.notification_logs FORCE ROW LEVEL SECURITY;

CREATE POLICY notification_logs_tenant_isolation
    ON public.notification_logs
    USING (tenant_id = current_setting('app.tenant_id', true)::uuid)
    WITH CHECK (tenant_id = current_setting('app.tenant_id', true)::uuid);

REVOKE ALL ON TABLE public.notification_logs FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.notification_logs TO app_runtime;
