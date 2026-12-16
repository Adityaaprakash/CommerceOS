-- Phase 7D.5: Notification log & outbox event PII redaction metadata, safe monotonic ACCEPTED
-- notification trigger relaxation, and replay blocking for insufficient/erased outbox payloads.
-- Forward-only migration executed strictly as migration_owner. V001..V058 remain unmodified.

ALTER TABLE public.notification_logs
    ADD COLUMN pii_redacted_at timestamptz NULL,
    ADD COLUMN pii_redaction_policy varchar(64) NULL,
    ADD CONSTRAINT chk_notification_logs_pii_redaction CHECK (
        (pii_redacted_at IS NULL AND pii_redaction_policy IS NULL)
        OR (
            pii_redacted_at IS NOT NULL
            AND pii_redaction_policy IS NOT NULL
            AND pii_redaction_policy IN (
                'NOTIFICATION_PII_30D_REDACTED',
                'NOTIFICATION_PRIVACY_ERASURE_REDACTED'
            )
        )
    );

CREATE INDEX idx_notification_logs_pii_redaction
    ON public.notification_logs (tenant_id, created_at ASC, id ASC)
    WHERE pii_redacted_at IS NULL;

-- Preserve immutability of ACCEPTED notification logs while allowing monotonic first-time
-- PII redaction (clearing recipient_hint and last_error_summary) without altering delivery state,
-- dedup_key, recipient_ref, template metadata, or provider acceptance references.
CREATE OR REPLACE FUNCTION public.protect_accepted_notification_log()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF OLD.status = 'ACCEPTED' THEN
        IF OLD.pii_redacted_at IS NULL
           AND NEW.pii_redacted_at IS NOT NULL
           AND NEW.pii_redaction_policy IS NOT NULL
           AND NEW.recipient_hint IS NULL
           AND NEW.last_error_summary IS NULL
           AND NEW.updated_at >= OLD.updated_at
           AND NEW.id = OLD.id
           AND NEW.tenant_id = OLD.tenant_id
           AND NEW.event_id = OLD.event_id
           AND NEW.source_outbox_id IS NOT DISTINCT FROM OLD.source_outbox_id
           AND NEW.event_type = OLD.event_type
           AND NEW.schema_version = OLD.schema_version
           AND NEW.channel = OLD.channel
           AND NEW.template_key = OLD.template_key
           AND NEW.template_version = OLD.template_version
           AND NEW.dedup_key = OLD.dedup_key
           AND NEW.recipient_ref = OLD.recipient_ref
           AND NEW.status = OLD.status
           AND NEW.attempt_count = OLD.attempt_count
           AND NEW.max_attempts = OLD.max_attempts
           AND NEW.claim_token IS NOT DISTINCT FROM OLD.claim_token
           AND NEW.claimed_by IS NOT DISTINCT FROM OLD.claimed_by
           AND NEW.lease_until IS NOT DISTINCT FROM OLD.lease_until
           AND NEW.next_attempt_at IS NOT DISTINCT FROM OLD.next_attempt_at
           AND NEW.provider_name IS NOT DISTINCT FROM OLD.provider_name
           AND NEW.provider_ref IS NOT DISTINCT FROM OLD.provider_ref
           AND NEW.provider_idempotency_key IS NOT DISTINCT FROM OLD.provider_idempotency_key
           AND NEW.outcome_certainty = OLD.outcome_certainty
           AND NEW.sent_from_address IS NOT DISTINCT FROM OLD.sent_from_address
           AND NEW.reply_to_domain IS NOT DISTINCT FROM OLD.reply_to_domain
           AND NEW.last_error_code IS NOT DISTINCT FROM OLD.last_error_code
           AND NEW.accepted_at IS NOT DISTINCT FROM OLD.accepted_at
           AND NEW.dead_lettered_at IS NOT DISTINCT FROM OLD.dead_lettered_at
           AND NEW.correlation_id IS NOT DISTINCT FROM OLD.correlation_id
           AND NEW.created_at = OLD.created_at THEN
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'Accepted notification log row (%) is immutable and cannot be modified', OLD.id;
    END IF;
    RETURN NEW;
END;
$$;

ALTER TABLE public.outbox_events
    ADD COLUMN pii_redacted_at timestamptz NULL,
    ADD COLUMN pii_redaction_policy varchar(64) NULL,
    ADD COLUMN replay_blocked_reason varchar(128) NULL,
    ADD CONSTRAINT chk_outbox_events_pii_redaction CHECK (
        (pii_redacted_at IS NULL AND pii_redaction_policy IS NULL AND replay_blocked_reason IS NULL)
        OR (
            pii_redacted_at IS NOT NULL
            AND pii_redaction_policy IS NOT NULL
            AND pii_redaction_policy IN (
                'OUTBOX_ALLOWLIST_30D_REDACTED',
                'OUTBOX_UNSUPPORTED_SCHEMA_REDACTED',
                'OUTBOX_PRIVACY_ERASURE_REDACTED'
            )
            AND (replay_blocked_reason IS NULL OR length(btrim(replay_blocked_reason)) BETWEEN 3 AND 128)
        )
    );

CREATE INDEX idx_outbox_events_pii_redaction
    ON public.outbox_events (tenant_id, created_at ASC, id ASC)
    WHERE pii_redacted_at IS NULL;
