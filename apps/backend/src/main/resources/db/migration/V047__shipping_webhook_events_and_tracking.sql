-- CommerceOS Phase 7B.3: Durable Shipping Webhook Inbox, Tracking History Ledger,
-- and Reconciliation Indexes under PostgreSQL FORCE ROW LEVEL SECURITY.
-- Forward-only migration executed strictly as migration_owner. V001..V046 remain unmodified.

CREATE TABLE public.shipping_webhook_events (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    connection_id uuid NOT NULL,
    connection_ref varchar(64) NOT NULL
        CHECK (connection_ref ~ '^sconn_[A-Za-z0-9_-]{8,56}$'),
    provider varchar(32) NOT NULL
        CHECK (provider IN ('SHIPROCKET')),
    mode varchar(16) NOT NULL
        CHECK (mode IN ('TEST', 'LIVE')),
    dedup_key varchar(128) NOT NULL
        CHECK (length(btrim(dedup_key)) BETWEEN 1 AND 128),
    event_type varchar(64) NOT NULL
        CHECK (length(btrim(event_type)) BETWEEN 1 AND 64),
    provider_order_id varchar(128) NULL,
    provider_shipment_id varchar(128) NULL,
    awb_code varchar(128) NULL,
    provider_status_code integer NULL,
    payload_hash char(64) NOT NULL
        CHECK (payload_hash ~ '^[0-9a-f]{64}$'),
    encrypted_payload text NULL,
    encryption_key_id varchar(64) NOT NULL
        CHECK (length(btrim(encryption_key_id)) BETWEEN 1 AND 64),
    signature_verified_version bigint NOT NULL
        CHECK (signature_verified_version >= 1),
    status varchar(24) NOT NULL
        CHECK (status IN ('RECEIVED', 'PROCESSING', 'PROCESSED', 'FAILED', 'IGNORED')),
    conflict_detected boolean NOT NULL DEFAULT false,
    conflict_count integer NOT NULL DEFAULT 0
        CHECK (conflict_count >= 0),
    attempts integer NOT NULL DEFAULT 0
        CHECK (attempts >= 0),
    max_attempts integer NOT NULL DEFAULT 8
        CHECK (max_attempts >= 1),
    next_retry_at timestamptz NULL,
    lease_owner varchar(64) NULL,
    lease_generation bigint NOT NULL DEFAULT 0
        CHECK (lease_generation >= 0),
    lease_until timestamptz NULL,
    received_at timestamptz NOT NULL,
    processed_at timestamptz NULL,
    last_error varchar(255) NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_ship_webhook_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_ship_webhook_dedup UNIQUE (tenant_id, provider, connection_id, dedup_key),
    CONSTRAINT fk_ship_webhook_tenant_connection
        FOREIGN KEY (tenant_id, connection_id)
        REFERENCES public.shipping_connections(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_ship_webhook_lease
        CHECK (
            (status = 'PROCESSING' AND lease_owner IS NOT NULL AND lease_until IS NOT NULL)
            OR (status <> 'PROCESSING')
        ),
    CONSTRAINT chk_ship_webhook_timestamps
        CHECK (updated_at >= created_at)
);

CREATE INDEX idx_ship_webhook_pending
    ON public.shipping_webhook_events (tenant_id, next_retry_at ASC, received_at ASC, id ASC)
    WHERE status = 'RECEIVED';

CREATE INDEX idx_ship_webhook_stale_lease
    ON public.shipping_webhook_events (tenant_id, lease_until ASC, id ASC)
    WHERE status = 'PROCESSING';

CREATE INDEX idx_ship_webhook_received
    ON public.shipping_webhook_events (tenant_id, received_at DESC, id DESC);

ALTER TABLE public.shipping_webhook_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shipping_webhook_events FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shipping_webhook_events
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.shipping_webhook_events FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.shipping_webhook_events TO app_runtime;

CREATE TABLE public.shipping_tracking_events (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    shipment_id uuid NOT NULL,
    source varchar(32) NOT NULL
        CHECK (source IN ('WEBHOOK', 'RECONCILIATION', 'MERCHANT_MANUAL')),
    provider_status_code integer NULL,
    provider_raw_status varchar(128) NULL,
    mapped_state varchar(32) NOT NULL
        CHECK (
            mapped_state IN (
                'DRAFT',
                'PACKED',
                'SHIPPED',
                'DELIVERED',
                'DELIVERY_EXCEPTION',
                'RTO',
                'RETURNED_TO_ORIGIN'
            )
        ),
    activity_summary varchar(255) NULL,
    event_dedup_key varchar(128) NULL,
    occurred_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_ship_track_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_ship_track_tenant_shipment
        FOREIGN KEY (tenant_id, shipment_id)
        REFERENCES public.shipments(tenant_id, id)
        ON DELETE RESTRICT
);

CREATE UNIQUE INDEX uk_ship_track_tenant_dedup
    ON public.shipping_tracking_events (tenant_id, shipment_id, source, event_dedup_key)
    WHERE event_dedup_key IS NOT NULL;

CREATE INDEX idx_ship_track_shipment
    ON public.shipping_tracking_events (tenant_id, shipment_id, occurred_at DESC, id DESC);

ALTER TABLE public.shipping_tracking_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shipping_tracking_events FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shipping_tracking_events
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.shipping_tracking_events FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.shipping_tracking_events TO app_runtime;

CREATE INDEX idx_shipments_active_tracking
    ON public.shipments (tenant_id, last_provider_sync_at ASC NULLS FIRST, id ASC)
    WHERE provider = 'SHIPROCKET'
      AND state IN ('SHIPPED', 'DELIVERY_EXCEPTION', 'RTO')
      AND manual_fallback = false;
