-- CommerceOS Phase 3C: Descriptive Product Attribute Assignments (BR-CAT-02)
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.product_attribute_values (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    product_id uuid NOT NULL,
    attribute_id uuid NOT NULL,
    attribute_value_id uuid NOT NULL,
    is_variant_axis boolean NOT NULL DEFAULT false
        CHECK (is_variant_axis = false),
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_pav_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_pav_pair UNIQUE (tenant_id, product_id, attribute_value_id),
    CONSTRAINT fk_pav_tenant_product
        FOREIGN KEY (tenant_id, product_id) REFERENCES public.products(tenant_id, id),
    CONSTRAINT fk_pav_tenant_attr_non_axis
        FOREIGN KEY (tenant_id, attribute_id, is_variant_axis)
        REFERENCES public.attributes(tenant_id, id, variant_axis),
    CONSTRAINT fk_pav_tenant_attr_value
        FOREIGN KEY (tenant_id, attribute_id, attribute_value_id)
        REFERENCES public.attribute_values(tenant_id, attribute_id, id)
);

CREATE INDEX idx_pav_tenant_product_attr
    ON public.product_attribute_values (tenant_id, product_id, attribute_id);

CREATE INDEX idx_pav_tenant_value_product
    ON public.product_attribute_values (tenant_id, attribute_value_id, product_id);

ALTER TABLE public.product_attribute_values ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_attribute_values FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.product_attribute_values
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.product_attribute_values FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.product_attribute_values TO app_runtime;
