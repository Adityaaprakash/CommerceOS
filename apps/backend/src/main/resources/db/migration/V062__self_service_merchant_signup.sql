-- CommerceOS Phase 10A.1: Self-Service Merchant Signup Intents & Idempotency Actor Binding
-- Forward-only migration executed as migration_owner.
-- Note: `merchant_signup_intents` is a global pre-tenant table (no `tenant_id`) because signup
-- intents are recorded before any tenant exists and before subdomain reservation occurs.

CREATE TABLE public.merchant_signup_intents (
    id uuid PRIMARY KEY,
    merchant_user_id uuid NOT NULL REFERENCES public.merchant_users(id),
    normalized_subdomain varchar(63) NOT NULL,
    store_display_name varchar(120) NOT NULL,
    terms_accepted_at timestamptz NOT NULL,
    signup_key_hash char(64) NOT NULL,
    status varchar(32) NOT NULL
        CHECK (status IN ('PENDING_VERIFICATION', 'COMPLETED', 'EXPIRED', 'SUPERSEDED')),
    provisioned_tenant_id uuid NULL REFERENCES public.tenants(id),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_merchant_signup_intents_key_hash UNIQUE (signup_key_hash),
    CONSTRAINT chk_merchant_signup_intents_subdomain_format CHECK (
        normalized_subdomain = lower(btrim(normalized_subdomain))
        AND length(normalized_subdomain) BETWEEN 3 AND 63
        AND normalized_subdomain ~ '^[a-z0-9](?:[a-z0-9-]{1,61}[a-z0-9])$'
    ),
    CONSTRAINT chk_merchant_signup_intents_store_name CHECK (
        length(btrim(store_display_name)) BETWEEN 2 AND 120
    ),
    CONSTRAINT chk_merchant_signup_intents_expiry CHECK (expires_at > created_at),
    CONSTRAINT chk_merchant_signup_intents_completed_tenant CHECK (
        (status = 'COMPLETED' AND provisioned_tenant_id IS NOT NULL)
        OR (status <> 'COMPLETED' AND provisioned_tenant_id IS NULL)
    )
);

CREATE INDEX idx_merchant_signup_intents_user_status
    ON public.merchant_signup_intents (merchant_user_id, status, expires_at);

CREATE INDEX idx_merchant_signup_intents_subdomain_status
    ON public.merchant_signup_intents (normalized_subdomain, status);

ALTER TABLE public.platform_idempotency_records
    ADD COLUMN actor_user_id uuid NULL REFERENCES public.merchant_users(id);

REVOKE ALL ON TABLE public.merchant_signup_intents FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.merchant_signup_intents TO app_runtime;
