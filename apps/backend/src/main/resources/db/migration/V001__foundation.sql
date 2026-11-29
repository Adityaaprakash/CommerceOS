-- CommerceOS Phase 1B Foundational Migration
-- Executed strictly by `migration_owner` (NOSUPERUSER, NOBYPASSRLS, owns schema `public`).
-- Normal application queries execute as `app_runtime` (DML only, zero schema/DDL ownership).
-- Future Phase 2B SECURITY DEFINER pre-tenant lookups will be owned by `rls_lookup_owner`.
-- Business domain tables (~90 entities) belong to Phase 1C+ and Milestones I/II.

-- Override PostgreSQL global built-in defaults (PUBLIC EXECUTE on functions, PUBLIC USAGE on types)
-- plus schema-scoped defaults for tables/sequences created by migration_owner.
ALTER DEFAULT PRIVILEGES FOR ROLE migration_owner
    REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE migration_owner
    REVOKE USAGE ON TYPES FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE migration_owner IN SCHEMA public
    REVOKE ALL ON TABLES FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE migration_owner IN SCHEMA public
    REVOKE ALL ON SEQUENCES FROM PUBLIC;

-- Lock defaults for future vetted Phase 2B rls_lookup_owner SECURITY DEFINER functions.
SET LOCAL ROLE rls_lookup_owner;
ALTER DEFAULT PRIVILEGES FOR ROLE rls_lookup_owner
    REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE rls_lookup_owner
    REVOKE USAGE ON TYPES FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE rls_lookup_owner IN SCHEMA public
    REVOKE ALL ON TABLES FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE rls_lookup_owner IN SCHEMA public
    REVOKE ALL ON SEQUENCES FROM PUBLIC;
RESET ROLE;
