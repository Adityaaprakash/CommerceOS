-- CommerceOS Phase 2B: Tenant Foreign Keys & Fail-Closed PostgreSQL FORCE ROW LEVEL SECURITY
-- Forward-only migration executed as migration_owner.

-- Attach authoritative tenant foreign keys to existing Phase 1C/2A tenant-scoped tables.
ALTER TABLE public.audit_logs
    ADD CONSTRAINT fk_audit_logs_tenant FOREIGN KEY (tenant_id) REFERENCES public.tenants(id);

ALTER TABLE public.outbox_events
    ADD CONSTRAINT fk_outbox_events_tenant FOREIGN KEY (tenant_id) REFERENCES public.tenants(id);

ALTER TABLE public.shopper_identities
    ADD CONSTRAINT fk_shopper_identities_tenant FOREIGN KEY (tenant_id) REFERENCES public.tenants(id);

ALTER TABLE public.shopper_sessions
    ADD CONSTRAINT fk_shopper_sessions_tenant FOREIGN KEY (tenant_id) REFERENCES public.tenants(id);

ALTER TABLE public.shopper_verification_tokens
    ADD CONSTRAINT fk_shopper_verification_tokens_tenant FOREIGN KEY (tenant_id) REFERENCES public.tenants(id);

-- Enforce fail-closed FORCE ROW LEVEL SECURITY across every tenant-scoped table.
-- Without transaction-scoped set_config('app.tenant_id', '<uuid>', true), NULLIF(..., '')::uuid
-- evaluates to NULL so SELECT/UPDATE return zero rows and INSERT/UPDATE fail RLS WITH CHECK.

ALTER TABLE public.tenant_settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tenant_settings FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.tenant_settings
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE public.onboarding_states ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.onboarding_states FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.onboarding_states
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE public.shopper_identities ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shopper_identities FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shopper_identities
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE public.shopper_sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shopper_sessions FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shopper_sessions
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE public.shopper_verification_tokens ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shopper_verification_tokens FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shopper_verification_tokens
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE public.audit_logs ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.audit_logs FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.audit_logs
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

ALTER TABLE public.outbox_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.outbox_events FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.outbox_events
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);
