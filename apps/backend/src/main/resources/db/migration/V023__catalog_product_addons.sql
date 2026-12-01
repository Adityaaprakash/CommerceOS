-- CommerceOS Phase 3D: Product-to-Add-On Bindings & Constrained Overrides (BR-CAT-03)
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.product_addons (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    product_id uuid NOT NULL,
    addon_id uuid NOT NULL,
    addon_type varchar(32) NOT NULL
        CHECK (addon_type IN ('TEXT', 'NUMBER', 'OPTION_COMPONENT')),
    constraints jsonb NOT NULL DEFAULT '{}'::jsonb,
    position integer NOT NULL DEFAULT 0
        CHECK (position >= 0),
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_product_addons_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_product_addons_pair UNIQUE (tenant_id, product_id, addon_id),
    CONSTRAINT fk_product_addons_tenant_product
        FOREIGN KEY (tenant_id, product_id) REFERENCES public.products(tenant_id, id),
    CONSTRAINT fk_product_addons_tenant_addon
        FOREIGN KEY (tenant_id, addon_id, addon_type) REFERENCES public.addon_definitions(tenant_id, id, type),
    CONSTRAINT chk_product_addons_constraints_shape CHECK (
        jsonb_typeof(constraints) = 'object'
        AND octet_length(constraints::text) <= 4096
    )
);

CREATE INDEX idx_product_addons_tenant_product_pos
    ON public.product_addons (tenant_id, product_id, position ASC, id ASC);

CREATE INDEX idx_product_addons_tenant_addon_product
    ON public.product_addons (tenant_id, addon_id, product_id);

ALTER TABLE public.product_addons ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_addons FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.product_addons
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.product_addons FROM PUBLIC;
-- DELETE granted solely on binding rows for atomic product add-on list replacement via PUT;
-- addon_definitions retains zero runtime DELETE grant.
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.product_addons TO app_runtime;
