-- CommerceOS Phase 4B: Sorted Atomic Stock Reservations, Logical Group Idempotency & Configurable Hold TTL
-- Reserves remain tied to stock_reservation_groups + stock_reservations until ALLOCATED, RELEASED, or EXPIRED.
-- Order FK columns (order_id, order_item_id, order_item_addon_id) remain nullable unreferenced UUIDs until Phase 6A
-- creates public.orders, public.order_items, and public.order_item_addons and attaches scoped composite FKs.
-- Forward-only migration executed strictly as migration_owner.

ALTER TABLE public.tenant_settings
    ADD COLUMN reservation_ttl_minutes integer NOT NULL DEFAULT 15
        CONSTRAINT chk_tenant_settings_reservation_ttl CHECK (reservation_ttl_minutes BETWEEN 5 AND 30);

CREATE TABLE public.stock_reservation_groups (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    operation_key varchar(128) NOT NULL,
    request_hash char(64) NOT NULL,
    order_id uuid NULL,
    status varchar(24) NOT NULL CHECK (status IN ('ACTIVE', 'ALLOCATED', 'RELEASED', 'EXPIRED')),
    expires_at timestamptz NOT NULL,
    resolved_at timestamptz NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_stock_res_groups_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_stock_res_groups_tenant_operation_key UNIQUE (tenant_id, operation_key),
    CONSTRAINT chk_stock_res_groups_operation_key CHECK (length(btrim(operation_key)) BETWEEN 1 AND 128),
    CONSTRAINT chk_stock_res_groups_request_hash CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_stock_res_groups_timestamps CHECK (expires_at > created_at AND updated_at >= created_at),
    CONSTRAINT chk_stock_res_groups_resolved_state CHECK (
        (status = 'ACTIVE' AND resolved_at IS NULL)
        OR (status <> 'ACTIVE' AND resolved_at IS NOT NULL)
    )
);

CREATE INDEX idx_stock_res_groups_expiry
    ON public.stock_reservation_groups (tenant_id, expires_at, id)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_stock_res_groups_order
    ON public.stock_reservation_groups (tenant_id, order_id)
    WHERE order_id IS NOT NULL;

ALTER TABLE public.stock_reservation_groups ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.stock_reservation_groups FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.stock_reservation_groups
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.stock_reservation_groups FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.stock_reservation_groups TO app_runtime;

CREATE TABLE public.stock_reservations (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    reservation_id uuid NOT NULL,
    order_id uuid NULL,
    order_item_id uuid NULL,
    order_item_addon_id uuid NULL,
    inventory_id uuid NOT NULL,
    quantity integer NOT NULL CHECK (quantity > 0),
    status varchar(24) NOT NULL CHECK (status IN ('ACTIVE', 'ALLOCATED', 'RELEASED', 'EXPIRED')),
    expires_at timestamptz NOT NULL,
    operation_key varchar(128) NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_stock_reservations_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_stock_reservations_group_inventory UNIQUE (tenant_id, reservation_id, inventory_id),
    CONSTRAINT uk_stock_reservations_tenant_operation_key UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_stock_reservations_tenant_group
        FOREIGN KEY (tenant_id, reservation_id) REFERENCES public.stock_reservation_groups(tenant_id, id),
    CONSTRAINT fk_stock_reservations_tenant_inventory
        FOREIGN KEY (tenant_id, inventory_id) REFERENCES public.inventory_items(tenant_id, id),
    CONSTRAINT chk_stock_reservations_order_addon CHECK (
        order_item_addon_id IS NULL OR order_item_id IS NOT NULL
    ),
    CONSTRAINT chk_stock_reservations_operation_key CHECK (length(btrim(operation_key)) BETWEEN 1 AND 128),
    CONSTRAINT chk_stock_reservations_timestamps CHECK (expires_at > created_at AND updated_at >= created_at)
);

CREATE INDEX idx_stock_reservations_expiry
    ON public.stock_reservations (expires_at)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_stock_reservations_tenant_group
    ON public.stock_reservations (tenant_id, reservation_id);

CREATE INDEX idx_stock_reservations_tenant_inventory
    ON public.stock_reservations (tenant_id, inventory_id, status);

ALTER TABLE public.stock_reservations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.stock_reservations FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.stock_reservations
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.stock_reservations FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.stock_reservations TO app_runtime;
