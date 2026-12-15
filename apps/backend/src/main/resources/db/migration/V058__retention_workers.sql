-- Phase 7D.4: Bounded session, idempotency, and webhook retention workers with
-- narrow rls_lookup_owner SECURITY DEFINER purge routines and webhook redaction metadata.
-- Forward-only migration executed strictly as migration_owner. V001..V057 remain unmodified.

ALTER TABLE public.webhook_events
    ADD COLUMN payload_redacted_at timestamptz NULL,
    ADD COLUMN payload_redaction_policy varchar(64) NULL,
    ADD CONSTRAINT chk_webhook_events_redaction
        CHECK (
            (payload_redacted_at IS NULL AND payload_redaction_policy IS NULL)
            OR (
                payload_redacted_at IS NOT NULL
                AND payload_redaction_policy IS NOT NULL
                AND length(btrim(payload_redaction_policy)) BETWEEN 3 AND 64
                AND encrypted_payload IS NULL
            )
        );

CREATE INDEX idx_webhook_events_redaction_due
    ON public.webhook_events (tenant_id, received_at ASC, id ASC)
    WHERE payload_redacted_at IS NULL AND encrypted_payload IS NOT NULL AND status IN ('PROCESSED', 'IGNORED');

ALTER TABLE public.shipping_webhook_events
    ADD COLUMN payload_redacted_at timestamptz NULL,
    ADD COLUMN payload_redaction_policy varchar(64) NULL,
    ADD CONSTRAINT chk_ship_webhook_events_redaction
        CHECK (
            (payload_redacted_at IS NULL AND payload_redaction_policy IS NULL)
            OR (
                payload_redacted_at IS NOT NULL
                AND payload_redaction_policy IS NOT NULL
                AND length(btrim(payload_redaction_policy)) BETWEEN 3 AND 64
                AND encrypted_payload IS NULL
            )
        );

CREATE INDEX idx_ship_webhook_events_redaction_due
    ON public.shipping_webhook_events (tenant_id, received_at ASC, id ASC)
    WHERE payload_redacted_at IS NULL AND encrypted_payload IS NOT NULL AND status IN ('PROCESSED', 'IGNORED');

CREATE INDEX idx_merchant_sessions_retention
    ON public.merchant_sessions (absolute_expires_at ASC, id ASC);

CREATE INDEX idx_platform_sessions_retention
    ON public.platform_sessions (absolute_expires_at ASC, id ASC);

CREATE INDEX idx_shopper_sessions_retention
    ON public.shopper_sessions (tenant_id, absolute_expires_at ASC, id ASC);

CREATE INDEX idx_merchant_verif_tokens_retention
    ON public.merchant_verification_tokens (expires_at ASC, id ASC);

CREATE INDEX idx_shopper_verif_tokens_retention
    ON public.shopper_verification_tokens (tenant_id, expires_at ASC, id ASC);

-- Narrow maintenance privileges strictly on retention purge targets & unresolved-operation reads.
GRANT SELECT, UPDATE, DELETE ON TABLE
    public.merchant_sessions,
    public.platform_sessions,
    public.shopper_sessions,
    public.merchant_verification_tokens,
    public.shopper_verification_tokens,
    public.idempotency_records,
    public.platform_idempotency_records
TO rls_lookup_owner;

GRANT SELECT ON TABLE
    public.tenants,
    public.orders,
    public.payment_attempts,
    public.cod_collections,
    public.shipments,
    public.shipping_provider_operations,
    public.refunds,
    public.cancellation_requests,
    public.return_requests,
    public.exchanges
TO rls_lookup_owner;

SET LOCAL ROLE rls_lookup_owner;

CREATE FUNCTION public.purge_expired_merchant_sessions(
    p_now timestamptz,
    p_cutoff timestamptz,
    p_batch_size integer
)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_deleted integer := 0;
BEGIN
    IF p_now IS NULL OR p_cutoff IS NULL OR p_cutoff >= p_now THEN
        RAISE EXCEPTION 'INVALID_RETENTION_WINDOW';
    END IF;
    IF p_batch_size IS NULL OR p_batch_size < 1 OR p_batch_size > 500 THEN
        RAISE EXCEPTION 'INVALID_BATCH_SIZE';
    END IF;

    WITH candidates AS (
        SELECT s.id
        FROM public.merchant_sessions s
        WHERE (
            (s.revoked_at IS NOT NULL AND s.revoked_at < p_cutoff AND s.updated_at < p_cutoff)
            OR (
                s.revoked_at IS NULL
                AND s.expires_at < p_cutoff
                AND s.absolute_expires_at < p_cutoff
                AND s.last_seen_at < p_cutoff
            )
        )
        AND NOT EXISTS (
            SELECT 1
            FROM public.merchant_sessions f
            WHERE f.rotation_family = s.rotation_family
              AND f.revoked_at IS NULL
              AND f.expires_at > p_now
              AND f.absolute_expires_at > p_now
        )
        ORDER BY s.created_at ASC, s.id ASC
        LIMIT p_batch_size
        FOR UPDATE OF s SKIP LOCKED
    )
    DELETE FROM public.merchant_sessions target
    USING candidates c
    WHERE target.id = c.id
      AND (
          (target.revoked_at IS NOT NULL AND target.revoked_at < p_cutoff AND target.updated_at < p_cutoff)
          OR (
              target.revoked_at IS NULL
              AND target.expires_at < p_cutoff
              AND target.absolute_expires_at < p_cutoff
              AND target.last_seen_at < p_cutoff
          )
      );

    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    RETURN v_deleted;
END;
$$;

CREATE FUNCTION public.purge_expired_platform_sessions(
    p_now timestamptz,
    p_cutoff timestamptz,
    p_batch_size integer
)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_deleted integer := 0;
BEGIN
    IF p_now IS NULL OR p_cutoff IS NULL OR p_cutoff >= p_now THEN
        RAISE EXCEPTION 'INVALID_RETENTION_WINDOW';
    END IF;
    IF p_batch_size IS NULL OR p_batch_size < 1 OR p_batch_size > 500 THEN
        RAISE EXCEPTION 'INVALID_BATCH_SIZE';
    END IF;

    WITH candidates AS (
        SELECT s.id
        FROM public.platform_sessions s
        WHERE (
            (s.revoked_at IS NOT NULL AND s.revoked_at < p_cutoff AND s.updated_at < p_cutoff)
            OR (
                s.revoked_at IS NULL
                AND s.expires_at < p_cutoff
                AND s.absolute_expires_at < p_cutoff
                AND s.last_seen_at < p_cutoff
            )
        )
        AND NOT EXISTS (
            SELECT 1
            FROM public.platform_sessions f
            WHERE f.rotation_family = s.rotation_family
              AND f.revoked_at IS NULL
              AND f.expires_at > p_now
              AND f.absolute_expires_at > p_now
        )
        ORDER BY s.created_at ASC, s.id ASC
        LIMIT p_batch_size
        FOR UPDATE OF s SKIP LOCKED
    )
    DELETE FROM public.platform_sessions target
    USING candidates c
    WHERE target.id = c.id
      AND (
          (target.revoked_at IS NOT NULL AND target.revoked_at < p_cutoff AND target.updated_at < p_cutoff)
          OR (
              target.revoked_at IS NULL
              AND target.expires_at < p_cutoff
              AND target.absolute_expires_at < p_cutoff
              AND target.last_seen_at < p_cutoff
          )
      );

    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    RETURN v_deleted;
END;
$$;

CREATE FUNCTION public.purge_expired_shopper_sessions(
    p_tenant_id uuid,
    p_now timestamptz,
    p_cutoff timestamptz,
    p_batch_size integer
)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_deleted integer := 0;
BEGIN
    IF p_tenant_id IS NULL
       OR NULLIF(pg_catalog.current_setting('app.tenant_id', true), '')::uuid IS DISTINCT FROM p_tenant_id THEN
        RAISE EXCEPTION 'TENANT_CONTEXT_REQUIRED';
    END IF;
    IF p_now IS NULL OR p_cutoff IS NULL OR p_cutoff >= p_now THEN
        RAISE EXCEPTION 'INVALID_RETENTION_WINDOW';
    END IF;
    IF p_batch_size IS NULL OR p_batch_size < 1 OR p_batch_size > 500 THEN
        RAISE EXCEPTION 'INVALID_BATCH_SIZE';
    END IF;

    WITH candidates AS (
        SELECT s.id
        FROM public.shopper_sessions s
        WHERE s.tenant_id = p_tenant_id
          AND (
              (s.revoked_at IS NOT NULL AND s.revoked_at < p_cutoff AND s.updated_at < p_cutoff)
              OR (
                  s.revoked_at IS NULL
                  AND s.expires_at < p_cutoff
                  AND s.absolute_expires_at < p_cutoff
                  AND s.last_seen_at < p_cutoff
              )
          )
          AND NOT EXISTS (
              SELECT 1
              FROM public.shopper_sessions f
              WHERE f.tenant_id = s.tenant_id
                AND f.rotation_family = s.rotation_family
                AND f.revoked_at IS NULL
                AND f.expires_at > p_now
                AND f.absolute_expires_at > p_now
          )
        ORDER BY s.created_at ASC, s.id ASC
        LIMIT p_batch_size
        FOR UPDATE OF s SKIP LOCKED
    )
    DELETE FROM public.shopper_sessions target
    USING candidates c
    WHERE target.tenant_id = p_tenant_id
      AND target.id = c.id
      AND (
          (target.revoked_at IS NOT NULL AND target.revoked_at < p_cutoff AND target.updated_at < p_cutoff)
          OR (
              target.revoked_at IS NULL
              AND target.expires_at < p_cutoff
              AND target.absolute_expires_at < p_cutoff
              AND target.last_seen_at < p_cutoff
          )
      );

    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    RETURN v_deleted;
END;
$$;

CREATE FUNCTION public.purge_expired_merchant_verification_tokens(
    p_cutoff timestamptz,
    p_batch_size integer
)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_deleted integer := 0;
BEGIN
    IF p_cutoff IS NULL THEN
        RAISE EXCEPTION 'INVALID_RETENTION_WINDOW';
    END IF;
    IF p_batch_size IS NULL OR p_batch_size < 1 OR p_batch_size > 500 THEN
        RAISE EXCEPTION 'INVALID_BATCH_SIZE';
    END IF;

    WITH candidates AS (
        SELECT t.id
        FROM public.merchant_verification_tokens t
        WHERE t.created_at < p_cutoff
          AND (
              (t.revoked_at IS NOT NULL AND t.revoked_at < p_cutoff)
              OR (t.consumed_at IS NOT NULL AND t.consumed_at < p_cutoff)
              OR (t.expires_at < p_cutoff)
          )
        ORDER BY t.created_at ASC, t.id ASC
        LIMIT p_batch_size
        FOR UPDATE OF t SKIP LOCKED
    )
    DELETE FROM public.merchant_verification_tokens target
    USING candidates c
    WHERE target.id = c.id;

    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    RETURN v_deleted;
END;
$$;

CREATE FUNCTION public.purge_expired_shopper_verification_tokens(
    p_tenant_id uuid,
    p_cutoff timestamptz,
    p_batch_size integer
)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_deleted integer := 0;
BEGIN
    IF p_tenant_id IS NULL
       OR NULLIF(pg_catalog.current_setting('app.tenant_id', true), '')::uuid IS DISTINCT FROM p_tenant_id THEN
        RAISE EXCEPTION 'TENANT_CONTEXT_REQUIRED';
    END IF;
    IF p_cutoff IS NULL THEN
        RAISE EXCEPTION 'INVALID_RETENTION_WINDOW';
    END IF;
    IF p_batch_size IS NULL OR p_batch_size < 1 OR p_batch_size > 500 THEN
        RAISE EXCEPTION 'INVALID_BATCH_SIZE';
    END IF;

    WITH candidates AS (
        SELECT t.id
        FROM public.shopper_verification_tokens t
        WHERE t.tenant_id = p_tenant_id
          AND t.created_at < p_cutoff
          AND (
              (t.revoked_at IS NOT NULL AND t.revoked_at < p_cutoff)
              OR (t.consumed_at IS NOT NULL AND t.consumed_at < p_cutoff)
              OR (t.expires_at < p_cutoff)
          )
        ORDER BY t.created_at ASC, t.id ASC
        LIMIT p_batch_size
        FOR UPDATE OF t SKIP LOCKED
    )
    DELETE FROM public.shopper_verification_tokens target
    USING candidates c
    WHERE target.tenant_id = p_tenant_id
      AND target.id = c.id;

    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    RETURN v_deleted;
END;
$$;

CREATE FUNCTION public.purge_expired_platform_idempotency_records(
    p_now timestamptz,
    p_cutoff timestamptz,
    p_batch_size integer
)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_deleted integer := 0;
BEGIN
    IF p_now IS NULL OR p_cutoff IS NULL OR p_cutoff >= p_now THEN
        RAISE EXCEPTION 'INVALID_RETENTION_WINDOW';
    END IF;
    IF p_batch_size IS NULL OR p_batch_size < 1 OR p_batch_size > 500 THEN
        RAISE EXCEPTION 'INVALID_BATCH_SIZE';
    END IF;

    WITH candidates AS (
        SELECT p.id
        FROM public.platform_idempotency_records p
        WHERE p.response_state <> 'IN_PROGRESS'
          AND p.expires_at <= p_now
          AND p.created_at < p_cutoff
          AND (
              p.resource_id IS NULL
              OR NOT EXISTS (
                  SELECT 1 FROM public.tenants t
                  WHERE t.id = p.resource_id AND t.status = 'PROVISIONING'
              )
          )
        ORDER BY p.created_at ASC, p.id ASC
        LIMIT p_batch_size
        FOR UPDATE OF p SKIP LOCKED
    )
    DELETE FROM public.platform_idempotency_records target
    USING candidates c
    WHERE target.id = c.id
      AND target.response_state <> 'IN_PROGRESS'
      AND target.expires_at <= p_now
      AND target.created_at < p_cutoff;

    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    RETURN v_deleted;
END;
$$;

CREATE FUNCTION public.purge_expired_tenant_idempotency_records(
    p_tenant_id uuid,
    p_now timestamptz,
    p_cutoff timestamptz,
    p_batch_size integer
)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    v_deleted integer := 0;
BEGIN
    IF p_tenant_id IS NULL
       OR NULLIF(pg_catalog.current_setting('app.tenant_id', true), '')::uuid IS DISTINCT FROM p_tenant_id THEN
        RAISE EXCEPTION 'TENANT_CONTEXT_REQUIRED';
    END IF;
    IF p_now IS NULL OR p_cutoff IS NULL OR p_cutoff >= p_now THEN
        RAISE EXCEPTION 'INVALID_RETENTION_WINDOW';
    END IF;
    IF p_batch_size IS NULL OR p_batch_size < 1 OR p_batch_size > 500 THEN
        RAISE EXCEPTION 'INVALID_BATCH_SIZE';
    END IF;

    WITH candidates AS (
        SELECT r.id
        FROM public.idempotency_records r
        WHERE r.tenant_id = p_tenant_id
          AND r.response_state IN ('COMPLETED', 'FAILED')
          AND r.expires_at <= p_now
          AND r.created_at < p_cutoff
          AND r.updated_at < p_cutoff
          AND (
              r.resource_id IS NULL
              OR (
                  NOT EXISTS (
                      SELECT 1 FROM public.orders o
                      WHERE o.tenant_id = r.tenant_id AND o.id = r.resource_id
                        AND (o.status = 'PENDING_PAYMENT' OR o.exception_flag = true)
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM public.payment_attempts pa
                      WHERE pa.tenant_id = r.tenant_id
                        AND (pa.id = r.resource_id OR pa.order_id = r.resource_id)
                        AND (
                            pa.state IN ('CREATED', 'INITIATING', 'PENDING', 'AUTHORIZED')
                            OR pa.outcome_uncertainty <> 'NONE'
                        )
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM public.cod_collections cc
                      WHERE cc.tenant_id = r.tenant_id
                        AND (cc.id = r.resource_id OR cc.order_id = r.resource_id)
                        AND cc.status = 'DUE'
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM public.refunds rf
                      WHERE rf.tenant_id = r.tenant_id
                        AND (rf.id = r.resource_id OR rf.order_id = r.resource_id)
                        AND (
                            rf.status IN ('REQUESTED', 'SUBMITTED')
                            OR rf.execution_stage IN (
                                'PENDING_CLAIM',
                                'IN_PROGRESS',
                                'PROVIDER_PENDING',
                                'RECONCILIATION_REQUIRED',
                                'MANUAL_REVIEW_REQUIRED'
                            )
                            OR rf.outcome_uncertainty <> 'NONE'
                        )
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM public.shipments sh
                      WHERE sh.tenant_id = r.tenant_id AND sh.id = r.resource_id
                        AND sh.state IN ('DRAFT', 'PACKED', 'DELIVERY_EXCEPTION', 'RTO')
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM public.shipping_provider_operations spo
                      WHERE spo.tenant_id = r.tenant_id AND spo.shipment_id = r.resource_id
                        AND spo.state IN ('INITIATING', 'TIMEOUT_AMBIGUOUS')
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM public.cancellation_requests cr
                      WHERE cr.tenant_id = r.tenant_id AND cr.id = r.resource_id
                        AND cr.status IN ('AUTO_APPROVED', 'PENDING_REVIEW', 'APPROVED', 'RECOVERY_REQUIRED')
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM public.return_requests rr
                      WHERE rr.tenant_id = r.tenant_id AND rr.id = r.resource_id
                        AND rr.status IN (
                            'REQUESTED', 'APPROVED', 'IN_TRANSIT', 'RECEIVED', 'INSPECTED', 'RESOLUTION_PENDING'
                        )
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM public.exchanges ex
                      WHERE ex.tenant_id = r.tenant_id AND ex.id = r.resource_id
                        AND ex.status IN ('REQUESTED', 'RESERVED', 'REPLACEMENT_CREATED')
                  )
              )
          )
        ORDER BY r.created_at ASC, r.id ASC
        LIMIT p_batch_size
        FOR UPDATE OF r SKIP LOCKED
    )
    DELETE FROM public.idempotency_records target
    USING candidates c
    WHERE target.tenant_id = p_tenant_id
      AND target.id = c.id
      AND target.response_state IN ('COMPLETED', 'FAILED')
      AND target.expires_at <= p_now
      AND target.created_at < p_cutoff
      AND target.updated_at < p_cutoff;

    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    RETURN v_deleted;
END;
$$;

REVOKE ALL ON FUNCTION public.purge_expired_merchant_sessions(timestamptz, timestamptz, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.purge_expired_merchant_sessions(timestamptz, timestamptz, integer) TO app_runtime;

REVOKE ALL ON FUNCTION public.purge_expired_platform_sessions(timestamptz, timestamptz, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.purge_expired_platform_sessions(timestamptz, timestamptz, integer) TO app_runtime;

REVOKE ALL ON FUNCTION public.purge_expired_shopper_sessions(uuid, timestamptz, timestamptz, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.purge_expired_shopper_sessions(uuid, timestamptz, timestamptz, integer) TO app_runtime;

REVOKE ALL ON FUNCTION public.purge_expired_merchant_verification_tokens(timestamptz, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.purge_expired_merchant_verification_tokens(timestamptz, integer) TO app_runtime;

REVOKE ALL ON FUNCTION public.purge_expired_shopper_verification_tokens(uuid, timestamptz, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.purge_expired_shopper_verification_tokens(uuid, timestamptz, integer) TO app_runtime;

REVOKE ALL ON FUNCTION public.purge_expired_platform_idempotency_records(timestamptz, timestamptz, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.purge_expired_platform_idempotency_records(timestamptz, timestamptz, integer) TO app_runtime;

REVOKE ALL ON FUNCTION public.purge_expired_tenant_idempotency_records(uuid, timestamptz, timestamptz, integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.purge_expired_tenant_idempotency_records(uuid, timestamptz, timestamptz, integer) TO app_runtime;

RESET ROLE;
