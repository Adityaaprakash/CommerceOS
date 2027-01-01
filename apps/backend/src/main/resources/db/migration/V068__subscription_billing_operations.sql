-- CommerceOS Phase 10D.2: Isolated Platform Subscription Billing Operations & Initiation Leases
-- Forward-only migration executed strictly as migration_owner.
-- Completely isolated from merchant commerce payment_attempts / payment_connections.
-- Enforces FORCE RLS, single active billing operation per tenant, global external_subscription_id
-- uniqueness, and zero DELETE/TRUNCATE grants to app_runtime.

CREATE TABLE public.subscription_billing_operations (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    subscription_id uuid NULL,
    operation_key varchar(128) NOT NULL
        CHECK (length(btrim(operation_key)) BETWEEN 1 AND 128),
    request_hash char(64) NOT NULL
        CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    operation_kind varchar(32) NOT NULL
        CHECK (operation_kind IN ('INITIATE_SUBSCRIPTION', 'CHANGE_PLAN', 'CANCEL_SUBSCRIPTION')),
    target_plan_id uuid NOT NULL REFERENCES public.plans(id),
    target_plan_code varchar(32) NOT NULL,
    target_plan_version integer NOT NULL CHECK (target_plan_version >= 1),
    billing_interval varchar(16) NOT NULL CHECK (billing_interval IN ('MONTHLY', 'ANNUAL')),
    currency char(3) NOT NULL CHECK (currency = 'INR'),
    unit_price_paise bigint NOT NULL CHECK (unit_price_paise >= 0),
    pricing_provisional boolean NOT NULL DEFAULT true,
    provider varchar(32) NOT NULL CHECK (provider IN ('RAZORPAY')),
    provider_environment varchar(16) NOT NULL CHECK (provider_environment IN ('TEST', 'LIVE')),
    provider_plan_id varchar(128) NOT NULL
        CHECK (length(btrim(provider_plan_id)) BETWEEN 1 AND 128),
    external_subscription_id varchar(128) NULL,
    provider_status varchar(32) NULL,
    authorization_url varchar(512) NULL,
    status varchar(32) NOT NULL
        CHECK (status IN (
            'INITIATING',
            'AWAITING_AUTHORIZATION',
            'CONFIRMED',
            'REJECTED',
            'OUTCOME_UNKNOWN',
            'RECONCILIATION_REQUIRED'
        )),
    uncertainty_reason varchar(64) NULL,
    failure_code varchar(64) NULL,
    failure_detail varchar(240) NULL,
    lease_owner varchar(64) NULL,
    lease_until timestamptz NULL,
    lease_generation bigint NOT NULL DEFAULT 0 CHECK (lease_generation >= 0),
    initiated_by_user_id uuid NOT NULL REFERENCES public.merchant_users(id),
    expires_at timestamptz NULL,
    completed_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_sub_billing_ops_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_sub_billing_ops_tenant_key UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_sub_billing_ops_subscription
        FOREIGN KEY (tenant_id, subscription_id)
        REFERENCES public.subscriptions(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_sub_billing_ops_lease
        CHECK (
            (status = 'INITIATING' AND lease_owner IS NOT NULL AND lease_until IS NOT NULL)
            OR (status <> 'INITIATING')
        ),
    CONSTRAINT chk_sub_billing_ops_timestamps
        CHECK (updated_at >= created_at)
);

CREATE UNIQUE INDEX uk_sub_billing_ops_single_active
    ON public.subscription_billing_operations (tenant_id)
    WHERE status IN ('INITIATING', 'AWAITING_AUTHORIZATION', 'OUTCOME_UNKNOWN', 'RECONCILIATION_REQUIRED');

CREATE UNIQUE INDEX uk_sub_billing_ops_ext_sub_id
    ON public.subscription_billing_operations (provider, external_subscription_id)
    WHERE external_subscription_id IS NOT NULL;

CREATE INDEX idx_sub_billing_ops_reconcile
    ON public.subscription_billing_operations (status, updated_at ASC, id ASC)
    WHERE status IN ('INITIATING', 'OUTCOME_UNKNOWN', 'RECONCILIATION_REQUIRED');

ALTER TABLE public.subscription_billing_operations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.subscription_billing_operations FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation_policy ON public.subscription_billing_operations
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.subscription_billing_operations FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.subscription_billing_operations TO app_runtime;
