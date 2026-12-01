-- CommerceOS Phase 3B: Domain-Neutral Canonical Attribute & Option Foundation
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.attributes (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    code varchar(64) NOT NULL,
    label varchar(120) NOT NULL,
    type varchar(24) NOT NULL
        CHECK (type IN ('TEXT', 'SELECT', 'NUMBER', 'BOOLEAN')),
    filterable boolean NOT NULL DEFAULT false,
    variant_axis boolean NOT NULL DEFAULT false,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_attributes_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_attributes_tenant_id_axis UNIQUE (tenant_id, id, variant_axis),
    CONSTRAINT uk_attributes_tenant_code UNIQUE (tenant_id, code),
    CONSTRAINT chk_attributes_code_format CHECK (
        code = lower(btrim(code))
        AND length(code) BETWEEN 1 AND 64
        AND code ~ '^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])?$'
    ),
    CONSTRAINT chk_attributes_label_non_blank CHECK (
        length(btrim(label)) BETWEEN 1 AND 120
    )
);

CREATE INDEX idx_attributes_tenant_created
    ON public.attributes (tenant_id, created_at DESC, id DESC);

CREATE INDEX idx_attributes_tenant_axis
    ON public.attributes (tenant_id, variant_axis, created_at DESC, id DESC);

ALTER TABLE public.attributes ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.attributes FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.attributes
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.attributes FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.attributes TO app_runtime;

CREATE TABLE public.attribute_values (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    attribute_id uuid NOT NULL,
    code varchar(64) NOT NULL,
    label varchar(120) NOT NULL,
    sort_order integer NOT NULL DEFAULT 0
        CHECK (sort_order >= 0),
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_attribute_values_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_attribute_values_tenant_attr_id UNIQUE (tenant_id, attribute_id, id),
    CONSTRAINT uk_attribute_values_tenant_attr_code UNIQUE (tenant_id, attribute_id, code),
    CONSTRAINT fk_attribute_values_tenant_attribute
        FOREIGN KEY (tenant_id, attribute_id) REFERENCES public.attributes(tenant_id, id),
    CONSTRAINT chk_attribute_values_code_format CHECK (
        code = lower(btrim(code))
        AND length(code) BETWEEN 1 AND 64
        AND code ~ '^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])?$'
    ),
    CONSTRAINT chk_attribute_values_label_non_blank CHECK (
        length(btrim(label)) BETWEEN 1 AND 120
    )
);

CREATE INDEX idx_attribute_values_tenant_attr_sort
    ON public.attribute_values (tenant_id, attribute_id, sort_order ASC, id ASC);

ALTER TABLE public.attribute_values ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.attribute_values FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.attribute_values
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.attribute_values FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.attribute_values TO app_runtime;
