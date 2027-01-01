-- CommerceOS Phase 10D.1: Subscription Lifecycle, Authoritative Pricing Snapshots & Terms History
-- Forward-only migration executed strictly as migration_owner.
-- Preserves V001-V066, existing plan IDs/entitlements, STARTER trial defaults, and FailClosedEntitlementChecker.
-- Adds zero DELETE/TRUNCATE grants to app_runtime.

-- 1. Extend global read-only plans catalog with interval, trial eligibility, provisional flag, and availability window.
ALTER TABLE public.plans
    ADD COLUMN billing_interval varchar(16) NOT NULL DEFAULT 'MONTHLY',
    ADD COLUMN trial_eligible boolean NOT NULL DEFAULT false,
    ADD COLUMN pricing_provisional boolean NOT NULL DEFAULT true,
    ADD COLUMN available_for_new_subscriptions boolean NOT NULL DEFAULT true,
    ADD COLUMN effective_from timestamptz NULL,
    ADD COLUMN effective_until timestamptz NULL,
    ADD CONSTRAINT chk_plans_billing_interval
        CHECK (billing_interval IN ('MONTHLY', 'ANNUAL')),
    ADD CONSTRAINT chk_plans_effective_window
        CHECK (effective_until IS NULL OR effective_from IS NULL OR effective_until > effective_from);

UPDATE public.plans
SET trial_eligible = true
WHERE code = 'STARTER' AND version = 1;

-- 2. Extend tenant-scoped FORCE RLS subscriptions table without recreating it.
ALTER TABLE public.subscriptions
    DROP CONSTRAINT subscriptions_state_check;

ALTER TABLE public.subscriptions
    ADD CONSTRAINT chk_subscriptions_state
        CHECK (state IN ('TRIALING', 'PENDING_AUTHORIZATION', 'ACTIVE', 'PAST_DUE', 'PAUSED', 'CANCELLED', 'EXPIRED')),
    ADD COLUMN plan_code_snapshot varchar(32) NULL,
    ADD COLUMN plan_version_snapshot integer NULL,
    ADD COLUMN billing_interval varchar(16) NOT NULL DEFAULT 'MONTHLY',
    ADD COLUMN currency char(3) NOT NULL DEFAULT 'INR',
    ADD COLUMN unit_price_paise bigint NULL,
    ADD COLUMN tax_rate_bps integer NULL,
    ADD COLUMN pricing_provisional boolean NOT NULL DEFAULT true,
    ADD COLUMN provider varchar(32) NULL,
    ADD COLUMN provider_plan_id varchar(128) NULL,
    ADD COLUMN provider_environment varchar(16) NULL,
    ADD COLUMN provider_status varchar(32) NULL,
    ADD COLUMN pending_operation_id uuid NULL,
    ADD COLUMN pending_plan_id uuid NULL REFERENCES public.plans(id),
    ADD COLUMN last_paid_period_start timestamptz NULL,
    ADD COLUMN last_paid_period_end timestamptz NULL,
    ADD COLUMN last_provider_payment_id varchar(128) NULL,
    ADD COLUMN cancel_at_period_end boolean NOT NULL DEFAULT false,
    ADD COLUMN cancelled_at timestamptz NULL,
    ADD COLUMN expired_at timestamptz NULL,
    ADD COLUMN last_transition_at timestamptz NULL,
    ADD COLUMN last_transition_reason varchar(120) NULL,
    ADD CONSTRAINT chk_subscriptions_plan_version_positive
        CHECK (plan_version_snapshot IS NULL OR plan_version_snapshot >= 1),
    ADD CONSTRAINT chk_subscriptions_billing_interval
        CHECK (billing_interval IN ('MONTHLY', 'ANNUAL')),
    ADD CONSTRAINT chk_subscriptions_currency_inr
        CHECK (currency = 'INR'),
    ADD CONSTRAINT chk_subscriptions_unit_price_non_negative
        CHECK (unit_price_paise IS NULL OR unit_price_paise >= 0),
    ADD CONSTRAINT chk_subscriptions_tax_rate_bps
        CHECK (tax_rate_bps IS NULL OR (tax_rate_bps >= 0 AND tax_rate_bps <= 10000)),
    ADD CONSTRAINT chk_subscriptions_provider
        CHECK (provider IS NULL OR provider IN ('RAZORPAY')),
    ADD CONSTRAINT chk_subscriptions_provider_env
        CHECK (provider_environment IS NULL OR provider_environment IN ('TEST', 'LIVE')),
    ADD CONSTRAINT chk_subscriptions_external_requires_provider
        CHECK (external_subscription_id IS NULL OR provider IS NOT NULL),
    ADD CONSTRAINT chk_subscriptions_last_paid_period
        CHECK (last_paid_period_end IS NULL OR last_paid_period_start IS NULL OR last_paid_period_end > last_paid_period_start);

-- Backfill immutable snapshot fields for any pre-existing subscriptions from public.plans.
-- Iterates per tenant under active FORCE RLS without disabling or weakening row-level security.
DO $$
DECLARE
    t_row record;
BEGIN
    FOR t_row IN SELECT id FROM public.tenants LOOP
        PERFORM set_config('app.tenant_id', t_row.id::text, true);
        UPDATE public.subscriptions s
        SET plan_code_snapshot = p.code,
            plan_version_snapshot = p.version,
            billing_interval = p.billing_interval,
            currency = p.currency,
            unit_price_paise = p.monthly_price_paise,
            pricing_provisional = p.pricing_provisional,
            last_transition_at = COALESCE(s.last_transition_at, s.updated_at),
            last_transition_reason = COALESCE(s.last_transition_reason, 'LEGACY_BACKFILL')
        FROM public.plans p
        WHERE s.tenant_id = t_row.id
          AND p.id = s.plan_id
          AND s.plan_code_snapshot IS NULL;
    END LOOP;
    PERFORM set_config('app.tenant_id', '', true);
END $$;

-- Expand single-effective-row uniqueness to cover PENDING_AUTHORIZATION and PAUSED.
DROP INDEX public.uk_subscriptions_single_effective_per_tenant;

CREATE UNIQUE INDEX uk_subscriptions_single_effective_per_tenant
    ON public.subscriptions (tenant_id)
    WHERE state IN ('TRIALING', 'PENDING_AUTHORIZATION', 'ACTIVE', 'PAST_DUE', 'PAUSED');

-- Global provider subscription identity must never collide or be reassociated across tenants.
CREATE UNIQUE INDEX uk_subscriptions_provider_external_id
    ON public.subscriptions (provider, external_subscription_id)
    WHERE external_subscription_id IS NOT NULL;

CREATE INDEX idx_subscriptions_pending_auth
    ON public.subscriptions (tenant_id, updated_at ASC)
    WHERE state = 'PENDING_AUTHORIZATION';

-- 3. Immutable append-only pricing and lifecycle snapshot history (never retroactively edited).
CREATE TABLE public.subscription_terms_history (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    subscription_id uuid NOT NULL,
    event_kind varchar(32) NOT NULL
        CHECK (event_kind IN (
            'TRIAL_STARTED',
            'CONVERSION_INITIATED',
            'ACTIVATED',
            'RENEWED',
            'PLAN_CHANGED',
            'PAST_DUE',
            'PAUSED',
            'RESUMED',
            'CANCELLED',
            'EXPIRED'
        )),
    plan_id uuid NOT NULL REFERENCES public.plans(id),
    plan_code varchar(32) NOT NULL,
    plan_version integer NOT NULL CHECK (plan_version >= 1),
    billing_interval varchar(16) NOT NULL CHECK (billing_interval IN ('MONTHLY', 'ANNUAL')),
    currency char(3) NOT NULL CHECK (currency = 'INR'),
    base_amount_paise bigint NOT NULL CHECK (base_amount_paise >= 0),
    pricing_provisional boolean NOT NULL DEFAULT true,
    period_start timestamptz NOT NULL,
    period_end timestamptz NOT NULL,
    previous_state varchar(24) NULL
        CHECK (previous_state IS NULL OR previous_state IN ('TRIALING', 'PENDING_AUTHORIZATION', 'ACTIVE', 'PAST_DUE', 'PAUSED', 'CANCELLED', 'EXPIRED')),
    new_state varchar(24) NOT NULL
        CHECK (new_state IN ('TRIALING', 'PENDING_AUTHORIZATION', 'ACTIVE', 'PAST_DUE', 'PAUSED', 'CANCELLED', 'EXPIRED')),
    provider_event_ref varchar(128) NULL,
    actor_type varchar(32) NOT NULL,
    actor_id varchar(128) NOT NULL,
    reason varchar(160) NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_subscription_terms_history_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_subscription_terms_history_subscription
        FOREIGN KEY (tenant_id, subscription_id)
        REFERENCES public.subscriptions(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_subscription_terms_history_period CHECK (period_end > period_start)
);

CREATE INDEX idx_subscription_terms_history_sub_created
    ON public.subscription_terms_history (tenant_id, subscription_id, created_at DESC, id DESC);

ALTER TABLE public.subscription_terms_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.subscription_terms_history FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation_policy ON public.subscription_terms_history
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.subscription_terms_history FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.subscription_terms_history TO app_runtime;
