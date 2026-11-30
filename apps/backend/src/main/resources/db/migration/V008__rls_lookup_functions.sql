-- CommerceOS Phase 2B: Narrow Pre-Tenant SECURITY DEFINER Domain Lookup Owned by rls_lookup_owner
-- Executed as migration_owner (which holds INHERIT FALSE membership in NOLOGIN rls_lookup_owner).

GRANT SELECT ON TABLE public.tenants, public.tenant_domains TO rls_lookup_owner;

SET LOCAL ROLE rls_lookup_owner;

CREATE FUNCTION public.resolve_verified_domain(p_host text)
RETURNS TABLE (
    tenant_id uuid,
    tenant_slug varchar(63),
    tenant_status varchar(24),
    storefront_published boolean,
    normalized_host varchar(253),
    domain_type varchar(16),
    domain_status varchar(24),
    tls_status varchar(24)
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
        d.tls_status AS tls_status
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
