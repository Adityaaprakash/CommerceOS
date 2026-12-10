-- CommerceOS Phase 7C.1: durable order cancellation requests and line-level evidence.
-- Cancellation state is intentionally independent from order, payment, shipment, COD and refund lifecycles.

CREATE TABLE public.cancellation_requests (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    requester_type varchar(32) NOT NULL
        CHECK (requester_type IN ('SHOPPER', 'MERCHANT_USER', 'SYSTEM')),
    requester_id varchar(128) NOT NULL
        CHECK (length(btrim(requester_id)) BETWEEN 1 AND 128),
    reason varchar(300) NOT NULL
        CHECK (length(btrim(reason)) BETWEEN 1 AND 300),
    items_snapshot jsonb NOT NULL
        CHECK (jsonb_typeof(items_snapshot) = 'array'),
    status varchar(32) NOT NULL
        CHECK (status IN ('AUTO_APPROVED', 'PENDING_REVIEW', 'APPROVED', 'REJECTED', 'APPLIED', 'RECOVERY_REQUIRED')),
    reviewed_by varchar(128) NULL,
    reviewed_at timestamptz NULL,
    review_reason varchar(300) NULL,
    resolved_at timestamptz NULL,
    idempotency_reference varchar(128) NULL,
    financial_recovery_reference uuid NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_cancellation_requests_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_cancellation_requests_tenant_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT fk_cancellation_requests_tenant_refund
        FOREIGN KEY (tenant_id, financial_recovery_reference) REFERENCES public.refunds(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_cancellation_requests_review_metadata CHECK (
        (status = 'PENDING_REVIEW' AND reviewed_by IS NULL AND reviewed_at IS NULL AND review_reason IS NULL)
        OR (status IN ('APPROVED', 'REJECTED') AND reviewed_at IS NOT NULL)
        OR (status IN ('APPLIED', 'RECOVERY_REQUIRED'))
        OR (status = 'AUTO_APPROVED' AND reviewed_by IS NULL AND reviewed_at IS NULL)
    ),
    CONSTRAINT chk_cancellation_requests_resolved_at CHECK (
        (status IN ('AUTO_APPROVED', 'PENDING_REVIEW', 'APPROVED') AND resolved_at IS NULL)
        OR (status IN ('REJECTED', 'APPLIED', 'RECOVERY_REQUIRED') AND resolved_at IS NOT NULL)
    ),
    CONSTRAINT chk_cancellation_requests_timestamps CHECK (updated_at >= created_at)
);

CREATE UNIQUE INDEX uk_cancellation_requests_effective_scope
    ON public.cancellation_requests (tenant_id, order_id, items_snapshot)
    WHERE status IN ('AUTO_APPROVED', 'PENDING_REVIEW', 'APPROVED', 'APPLIED', 'RECOVERY_REQUIRED');

CREATE INDEX idx_cancellation_requests_order_created
    ON public.cancellation_requests (tenant_id, order_id, created_at DESC, id DESC);

CREATE INDEX idx_cancellation_requests_review_queue
    ON public.cancellation_requests (tenant_id, status, created_at ASC, id ASC)
    WHERE status = 'PENDING_REVIEW';

ALTER TABLE public.cancellation_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.cancellation_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.cancellation_requests
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.cancellation_requests FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.cancellation_requests TO app_runtime;
