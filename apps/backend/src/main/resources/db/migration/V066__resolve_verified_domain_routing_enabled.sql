-- CommerceOS Phase 10C.3: Expose authoritative routing_enabled flag from resolve_verified_domain
-- Executed as migration_owner (holds INHERIT FALSE membership in NOLOGIN rls_lookup_owner).
-- Preserves V001-V065, least-privilege SECURITY DEFINER search_path, and 81 FORCE RLS tables.

SET LOCAL ROLE rls_lookup_owner;

DROP FUNCTION public.resolve_verified_domain(text);

CREATE FUNCTION public.resolve_verified_domain(p_host text)
RETURNS TABLE (
    tenant_id uuid,
    tenant_slug varchar(63),
    tenant_status varchar(24),
    storefront_published boolean,
    normalized_host varchar(253),
    domain_type varchar(16),
    domain_status varchar(24),
    tls_status varchar(24),
    routing_enabled boolean
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT
        t.id AS tenant_id,
        t.slug AS tenant_slug,
        t.status AS tenant_status,
        t.storefront_published AS storefront_published,
        d.normalized_host AS normalized_host,
        d.domain_type AS domain_type,
        d.status AS domain_status,
        d.tls_status AS tls_status,
        d.routing_enabled AS routing_enabled
    FROM public.tenant_domains d
    INNER JOIN public.tenants t ON t.id = d.tenant_id
    WHERE p_host IS NOT NULL
      AND btrim(p_host) <> ''
      AND d.normalized_host = lower(btrim(p_host))
      AND d.status = 'VERIFIED'
    LIMIT 1;
$$;

REVOKE ALL ON FUNCTION public.resolve_verified_domain(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_verified_domain(text) TO app_runtime;

RESET ROLE;
