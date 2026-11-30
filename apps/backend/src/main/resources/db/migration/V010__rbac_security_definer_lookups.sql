-- CommerceOS Phase 2C: Narrow Pre-Tenant SECURITY DEFINER Membership & Invitation Lookups
-- Owned by NOLOGIN rls_lookup_owner with column-restricted SELECT grants and role-specific RLS policies.

GRANT SELECT (id, slug, name, status)
    ON TABLE public.tenants TO rls_lookup_owner;
GRANT SELECT (id, tenant_id, merchant_user_id, system_role, extra_permissions, status)
    ON TABLE public.memberships TO rls_lookup_owner;
GRANT SELECT (id, tenant_id, normalized_email, system_role, token_hash, status, expires_at)
    ON TABLE public.staff_invitations TO rls_lookup_owner;

-- Narrow read-only RLS policies scoped strictly to rls_lookup_owner (never applies to app_runtime).
CREATE POLICY membership_rls_lookup_select ON public.memberships
    FOR SELECT
    TO rls_lookup_owner
    USING (true);

CREATE POLICY staff_invitation_rls_lookup_select ON public.staff_invitations
    FOR SELECT
    TO rls_lookup_owner
    USING (true);

SET LOCAL ROLE rls_lookup_owner;

CREATE FUNCTION public.list_merchant_memberships(p_merchant_user_id uuid)
RETURNS TABLE (
    tenant_id uuid,
    slug varchar(63),
    name varchar(120),
    system_role varchar(24),
    extra_permissions text[],
    status varchar(24)
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT
        m.tenant_id AS tenant_id,
        t.slug AS slug,
        t.name AS name,
        m.system_role AS system_role,
        m.extra_permissions AS extra_permissions,
        m.status AS status
    FROM public.memberships m
    INNER JOIN public.tenants t ON t.id = m.tenant_id
    WHERE p_merchant_user_id IS NOT NULL
      AND m.merchant_user_id = p_merchant_user_id
      AND m.status = 'ACTIVE'
      AND t.status IN ('ACTIVE', 'RESTRICTED')
    ORDER BY t.slug ASC;
$$;

CREATE FUNCTION public.resolve_staff_invitation(p_token_hash text)
RETURNS TABLE (
    tenant_id uuid,
    invitation_id uuid,
    email varchar(320),
    system_role varchar(24),
    expires_at timestamptz
)
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT
        si.tenant_id AS tenant_id,
        si.id AS invitation_id,
        si.normalized_email AS email,
        si.system_role AS system_role,
        si.expires_at AS expires_at
    FROM public.staff_invitations si
    INNER JOIN public.tenants t ON t.id = si.tenant_id
    WHERE p_token_hash IS NOT NULL
      AND p_token_hash ~ '^[0-9a-f]{64}$'
      AND si.token_hash = p_token_hash
      AND si.status = 'PENDING'
      AND si.expires_at > now()
      AND t.status IN ('ACTIVE', 'RESTRICTED')
    LIMIT 1;
$$;

REVOKE ALL ON FUNCTION public.list_merchant_memberships(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.list_merchant_memberships(uuid) TO app_runtime;

REVOKE ALL ON FUNCTION public.resolve_staff_invitation(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.resolve_staff_invitation(text) TO app_runtime;

RESET ROLE;
