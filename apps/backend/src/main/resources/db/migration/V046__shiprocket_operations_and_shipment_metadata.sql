-- CommerceOS Phase 7B.2: Shiprocket Provider Metadata on Shipments and Durable Leased Provider Operations.
-- Forward-only migration executed strictly as migration_owner.

ALTER TABLE public.shipments
    ADD COLUMN shipping_connection_id uuid NULL,
    ADD COLUMN provider varchar(32) NULL
        CHECK (provider IS NULL OR provider IN ('SHIPROCKET')),
    ADD COLUMN provider_order_id varchar(128) NULL,
    ADD COLUMN provider_shipment_id varchar(128) NULL,
    ADD COLUMN courier_company_id varchar(64) NULL,
    ADD COLUMN pickup_token_number varchar(128) NULL,
    ADD COLUMN pickup_scheduled_at timestamptz NULL,
    ADD COLUMN provider_status_code integer NULL,
    ADD COLUMN provider_raw_status varchar(64) NULL,
    ADD COLUMN manual_fallback boolean NOT NULL DEFAULT false,
    ADD COLUMN manual_fallback_reason varchar(255) NULL,
    ADD COLUMN last_provider_sync_at timestamptz NULL,
    ADD CONSTRAINT fk_shipments_tenant_shipping_connection
        FOREIGN KEY (tenant_id, shipping_connection_id)
        REFERENCES public.shipping_connections(tenant_id, id)
        ON DELETE RESTRICT;

CREATE UNIQUE INDEX uk_shipments_tenant_provider_ship_id
    ON public.shipments (tenant_id, shipping_connection_id, provider_shipment_id)
    WHERE shipping_connection_id IS NOT NULL AND provider_shipment_id IS NOT NULL;

CREATE INDEX idx_shipments_tenant_awb
    ON public.shipments (tenant_id, tracking_number)
    WHERE tracking_number IS NOT NULL;

CREATE TABLE public.shipping_provider_operations (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    shipment_id uuid NOT NULL,
    connection_id uuid NOT NULL,
    credential_version bigint NOT NULL
        CHECK (credential_version >= 1),
    provider varchar(32) NOT NULL
        CHECK (provider IN ('SHIPROCKET')),
    mode varchar(16) NOT NULL
        CHECK (mode IN ('TEST', 'LIVE')),
    operation_type varchar(32) NOT NULL
        CHECK (operation_type IN ('CREATE_ORDER', 'ASSIGN_AWB', 'SCHEDULE_PICKUP', 'CANCEL_SHIPMENT')),
    local_operation_key varchar(64) NOT NULL
        CHECK (local_operation_key ~ '^[A-Za-z0-9:_-]{8,64}$'),
    request_hash char(64) NOT NULL
        CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    state varchar(24) NOT NULL
        CHECK (state IN ('INITIATING', 'SUCCEEDED', 'FAILED', 'TIMEOUT_AMBIGUOUS', 'RECONCILED')),
    lease_owner varchar(64) NULL,
    lease_generation bigint NOT NULL DEFAULT 0
        CHECK (lease_generation >= 0),
    lease_until timestamptz NULL,
    provider_order_id varchar(128) NULL,
    provider_shipment_id varchar(128) NULL,
    awb_code varchar(128) NULL,
    reconcile_attempts integer NOT NULL DEFAULT 0
        CHECK (reconcile_attempts >= 0),
    safe_error_code varchar(64) NULL,
    safe_error_summary varchar(255) NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_ship_ops_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_ship_ops_tenant_key UNIQUE (tenant_id, local_operation_key),
    CONSTRAINT fk_ship_ops_tenant_shipment
        FOREIGN KEY (tenant_id, shipment_id)
        REFERENCES public.shipments(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_ship_ops_tenant_connection
        FOREIGN KEY (tenant_id, connection_id)
        REFERENCES public.shipping_connections(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_ship_ops_lease
        CHECK (
            (state = 'INITIATING' AND lease_owner IS NOT NULL AND lease_until IS NOT NULL)
            OR (state <> 'INITIATING')
        ),
    CONSTRAINT chk_ship_ops_timestamps CHECK (updated_at >= created_at)
);

CREATE UNIQUE INDEX uk_ship_ops_active_lease
    ON public.shipping_provider_operations (tenant_id, shipment_id, operation_type)
    WHERE state IN ('INITIATING', 'TIMEOUT_AMBIGUOUS');

CREATE INDEX idx_ship_ops_shipment
    ON public.shipping_provider_operations (tenant_id, shipment_id, created_at DESC, id DESC);

CREATE INDEX idx_ship_ops_ambiguous
    ON public.shipping_provider_operations (tenant_id, created_at ASC, id ASC)
    WHERE state = 'TIMEOUT_AMBIGUOUS';

ALTER TABLE public.shipping_provider_operations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shipping_provider_operations FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shipping_provider_operations
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.shipping_provider_operations FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.shipping_provider_operations TO app_runtime;
