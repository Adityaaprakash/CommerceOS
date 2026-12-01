-- CommerceOS Phase 3A: Domain-Neutral Product Catalog & Lifecycle
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.products (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    title varchar(200) NOT NULL,
    slug varchar(160) NOT NULL,
    description varchar(10000) NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    tax_class varchar(32) NULL
        CHECK (tax_class IS NULL OR tax_class IN ('STANDARD', 'REDUCED', 'EXEMPT', 'ZERO_RATED')),
    hsn_code varchar(8) NULL
        CHECK (hsn_code IS NULL OR hsn_code ~ '^[0-9]{4}([0-9]{2}([0-9]{2})?)?$'),
    country_of_origin char(2) NULL
        CHECK (country_of_origin IS NULL OR country_of_origin ~ '^[A-Z]{2}$'),
    cod_allowed boolean NOT NULL DEFAULT false,
    size_guide_id uuid NULL,
    size_guide_override jsonb NULL,
    search_vector tsvector NULL,
    published_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_products_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_products_tenant_slug UNIQUE (tenant_id, slug),
    CONSTRAINT fk_products_tenant_size_guide
        FOREIGN KEY (tenant_id, size_guide_id) REFERENCES public.size_guides(tenant_id, id),
    CONSTRAINT chk_products_title_non_blank CHECK (
        length(btrim(title)) BETWEEN 1 AND 200
    ),
    CONSTRAINT chk_products_slug_format CHECK (
        slug = lower(btrim(slug))
        AND length(slug) BETWEEN 2 AND 160
        AND slug ~ '^[a-z0-9]+(?:-[a-z0-9]+)*$'
    ),
    CONSTRAINT chk_products_description_len CHECK (
        description IS NULL OR length(description) <= 10000
    ),
    CONSTRAINT chk_products_size_guide_override_shape CHECK (
        size_guide_override IS NULL
        OR (
            jsonb_typeof(size_guide_override) = 'object'
            AND octet_length(size_guide_override::text) <= 65536
        )
    ),
    CONSTRAINT chk_products_published_at CHECK (
        status <> 'PUBLISHED' OR published_at IS NOT NULL
    )
);

CREATE INDEX idx_products_tenant_created
    ON public.products (tenant_id, created_at DESC, id DESC);

CREATE INDEX idx_products_tenant_status_created
    ON public.products (tenant_id, status, created_at DESC, id DESC);

CREATE INDEX idx_products_tenant_size_guide
    ON public.products (tenant_id, size_guide_id)
    WHERE size_guide_id IS NOT NULL;

ALTER TABLE public.products ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.products FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.products
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.products FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.products TO app_runtime;
