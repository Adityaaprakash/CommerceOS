-- CommerceOS Phase 4A: Tenant-Scoped Inventory Items & Balance Floor Invariants (BR-INV-01)
-- Quarantine is tracked separately from sellable on_hand inventory; available = on_hand - reserved - allocated.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.inventory_items (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    variant_id uuid NOT NULL,
    location_id uuid NOT NULL,
    on_hand integer NOT NULL DEFAULT 0
        CHECK (on_hand >= 0),
    reserved integer NOT NULL DEFAULT 0
        CHECK (reserved >= 0),
    allocated integer NOT NULL DEFAULT 0
        CHECK (allocated >= 0),
    quarantine integer NOT NULL DEFAULT 0
        CHECK (quarantine >= 0),
    threshold integer NOT NULL DEFAULT 0
        CHECK (threshold >= 0),
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_inventory_items_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_inventory_items_tenant_variant_location UNIQUE (tenant_id, variant_id, location_id),
    CONSTRAINT fk_inventory_items_tenant_variant
        FOREIGN KEY (tenant_id, variant_id) REFERENCES public.product_variants(tenant_id, id),
    CONSTRAINT fk_inventory_items_tenant_location
        FOREIGN KEY (tenant_id, location_id) REFERENCES public.stock_locations(tenant_id, id),
    CONSTRAINT chk_inventory_items_commitment_floor CHECK (
        on_hand::bigint >= reserved::bigint + allocated::bigint
    )
);

CREATE INDEX idx_inventory_items_tenant_created
    ON public.inventory_items (tenant_id, created_at DESC, id DESC);

CREATE INDEX idx_inventory_items_tenant_location
    ON public.inventory_items (tenant_id, location_id, variant_id);

ALTER TABLE public.inventory_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.inventory_items FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.inventory_items
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.inventory_items FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.inventory_items TO app_runtime;
