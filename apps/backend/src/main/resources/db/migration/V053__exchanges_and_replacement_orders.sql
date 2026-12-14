-- Phase 7C.3: Equal-price exchanges, return resolution transitions, and linked zero-total replacement orders.

DO $$
DECLARE
    return_status_constraint text;
    obligation_status_constraint text;
BEGIN
    SELECT conname INTO return_status_constraint
    FROM pg_constraint
    WHERE conrelid = 'public.return_requests'::regclass
      AND contype = 'c'
      AND conname <> 'chk_return_requests_review'
      AND pg_get_constraintdef(oid) LIKE '%RESOLUTION_PENDING%'
      AND pg_get_constraintdef(oid) LIKE '%WITHDRAWN%';

    IF return_status_constraint IS NULL THEN
        RAISE EXCEPTION 'Expected status check constraint was not found on public.return_requests';
    END IF;
    EXECUTE format('ALTER TABLE public.return_requests DROP CONSTRAINT %I', return_status_constraint);
    EXECUTE 'ALTER TABLE public.return_requests DROP CONSTRAINT chk_return_requests_review';

    SELECT conname INTO obligation_status_constraint
    FROM pg_constraint
    WHERE conrelid = 'public.return_resolution_obligations'::regclass
      AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%PENDING%';

    IF obligation_status_constraint IS NULL THEN
        RAISE EXCEPTION 'Expected status check constraint was not found on public.return_resolution_obligations';
    END IF;
    EXECUTE format(
        'ALTER TABLE public.return_resolution_obligations DROP CONSTRAINT %I',
        obligation_status_constraint);
END $$;

ALTER TABLE public.return_requests
    ADD CONSTRAINT chk_return_requests_status CHECK (status IN (
        'REQUESTED',
        'APPROVED',
        'REJECTED',
        'IN_TRANSIT',
        'RECEIVED',
        'INSPECTED',
        'RESOLUTION_PENDING',
        'WITHDRAWN',
        'RESOLVED'
    )),
    ADD CONSTRAINT chk_return_requests_review CHECK (
        (status = 'REQUESTED' AND reviewed_at IS NULL AND reviewed_by IS NULL)
        OR (status IN ('APPROVED', 'REJECTED', 'IN_TRANSIT', 'RECEIVED', 'INSPECTED', 'RESOLUTION_PENDING', 'RESOLVED')
            AND reviewed_at IS NOT NULL AND reviewed_by IS NOT NULL)
        OR (status = 'WITHDRAWN')
    );

ALTER TABLE public.return_resolution_obligations
    ADD COLUMN resolved_reference_id uuid NULL,
    ADD COLUMN resolved_at timestamptz NULL,
    ADD CONSTRAINT chk_return_resolution_obligations_status CHECK (status IN (
        'PENDING',
        'EXCHANGE_CREATED',
        'REFUND_FALLBACK_PENDING',
        'REFUND_RESERVED',
        'RESOLVED',
        'CANCELLED'
    ));

CREATE TABLE public.exchanges (
    id uuid NOT NULL,
    tenant_id uuid NOT NULL,
    return_request_id uuid NOT NULL,
    return_item_id uuid NOT NULL,
    return_resolution_obligation_id uuid NOT NULL,
    original_order_id uuid NOT NULL,
    original_order_item_id uuid NOT NULL,
    replacement_order_id uuid NULL,
    source_variant_id uuid NOT NULL,
    target_variant_id uuid NOT NULL,
    quantity integer NOT NULL CHECK (quantity > 0),
    status varchar(48) NOT NULL CHECK (status IN (
        'REQUESTED',
        'RESERVED',
        'REPLACEMENT_CREATED',
        'STOCK_UNAVAILABLE_REFUND_FALLBACK',
        'COMPLETED',
        'CANCELLED'
    )),
    operation_key varchar(128) NOT NULL CHECK (length(btrim(operation_key)) BETWEEN 1 AND 128),
    request_hash char(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    fallback_reason varchar(255) NULL,
    requested_by varchar(128) NOT NULL CHECK (length(btrim(requested_by)) BETWEEN 1 AND 128),
    requested_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    resolved_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT pk_exchanges PRIMARY KEY (id),
    CONSTRAINT uk_exchanges_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_exchanges_tenant_op_key UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_exchanges_tenant FOREIGN KEY (tenant_id)
        REFERENCES public.tenants(id) ON DELETE RESTRICT,
    CONSTRAINT fk_exchanges_return_request FOREIGN KEY (tenant_id, return_request_id, original_order_id)
        REFERENCES public.return_requests(tenant_id, id, order_id) ON DELETE RESTRICT,
    CONSTRAINT fk_exchanges_return_item FOREIGN KEY (tenant_id, return_item_id, return_request_id)
        REFERENCES public.return_items(tenant_id, id, return_request_id) ON DELETE RESTRICT,
    CONSTRAINT fk_exchanges_obligation FOREIGN KEY (tenant_id, return_resolution_obligation_id)
        REFERENCES public.return_resolution_obligations(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT fk_exchanges_original_order FOREIGN KEY (tenant_id, original_order_id)
        REFERENCES public.orders(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT fk_exchanges_original_item FOREIGN KEY (tenant_id, original_order_item_id, original_order_id)
        REFERENCES public.order_items(tenant_id, id, order_id) ON DELETE RESTRICT,
    CONSTRAINT fk_exchanges_replacement_order FOREIGN KEY (tenant_id, replacement_order_id)
        REFERENCES public.orders(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_exchanges_replacement_link CHECK (
        (status IN ('REPLACEMENT_CREATED', 'COMPLETED') AND replacement_order_id IS NOT NULL)
        OR (status IN ('REQUESTED', 'RESERVED', 'STOCK_UNAVAILABLE_REFUND_FALLBACK', 'CANCELLED'))
    ),
    CONSTRAINT chk_exchanges_timestamps CHECK (updated_at >= created_at AND requested_at >= created_at)
);

CREATE UNIQUE INDEX uk_exchanges_active_obligation
    ON public.exchanges (tenant_id, return_resolution_obligation_id)
    WHERE status NOT IN ('CANCELLED', 'STOCK_UNAVAILABLE_REFUND_FALLBACK');

CREATE UNIQUE INDEX uk_exchanges_replacement_order
    ON public.exchanges (tenant_id, replacement_order_id)
    WHERE replacement_order_id IS NOT NULL;

CREATE INDEX idx_exchanges_tenant_order
    ON public.exchanges (tenant_id, original_order_id, created_at DESC);

ALTER TABLE public.exchanges ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.exchanges FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.exchanges
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON public.exchanges FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON public.exchanges TO app_runtime;
