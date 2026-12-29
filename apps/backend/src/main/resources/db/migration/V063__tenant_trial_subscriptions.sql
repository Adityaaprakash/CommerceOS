-- CommerceOS Phase 10A.3: Tenant-Scoped SaaS Trial & Subscription Foundation
-- Forward-only migration executed as migration_owner.
-- Aligns with BR-SAAS-01 (TRIALING 14d default, ACTIVE, PAST_DUE 7d grace default, CANCELLED, EXPIRED)
-- and DATABASE_DESIGN.md (`subscriptions` with partial unique effective row per tenant).
-- Commercial pricing/tier/trial terms remain provisional under R-02; runtime entitlement enforcement
-- stays fail-closed until Phase 10E (`BLOCKED_BY_PENDING_PHASE_10E`).

CREATE TABLE public.subscriptions (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    plan_id uuid NOT NULL REFERENCES public.plans(id),
    state varchar(24) NOT NULL
        CHECK (state IN ('TRIALING', 'ACTIVE', 'PAST_DUE', 'CANCELLED', 'EXPIRED')),
    external_subscription_id varchar(128) NULL,
    period_start timestamptz NOT NULL,
    period_end timestamptz NOT NULL,
    trial_end timestamptz NULL,
    grace_end timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_subscriptions_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT chk_subscriptions_period CHECK (period_end > period_start),
    CONSTRAINT chk_subscriptions_trial_state CHECK (
        (state = 'TRIALING' AND trial_end IS NOT NULL AND trial_end = period_end)
        OR (state <> 'TRIALING')
    ),
    CONSTRAINT chk_subscriptions_grace_state CHECK (
        grace_end IS NULL OR grace_end >= period_end
    )
);

CREATE UNIQUE INDEX uk_subscriptions_single_effective_per_tenant
    ON public.subscriptions (tenant_id)
    WHERE state IN ('TRIALING', 'ACTIVE', 'PAST_DUE');

CREATE INDEX idx_subscriptions_state_trial_end
    ON public.subscriptions (state, trial_end)
    WHERE state = 'TRIALING';

ALTER TABLE public.subscriptions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.subscriptions FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation_policy ON public.subscriptions
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.subscriptions FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.subscriptions TO app_runtime;
