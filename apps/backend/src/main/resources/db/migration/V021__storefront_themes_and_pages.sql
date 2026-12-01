-- CommerceOS Phase 3C: Storefront Themes, Pages, Page Sections & Domain-Neutral Tenant Backfill
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.themes (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    preset_code varchar(64) NOT NULL,
    revision bigint NOT NULL
        CHECK (revision >= 1),
    status varchar(24) NOT NULL
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    settings jsonb NOT NULL
        CHECK (jsonb_typeof(settings) = 'object' AND octet_length(settings::text) <= 65536),
    published_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_themes_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_themes_tenant_revision UNIQUE (tenant_id, revision),
    CONSTRAINT chk_themes_preset_format CHECK (
        preset_code ~ '^[A-Z0-9][A-Z0-9_-]{1,62}[A-Z0-9]$'
    ),
    CONSTRAINT chk_themes_published_at CHECK (
        status <> 'PUBLISHED' OR published_at IS NOT NULL
    )
);

CREATE UNIQUE INDEX uk_themes_single_published
    ON public.themes (tenant_id)
    WHERE status = 'PUBLISHED';

ALTER TABLE public.themes ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.themes FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.themes
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.themes FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.themes TO app_runtime;

CREATE TABLE public.pages (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    slug varchar(160) NOT NULL,
    revision_id uuid NULL,
    title varchar(160) NOT NULL,
    seo jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(seo) = 'object' AND octet_length(seo::text) <= 16384),
    body_text varchar(10000) NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    published_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_pages_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_pages_tenant_theme_revision
        FOREIGN KEY (tenant_id, revision_id) REFERENCES public.themes(tenant_id, id),
    CONSTRAINT chk_pages_slug_format CHECK (
        slug = lower(btrim(slug))
        AND length(slug) BETWEEN 2 AND 160
        AND slug ~ '^[a-z0-9]+(?:-[a-z0-9]+)*$'
    ),
    CONSTRAINT chk_pages_title_non_blank CHECK (
        length(btrim(title)) BETWEEN 1 AND 160
    ),
    CONSTRAINT chk_pages_published_at CHECK (
        status <> 'PUBLISHED' OR published_at IS NOT NULL
    )
);

-- Enforce unique page slugs for both revision-scoped and unrevisioned rows, plus single PUBLISHED per slug.
CREATE UNIQUE INDEX uk_pages_tenant_rev_slug
    ON public.pages (tenant_id, revision_id, slug)
    WHERE revision_id IS NOT NULL;

CREATE UNIQUE INDEX uk_pages_tenant_unscoped_slug
    ON public.pages (tenant_id, slug)
    WHERE revision_id IS NULL;

CREATE UNIQUE INDEX uk_pages_tenant_single_published_slug
    ON public.pages (tenant_id, slug)
    WHERE status = 'PUBLISHED';

CREATE INDEX idx_pages_tenant_status
    ON public.pages (tenant_id, status, slug);

ALTER TABLE public.pages ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.pages FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.pages
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.pages FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.pages TO app_runtime;

CREATE TABLE public.page_sections (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    page_id uuid NOT NULL,
    type varchar(40) NOT NULL
        CHECK (type IN ('ANNOUNCEMENT', 'HERO', 'FEATURED_COLLECTIONS', 'NEW_ARRIVALS', 'TRUST_POLICY_STRIP', 'FOOTER')),
    position integer NOT NULL
        CHECK (position >= 0),
    props jsonb NOT NULL
        CHECK (jsonb_typeof(props) = 'object' AND octet_length(props::text) <= 32768),
    schema_version integer NOT NULL DEFAULT 1
        CHECK (schema_version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_page_sections_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_page_sections_page_pos UNIQUE (tenant_id, page_id, position) DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT fk_page_sections_tenant_page
        FOREIGN KEY (tenant_id, page_id) REFERENCES public.pages(tenant_id, id)
);

CREATE INDEX idx_page_sections_tenant_page_pos
    ON public.page_sections (tenant_id, page_id, position ASC, id ASC);

ALTER TABLE public.page_sections ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.page_sections FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.page_sections
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.page_sections FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.page_sections TO app_runtime;

-- Safe domain-neutral backfill for pre-existing tenants without any themes row.
-- Legal/policy pages remain DRAFT until merchant-verified content is authored.
DO $$
DECLARE
    t_rec record;
    v_theme_id uuid;
    v_home_id uuid;
    v_now timestamptz := clock_timestamp();
BEGIN
    FOR t_rec IN
        SELECT id, name
        FROM public.tenants t
        WHERE NOT EXISTS (SELECT 1 FROM public.themes th WHERE th.tenant_id = t.id)
    LOOP
        PERFORM set_config('app.tenant_id', t_rec.id::text, true);
        v_theme_id := (
            substr(md5(t_rec.id::text || ':theme:1'), 1, 8) || '-' ||
            substr(md5(t_rec.id::text || ':theme:1'), 9, 4) || '-' ||
            '4' || substr(md5(t_rec.id::text || ':theme:1'), 14, 3) || '-' ||
            'a' || substr(md5(t_rec.id::text || ':theme:1'), 18, 3) || '-' ||
            substr(md5(t_rec.id::text || ':theme:1'), 21, 12)
        )::uuid;
        v_home_id := (
            substr(md5(t_rec.id::text || ':page:home:1'), 1, 8) || '-' ||
            substr(md5(t_rec.id::text || ':page:home:1'), 9, 4) || '-' ||
            '4' || substr(md5(t_rec.id::text || ':page:home:1'), 14, 3) || '-' ||
            'a' || substr(md5(t_rec.id::text || ':page:home:1'), 18, 3) || '-' ||
            substr(md5(t_rec.id::text || ':page:home:1'), 21, 12)
        )::uuid;

        INSERT INTO public.themes (
            id, tenant_id, preset_code, revision, status, settings, published_at, version, created_at, updated_at
        ) VALUES (
            v_theme_id,
            t_rec.id,
            'EDITORIAL_DEFAULT',
            1,
            'PUBLISHED',
            jsonb_build_object(
                'brandName', t_rec.name,
                'accentColor', '#171717',
                'onAccentColor', '#FFFFFF',
                'fontPreset', 'GEIST',
                'layoutPreset', 'EDITORIAL',
                'navigation', jsonb_build_array(
                    jsonb_build_object('label', 'Shop', 'href', '/products'),
                    jsonb_build_object('label', 'Collections', 'href', '/collections')
                ),
                'footer', jsonb_build_object(
                    'tagline', 'Curated commerce storefront',
                    'showPolicyLinks', true
                )
            ),
            v_now,
            1,
            v_now,
            v_now
        );

        INSERT INTO public.pages (
            id, tenant_id, slug, revision_id, title, seo, body_text, status, published_at, version, created_at, updated_at
        ) VALUES (
            v_home_id,
            t_rec.id,
            'home',
            v_theme_id,
            t_rec.name,
            jsonb_build_object('title', t_rec.name, 'description', 'Storefront catalog and collections'),
            NULL,
            'PUBLISHED',
            v_now,
            1,
            v_now,
            v_now
        );

        INSERT INTO public.page_sections (id, tenant_id, page_id, type, position, props, schema_version, created_at, updated_at)
        VALUES
            (
                (substr(md5(v_home_id::text || ':0'), 1, 8) || '-' || substr(md5(v_home_id::text || ':0'), 9, 4) || '-4' || substr(md5(v_home_id::text || ':0'), 14, 3) || '-a' || substr(md5(v_home_id::text || ':0'), 18, 3) || '-' || substr(md5(v_home_id::text || ':0'), 21, 12))::uuid,
                t_rec.id, v_home_id, 'ANNOUNCEMENT', 0,
                jsonb_build_object('text', 'Welcome to ' || t_rec.name, 'href', '/products'), 1, v_now, v_now
            ),
            (
                (substr(md5(v_home_id::text || ':1'), 1, 8) || '-' || substr(md5(v_home_id::text || ':1'), 9, 4) || '-4' || substr(md5(v_home_id::text || ':1'), 14, 3) || '-a' || substr(md5(v_home_id::text || ':1'), 18, 3) || '-' || substr(md5(v_home_id::text || ':1'), 21, 12))::uuid,
                t_rec.id, v_home_id, 'HERO', 1,
                jsonb_build_object('heading', t_rec.name, 'subheading', 'Explore featured arrivals and curated collections.', 'ctaLabel', 'Browse Catalog', 'ctaHref', '/products'), 1, v_now, v_now
            ),
            (
                (substr(md5(v_home_id::text || ':2'), 1, 8) || '-' || substr(md5(v_home_id::text || ':2'), 9, 4) || '-4' || substr(md5(v_home_id::text || ':2'), 14, 3) || '-a' || substr(md5(v_home_id::text || ':2'), 18, 3) || '-' || substr(md5(v_home_id::text || ':2'), 21, 12))::uuid,
                t_rec.id, v_home_id, 'FEATURED_COLLECTIONS', 2,
                jsonb_build_object('heading', 'Featured Collections', 'maxItems', 4), 1, v_now, v_now
            ),
            (
                (substr(md5(v_home_id::text || ':3'), 1, 8) || '-' || substr(md5(v_home_id::text || ':3'), 9, 4) || '-4' || substr(md5(v_home_id::text || ':3'), 14, 3) || '-a' || substr(md5(v_home_id::text || ':3'), 18, 3) || '-' || substr(md5(v_home_id::text || ':3'), 21, 12))::uuid,
                t_rec.id, v_home_id, 'NEW_ARRIVALS', 3,
                jsonb_build_object('heading', 'New Arrivals', 'maxItems', 8), 1, v_now, v_now
            ),
            (
                (substr(md5(v_home_id::text || ':4'), 1, 8) || '-' || substr(md5(v_home_id::text || ':4'), 9, 4) || '-4' || substr(md5(v_home_id::text || ':4'), 14, 3) || '-a' || substr(md5(v_home_id::text || ':4'), 18, 3) || '-' || substr(md5(v_home_id::text || ':4'), 21, 12))::uuid,
                t_rec.id, v_home_id, 'TRUST_POLICY_STRIP', 4,
                jsonb_build_object('items', jsonb_build_array('Transparent Pricing', 'Verified Checkout')), 1, v_now, v_now
            ),
            (
                (substr(md5(v_home_id::text || ':5'), 1, 8) || '-' || substr(md5(v_home_id::text || ':5'), 9, 4) || '-4' || substr(md5(v_home_id::text || ':5'), 14, 3) || '-a' || substr(md5(v_home_id::text || ':5'), 18, 3) || '-' || substr(md5(v_home_id::text || ':5'), 21, 12))::uuid,
                t_rec.id, v_home_id, 'FOOTER', 5,
                jsonb_build_object('copyright', t_rec.name), 1, v_now, v_now
            );
    END LOOP;
    PERFORM set_config('app.tenant_id', '', true);
END $$;
