-- CommerceOS Phase 7C.2: return lifecycle, receipt and inspection evidence.
-- Return history is immutable; resolution execution remains owned by later phases.

CREATE TABLE public.return_requests (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    requester_type varchar(32) NOT NULL CHECK (requester_type IN ('SHOPPER', 'MERCHANT_USER', 'SYSTEM')),
    requester_id varchar(128) NOT NULL CHECK (length(btrim(requester_id)) BETWEEN 1 AND 128),
    reason varchar(64) NOT NULL CHECK (reason IN ('CHANGE_OF_MIND', 'DEFECTIVE', 'DAMAGED', 'INCORRECT_ITEM', 'OTHER')),
    requested_resolution varchar(32) NOT NULL CHECK (requested_resolution IN ('REFUND', 'EXCHANGE')),
    status varchar(32) NOT NULL CHECK (status IN ('REQUESTED', 'APPROVED', 'REJECTED', 'IN_TRANSIT', 'RECEIVED', 'INSPECTED', 'RESOLUTION_PENDING', 'WITHDRAWN')),
    policy_snapshot jsonb NOT NULL CHECK (jsonb_typeof(policy_snapshot) = 'object'),
    review_reason varchar(300) NULL,
    reviewed_by varchar(128) NULL,
    reviewed_at timestamptz NULL,
    received_by varchar(128) NULL,
    received_at timestamptz NULL,
    resolution_reference varchar(128) NULL,
    idempotency_reference varchar(128) NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_return_requests_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_return_requests_tenant_order_id UNIQUE (tenant_id, id, order_id),
    CONSTRAINT uk_return_requests_idempotency UNIQUE (tenant_id, order_id, idempotency_reference),
    CONSTRAINT fk_return_requests_tenant_order FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_return_requests_review CHECK (
        (status = 'REQUESTED' AND reviewed_at IS NULL AND reviewed_by IS NULL)
        OR (status IN ('APPROVED', 'REJECTED', 'IN_TRANSIT', 'RECEIVED', 'INSPECTED', 'RESOLUTION_PENDING')
            AND reviewed_at IS NOT NULL AND reviewed_by IS NOT NULL)
        OR (status = 'WITHDRAWN')
    ),
    CONSTRAINT chk_return_requests_timestamps CHECK (updated_at >= created_at)
);

CREATE INDEX idx_return_requests_tenant_status_created ON public.return_requests (tenant_id, status, created_at DESC, id DESC);
CREATE INDEX idx_return_requests_tenant_order ON public.return_requests (tenant_id, order_id, created_at DESC, id DESC);

CREATE TABLE public.return_items (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    return_request_id uuid NOT NULL,
    order_id uuid NOT NULL,
    order_item_id uuid NOT NULL,
    shipment_id uuid NULL,
    requested_qty integer NOT NULL CHECK (requested_qty > 0),
    approved_qty integer NOT NULL DEFAULT 0 CHECK (approved_qty >= 0 AND approved_qty <= requested_qty),
    received_qty integer NOT NULL DEFAULT 0 CHECK (received_qty >= 0 AND received_qty <= approved_qty),
    inspected_qty integer NOT NULL DEFAULT 0 CHECK (inspected_qty >= 0 AND inspected_qty <= received_qty),
    restock_qty integer NOT NULL DEFAULT 0 CHECK (restock_qty >= 0 AND restock_qty <= inspected_qty),
    quarantine_qty integer NOT NULL DEFAULT 0 CHECK (quarantine_qty >= 0 AND quarantine_qty <= inspected_qty),
    version bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_return_items_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_return_items_tenant_request_id UNIQUE (tenant_id, id, return_request_id),
    CONSTRAINT uk_return_items_request_order_item UNIQUE (tenant_id, return_request_id, order_item_id),
    CONSTRAINT fk_return_items_tenant_request FOREIGN KEY (tenant_id, return_request_id, order_id) REFERENCES public.return_requests(tenant_id, id, order_id) ON DELETE RESTRICT,
    CONSTRAINT fk_return_items_tenant_order_item FOREIGN KEY (tenant_id, order_item_id, order_id) REFERENCES public.order_items(tenant_id, id, order_id) ON DELETE RESTRICT,
    CONSTRAINT fk_return_items_tenant_shipment FOREIGN KEY (tenant_id, shipment_id, order_id) REFERENCES public.shipments(tenant_id, id, order_id) ON DELETE RESTRICT,
    CONSTRAINT chk_return_items_disposition CHECK (restock_qty + quarantine_qty <= inspected_qty),
    CONSTRAINT chk_return_items_timestamps CHECK (updated_at >= created_at)
);

CREATE INDEX idx_return_items_tenant_order_item ON public.return_items (tenant_id, order_item_id, id);

CREATE TABLE public.return_receipts (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    return_request_id uuid NOT NULL,
    return_item_id uuid NOT NULL,
    stock_location_id uuid NOT NULL,
    quantity integer NOT NULL CHECK (quantity > 0),
    operation_key varchar(160) NOT NULL CHECK (length(btrim(operation_key)) BETWEEN 1 AND 160),
    received_by varchar(128) NOT NULL CHECK (length(btrim(received_by)) BETWEEN 1 AND 128),
    received_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_return_receipts_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_return_receipts_operation UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_return_receipts_tenant_item FOREIGN KEY (tenant_id, return_item_id, return_request_id) REFERENCES public.return_items(tenant_id, id, return_request_id) ON DELETE RESTRICT,
    CONSTRAINT fk_return_receipts_tenant_location FOREIGN KEY (tenant_id, stock_location_id) REFERENCES public.stock_locations(tenant_id, id) ON DELETE RESTRICT
);

CREATE TABLE public.return_inspections (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    return_request_id uuid NOT NULL,
    return_item_id uuid NOT NULL,
    stock_location_id uuid NOT NULL,
    restock_qty integer NOT NULL DEFAULT 0 CHECK (restock_qty >= 0),
    quarantine_qty integer NOT NULL DEFAULT 0 CHECK (quarantine_qty >= 0),
    reason varchar(300) NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 300),
    operation_key varchar(160) NOT NULL CHECK (length(btrim(operation_key)) BETWEEN 1 AND 160),
    inspected_by varchar(128) NOT NULL CHECK (length(btrim(inspected_by)) BETWEEN 1 AND 128),
    inspected_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_return_inspections_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_return_inspections_operation UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_return_inspections_tenant_item FOREIGN KEY (tenant_id, return_item_id, return_request_id) REFERENCES public.return_items(tenant_id, id, return_request_id) ON DELETE RESTRICT,
    CONSTRAINT fk_return_inspections_tenant_location FOREIGN KEY (tenant_id, stock_location_id) REFERENCES public.stock_locations(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT chk_return_inspections_quantity CHECK (restock_qty + quarantine_qty > 0)
);

CREATE TABLE public.return_evidence (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    return_request_id uuid NOT NULL,
    object_key varchar(255) NOT NULL CHECK (length(btrim(object_key)) BETWEEN 1 AND 255),
    sha256 char(64) NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    content_type varchar(128) NOT NULL CHECK (length(btrim(content_type)) BETWEEN 1 AND 128),
    status varchar(24) NOT NULL CHECK (status IN ('PENDING_SCAN', 'APPROVED', 'REJECTED')),
    uploaded_by varchar(128) NOT NULL CHECK (length(btrim(uploaded_by)) BETWEEN 1 AND 128),
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_return_evidence_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_return_evidence_object UNIQUE (tenant_id, object_key),
    CONSTRAINT fk_return_evidence_tenant_request FOREIGN KEY (tenant_id, return_request_id) REFERENCES public.return_requests(tenant_id, id) ON DELETE RESTRICT
);

CREATE INDEX idx_return_evidence_tenant_request ON public.return_evidence (tenant_id, return_request_id, created_at ASC, id ASC);

ALTER TABLE public.return_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.return_requests FORCE ROW LEVEL SECURITY;
ALTER TABLE public.return_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.return_items FORCE ROW LEVEL SECURITY;
ALTER TABLE public.return_receipts ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.return_receipts FORCE ROW LEVEL SECURITY;
ALTER TABLE public.return_inspections ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.return_inspections FORCE ROW LEVEL SECURITY;
ALTER TABLE public.return_evidence ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.return_evidence FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation_policy ON public.return_requests FOR ALL USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid) WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY tenant_isolation_policy ON public.return_items FOR ALL USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid) WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY tenant_isolation_policy ON public.return_receipts FOR ALL USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid) WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY tenant_isolation_policy ON public.return_inspections FOR ALL USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid) WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY tenant_isolation_policy ON public.return_evidence FOR ALL USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid) WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.return_requests, public.return_items, public.return_receipts, public.return_inspections, public.return_evidence FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.return_requests, public.return_items, public.return_receipts, public.return_inspections, public.return_evidence TO app_runtime;
