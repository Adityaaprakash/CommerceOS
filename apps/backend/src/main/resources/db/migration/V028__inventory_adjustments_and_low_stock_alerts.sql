-- CommerceOS Phase 4C: Inventory Adjustments Idempotency Ledger & Low-Stock Alert Episode State
-- Adds durable low_stock_alert_active episode state + partial low-stock query index on inventory_items
-- and append-only inventory_adjustments table for whole-adjustment idempotency & request-hash protection.
-- Forward-only migration executed strictly as migration_owner.

ALTER TABLE public.inventory_items
    ADD COLUMN low_stock_alert_active boolean NOT NULL DEFAULT false;

CREATE INDEX idx_inventory_items_tenant_low_stock
    ON public.inventory_items (tenant_id, created_at DESC, id DESC)
    WHERE (on_hand::bigint - reserved::bigint - allocated::bigint) <= threshold::bigint;

CREATE TABLE public.inventory_adjustments (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    inventory_id uuid NOT NULL,
    movement_id uuid NOT NULL,
    reason_code varchar(48) NOT NULL CHECK (reason_code IN (
        'RESTOCK',
        'COUNT_CORRECTION',
        'DAMAGE_WRITE_OFF',
        'QUARANTINE_MOVE'
    )),
    operation_key varchar(128) NOT NULL
        CHECK (length(btrim(operation_key)) BETWEEN 1 AND 128),
    request_hash char(64) NOT NULL
        CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    actor_id varchar(128) NOT NULL
        CHECK (length(btrim(actor_id)) BETWEEN 1 AND 128),
    inventory_version_after bigint NOT NULL
        CHECK (inventory_version_after >= 1),
    threshold_after integer NOT NULL
        CHECK (threshold_after >= 0),
    low_stock_alert_active boolean NOT NULL DEFAULT false,
    low_stock_alert_triggered boolean NOT NULL DEFAULT false,
    low_stock_event_id uuid NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_inventory_adjustments_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_inventory_adjustments_tenant_operation_key UNIQUE (tenant_id, operation_key),
    CONSTRAINT uk_inventory_adjustments_tenant_movement UNIQUE (tenant_id, movement_id),
    CONSTRAINT fk_inventory_adjustments_tenant_inventory
        FOREIGN KEY (tenant_id, inventory_id) REFERENCES public.inventory_items(tenant_id, id),
    CONSTRAINT fk_inventory_adjustments_tenant_movement
        FOREIGN KEY (tenant_id, movement_id) REFERENCES public.stock_movements(tenant_id, id),
    CONSTRAINT chk_inventory_adjustments_event_consistency CHECK (
        (low_stock_alert_triggered = false AND low_stock_event_id IS NULL)
        OR (low_stock_alert_triggered = true AND low_stock_event_id IS NOT NULL)
    )
);

CREATE INDEX idx_inventory_adjustments_tenant_inventory
    ON public.inventory_adjustments (tenant_id, inventory_id, created_at DESC, id DESC);

ALTER TABLE public.inventory_adjustments ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.inventory_adjustments FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.inventory_adjustments
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.inventory_adjustments FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.inventory_adjustments TO app_runtime;
