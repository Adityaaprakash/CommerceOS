-- Phase 7C.2 durable handoff for later exchange/refund engines. No money or replacement is executed here.

CREATE TABLE public.return_resolution_obligations (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    return_request_id uuid NOT NULL,
    return_item_id uuid NOT NULL,
    order_id uuid NOT NULL,
    order_item_id uuid NOT NULL,
    requested_resolution varchar(32) NOT NULL CHECK (requested_resolution IN ('REFUND', 'EXCHANGE')),
    status varchar(32) NOT NULL CHECK (status IN ('PENDING')),
    operation_key varchar(160) NOT NULL CHECK (length(btrim(operation_key)) BETWEEN 1 AND 160),
    resolution_snapshot jsonb NOT NULL CHECK (jsonb_typeof(resolution_snapshot) = 'object'),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_return_resolution_obligations_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_return_resolution_obligations_item UNIQUE (tenant_id, return_item_id),
    CONSTRAINT uk_return_resolution_obligations_operation UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_return_resolution_obligations_request FOREIGN KEY (tenant_id, return_request_id, order_id)
        REFERENCES public.return_requests(tenant_id, id, order_id) ON DELETE RESTRICT,
    CONSTRAINT fk_return_resolution_obligations_item FOREIGN KEY (tenant_id, return_item_id, return_request_id)
        REFERENCES public.return_items(tenant_id, id, return_request_id) ON DELETE RESTRICT,
    CONSTRAINT fk_return_resolution_obligations_order_item FOREIGN KEY (tenant_id, order_item_id, order_id)
        REFERENCES public.order_items(tenant_id, id, order_id) ON DELETE RESTRICT,
    CONSTRAINT chk_return_resolution_obligations_timestamps CHECK (updated_at >= created_at)
);

CREATE INDEX idx_return_resolution_obligations_tenant_status
    ON public.return_resolution_obligations (tenant_id, status, created_at ASC, id ASC);

ALTER TABLE public.return_resolution_obligations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.return_resolution_obligations FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation_policy ON public.return_resolution_obligations FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.return_resolution_obligations FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.return_resolution_obligations TO app_runtime;
