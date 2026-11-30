-- CommerceOS Phase 2C Security Hardening: Cross-Tenant Audit/Support-Grant Composite FK
-- Enforces at the PostgreSQL layer that when audit_logs.support_grant_id IS NOT NULL,
-- the audit row's tenant_id strictly equals support_grants.target_tenant_id.

ALTER TABLE public.support_grants
    ADD CONSTRAINT uk_support_grants_tenant_id UNIQUE (target_tenant_id, id);

ALTER TABLE public.audit_logs
    DROP CONSTRAINT IF EXISTS fk_audit_logs_support_grant;

ALTER TABLE public.audit_logs
    ADD CONSTRAINT fk_audit_logs_tenant_support_grant
        FOREIGN KEY (tenant_id, support_grant_id)
        REFERENCES public.support_grants(target_tenant_id, id);
