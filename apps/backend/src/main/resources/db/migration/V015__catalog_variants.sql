-- CommerceOS Phase 3B: Product Variants, SKUs, Pricing, Dimensions & Variant Attribute Axes
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.product_variants (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    product_id uuid NOT NULL,
    sku varchar(64) NOT NULL,
    option_signature varchar(1024) NOT NULL,
    price_paise bigint NOT NULL
        CHECK (price_paise >= 0),
    compare_at_paise bigint NULL
        CHECK (compare_at_paise IS NULL OR compare_at_paise >= price_paise),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    active boolean NOT NULL DEFAULT true,
    weight_g integer NOT NULL
        CHECK (weight_g > 0 AND weight_g <= 1000000),
    dimensions jsonb NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_product_variants_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_product_variants_tenant_product_id UNIQUE (tenant_id, product_id, id),
    CONSTRAINT uk_product_variants_tenant_sku UNIQUE (tenant_id, sku),
    CONSTRAINT uk_product_variants_product_option_sig UNIQUE (tenant_id, product_id, option_signature),
    CONSTRAINT fk_product_variants_tenant_product
        FOREIGN KEY (tenant_id, product_id) REFERENCES public.products(tenant_id, id),
    CONSTRAINT chk_product_variants_sku_format CHECK (
        sku = upper(btrim(sku))
        AND length(sku) BETWEEN 2 AND 64
        AND sku ~ '^[A-Z0-9](?:[A-Z0-9._-]{0,62}[A-Z0-9])$'
    ),
    CONSTRAINT chk_product_variants_option_sig_non_blank CHECK (
        length(btrim(option_signature)) BETWEEN 1 AND 1024
    ),
    CONSTRAINT chk_product_variants_dimensions_shape CHECK (
        dimensions IS NULL
        OR (
            jsonb_typeof(dimensions) = 'object'
            AND octet_length(dimensions::text) <= 1024
            AND (dimensions ? 'unit')
            AND (dimensions ->> 'unit') IN ('MM', 'CM', 'IN')
            AND (dimensions ? 'length')
            AND (dimensions ? 'width')
            AND (dimensions ? 'height')
            AND jsonb_typeof(dimensions -> 'length') = 'number'
            AND jsonb_typeof(dimensions -> 'width') = 'number'
            AND jsonb_typeof(dimensions -> 'height') = 'number'
        )
    )
);

CREATE INDEX idx_product_variants_tenant_product_created
    ON public.product_variants (tenant_id, product_id, created_at ASC, id ASC);

CREATE INDEX idx_product_variants_tenant_product_active
    ON public.product_variants (tenant_id, product_id, active, id ASC);

ALTER TABLE public.product_variants ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_variants FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.product_variants
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.product_variants FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.product_variants TO app_runtime;

CREATE TABLE public.variant_attribute_values (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    variant_id uuid NOT NULL,
    attribute_id uuid NOT NULL,
    attribute_value_id uuid NOT NULL,
    is_variant_axis boolean NOT NULL DEFAULT true
        CHECK (is_variant_axis = true),
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_variant_attr_values_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_variant_attr_values_pair UNIQUE (tenant_id, variant_id, attribute_value_id),
    CONSTRAINT uk_variant_attr_values_one_per_axis UNIQUE (tenant_id, variant_id, attribute_id),
    CONSTRAINT fk_variant_attr_values_variant
        FOREIGN KEY (tenant_id, variant_id) REFERENCES public.product_variants(tenant_id, id),
    CONSTRAINT fk_variant_attr_values_attribute_axis
        FOREIGN KEY (tenant_id, attribute_id, is_variant_axis)
        REFERENCES public.attributes(tenant_id, id, variant_axis),
    CONSTRAINT fk_variant_attr_values_value
        FOREIGN KEY (tenant_id, attribute_id, attribute_value_id)
        REFERENCES public.attribute_values(tenant_id, attribute_id, id)
);

CREATE INDEX idx_variant_attr_values_tenant_variant
    ON public.variant_attribute_values (tenant_id, variant_id, attribute_id);

ALTER TABLE public.variant_attribute_values ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.variant_attribute_values FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.variant_attribute_values
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.variant_attribute_values FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.variant_attribute_values TO app_runtime;
