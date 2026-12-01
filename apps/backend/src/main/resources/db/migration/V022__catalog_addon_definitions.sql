-- CommerceOS Phase 3D: Tenant-Scoped Generic Add-On Definitions (BR-CAT-03)
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.addon_definitions (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    code varchar(64) NOT NULL,
    type varchar(32) NOT NULL
        CHECK (type IN ('TEXT', 'NUMBER', 'OPTION_COMPONENT')),
    label varchar(120) NOT NULL,
    price_paise bigint NOT NULL
        CHECK (price_paise >= 0),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    validation_schema jsonb NOT NULL DEFAULT '{}'::jsonb,
    component_variant_id uuid NULL,
    active boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_addon_definitions_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_addon_definitions_tenant_id_type UNIQUE (tenant_id, id, type),
    CONSTRAINT uk_addon_definitions_tenant_code UNIQUE (tenant_id, code),
    CONSTRAINT fk_addon_definitions_tenant_component
        FOREIGN KEY (tenant_id, component_variant_id) REFERENCES public.product_variants(tenant_id, id),
    CONSTRAINT chk_addon_definitions_code_format CHECK (
        code = lower(btrim(code))
        AND length(code) BETWEEN 2 AND 64
        AND code ~ '^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])$'
    ),
    CONSTRAINT chk_addon_definitions_label_non_blank CHECK (
        length(btrim(label)) BETWEEN 1 AND 120
    ),
    CONSTRAINT chk_addon_definitions_type_component CHECK (
        (type = 'OPTION_COMPONENT' AND component_variant_id IS NOT NULL)
        OR (type <> 'OPTION_COMPONENT' AND component_variant_id IS NULL)
    ),
    CONSTRAINT chk_addon_definitions_schema_shape CHECK (
        jsonb_typeof(validation_schema) = 'object'
        AND octet_length(validation_schema::text) <= 8192
    )
);

CREATE INDEX idx_addon_definitions_tenant_created
    ON public.addon_definitions (tenant_id, created_at DESC, id DESC);

CREATE INDEX idx_addon_definitions_tenant_active
    ON public.addon_definitions (tenant_id, active, id ASC);

CREATE INDEX idx_addon_definitions_tenant_component
    ON public.addon_definitions (tenant_id, component_variant_id)
    WHERE component_variant_id IS NOT NULL;

ALTER TABLE public.addon_definitions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.addon_definitions FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.addon_definitions
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.addon_definitions FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.addon_definitions TO app_runtime;
