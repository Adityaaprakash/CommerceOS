-- CommerceOS Phase 3C: Manual Ordered Collections & Publication Lifecycle
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.collections (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    slug varchar(160) NOT NULL,
    title varchar(200) NOT NULL,
    description varchar(2000) NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    revision bigint NOT NULL DEFAULT 1
        CHECK (revision >= 1),
    published_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_collections_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_collections_tenant_slug UNIQUE (tenant_id, slug),
    CONSTRAINT chk_collections_slug_format CHECK (
        slug = lower(btrim(slug))
        AND length(slug) BETWEEN 2 AND 160
        AND slug ~ '^[a-z0-9]+(?:-[a-z0-9]+)*$'
    ),
    CONSTRAINT chk_collections_title_non_blank CHECK (
        length(btrim(title)) BETWEEN 1 AND 200
    ),
    CONSTRAINT chk_collections_published_at CHECK (
        status <> 'PUBLISHED' OR published_at IS NOT NULL
    )
);

CREATE INDEX idx_collections_tenant_status_created
    ON public.collections (tenant_id, status, created_at DESC, id DESC);

ALTER TABLE public.collections ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.collections FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.collections
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.collections FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.collections TO app_runtime;

CREATE TABLE public.collection_products (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    collection_id uuid NOT NULL,
    product_id uuid NOT NULL,
    position integer NOT NULL
        CHECK (position >= 0),
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_collection_products_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_collection_products_pair UNIQUE (tenant_id, collection_id, product_id),
    CONSTRAINT uk_collection_products_position UNIQUE (tenant_id, collection_id, position) DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT fk_collection_products_tenant_collection
        FOREIGN KEY (tenant_id, collection_id) REFERENCES public.collections(tenant_id, id),
    CONSTRAINT fk_collection_products_tenant_product
        FOREIGN KEY (tenant_id, product_id) REFERENCES public.products(tenant_id, id)
);

CREATE INDEX idx_collection_products_tenant_collection_pos
    ON public.collection_products (tenant_id, collection_id, position ASC, id ASC);

CREATE INDEX idx_collection_products_tenant_product
    ON public.collection_products (tenant_id, product_id, collection_id);

ALTER TABLE public.collection_products ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.collection_products FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.collection_products
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.collection_products FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.collection_products TO app_runtime;
