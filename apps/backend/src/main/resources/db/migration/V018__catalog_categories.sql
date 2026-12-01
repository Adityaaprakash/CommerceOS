-- CommerceOS Phase 3C: Acyclic Tenant-Scoped Categories & Product-Category Assignments
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.categories (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    parent_id uuid NULL,
    slug varchar(160) NOT NULL,
    title varchar(160) NOT NULL,
    sort_order integer NOT NULL DEFAULT 0
        CHECK (sort_order >= 0),
    active boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_categories_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_categories_tenant_slug UNIQUE (tenant_id, slug),
    CONSTRAINT fk_categories_tenant_parent
        FOREIGN KEY (tenant_id, parent_id) REFERENCES public.categories(tenant_id, id),
    CONSTRAINT chk_categories_no_self_parent
        CHECK (parent_id IS NULL OR parent_id <> id),
    CONSTRAINT chk_categories_slug_format CHECK (
        slug = lower(btrim(slug))
        AND length(slug) BETWEEN 2 AND 160
        AND slug ~ '^[a-z0-9]+(?:-[a-z0-9]+)*$'
    ),
    CONSTRAINT chk_categories_title_non_blank CHECK (
        length(btrim(title)) BETWEEN 1 AND 160
    )
);

CREATE INDEX idx_categories_tenant_parent_sort
    ON public.categories (tenant_id, parent_id, sort_order ASC, id ASC);

CREATE INDEX idx_categories_tenant_active_sort
    ON public.categories (tenant_id, active, sort_order ASC, id ASC);

ALTER TABLE public.categories ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.categories FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.categories
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.categories FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.categories TO app_runtime;

CREATE TABLE public.product_categories (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    product_id uuid NOT NULL,
    category_id uuid NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_product_categories_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_product_categories_pair UNIQUE (tenant_id, product_id, category_id),
    CONSTRAINT fk_product_categories_tenant_product
        FOREIGN KEY (tenant_id, product_id) REFERENCES public.products(tenant_id, id),
    CONSTRAINT fk_product_categories_tenant_category
        FOREIGN KEY (tenant_id, category_id) REFERENCES public.categories(tenant_id, id)
);

CREATE INDEX idx_product_categories_tenant_category
    ON public.product_categories (tenant_id, category_id, product_id);

CREATE INDEX idx_product_categories_tenant_product
    ON public.product_categories (tenant_id, product_id, category_id);

ALTER TABLE public.product_categories ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_categories FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.product_categories
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.product_categories FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.product_categories TO app_runtime;
