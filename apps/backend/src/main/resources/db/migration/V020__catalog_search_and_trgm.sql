-- CommerceOS Phase 3C: PostgreSQL Full-Text Search (simple config), pg_trgm Indexes & Backfill
-- Forward-only migration executed strictly as migration_owner.

CREATE EXTENSION IF NOT EXISTS pg_trgm SCHEMA public;

CREATE INDEX idx_products_search_vector
    ON public.products USING GIN (search_vector);

CREATE INDEX idx_products_title_trgm
    ON public.products USING GIN (lower(title) gin_trgm_ops)
    WHERE status = 'PUBLISHED';

CREATE INDEX idx_product_variants_sku_trgm
    ON public.product_variants USING GIN (lower(sku) gin_trgm_ops)
    WHERE active = true;

-- Safe per-tenant search_vector backfill respecting FORCE ROW LEVEL SECURITY on catalog tables.
DO $$
DECLARE
    t_rec record;
BEGIN
    FOR t_rec IN SELECT id FROM public.tenants LOOP
        PERFORM set_config('app.tenant_id', t_rec.id::text, true);
        UPDATE public.products p
           SET search_vector =
               setweight(to_tsvector('simple', coalesce(p.title, '')), 'A')
               || setweight(
                   to_tsvector(
                       'simple',
                       coalesce((
                           SELECT string_agg(pv.sku, ' ')
                           FROM public.product_variants pv
                           WHERE pv.tenant_id = p.tenant_id
                             AND pv.product_id = p.id
                             AND pv.active = true
                       ), '')
                   ),
                   'A'
               )
               || setweight(
                   to_tsvector(
                       'simple',
                       coalesce((
                           SELECT string_agg(c.title, ' ')
                           FROM public.product_categories pc
                           JOIN public.categories c
                             ON c.tenant_id = pc.tenant_id
                            AND c.id = pc.category_id
                           WHERE pc.tenant_id = p.tenant_id
                             AND pc.product_id = p.id
                       ), '')
                   ),
                   'B'
               )
               || setweight(
                   to_tsvector(
                       'simple',
                       coalesce((
                           SELECT string_agg(a.label || ' ' || av.label, ' ')
                           FROM public.product_attribute_values pav
                           JOIN public.attributes a
                             ON a.tenant_id = pav.tenant_id
                            AND a.id = pav.attribute_id
                           JOIN public.attribute_values av
                             ON av.tenant_id = pav.tenant_id
                            AND av.attribute_id = pav.attribute_id
                            AND av.id = pav.attribute_value_id
                           WHERE pav.tenant_id = p.tenant_id
                             AND pav.product_id = p.id
                       ), '')
                   ),
                   'B'
               )
               || setweight(to_tsvector('simple', coalesce(p.description, '')), 'C')
         WHERE p.tenant_id = t_rec.id;
    END LOOP;
    PERFORM set_config('app.tenant_id', '', true);
END $$;
