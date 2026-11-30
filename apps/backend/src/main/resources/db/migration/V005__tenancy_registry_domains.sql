-- CommerceOS Phase 2B: Multi-Tenancy Registry, Domains, Settings, Onboarding & Idempotency
-- Forward-only migration executed as migration_owner.

CREATE TABLE public.tenants (
    id uuid PRIMARY KEY,
    slug varchar(63) NOT NULL,
    name varchar(120) NOT NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('PROVISIONING', 'ACTIVE', 'RESTRICTED', 'SUSPENDED', 'ARCHIVED')),
    storefront_published boolean NOT NULL DEFAULT false,
    timezone varchar(64) NOT NULL DEFAULT 'Asia/Kolkata',
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    provision_key varchar(128) NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_tenants_slug UNIQUE (slug),
    CONSTRAINT uk_tenants_provision_key UNIQUE (provision_key),
    CONSTRAINT chk_tenants_slug_format CHECK (
        slug = lower(btrim(slug))
        AND length(slug) BETWEEN 3 AND 63
        AND slug ~ '^[a-z0-9](?:[a-z0-9-]{1,61}[a-z0-9])$'
    )
);

CREATE TABLE public.reserved_subdomains (
    slug varchar(63) PRIMARY KEY,
    original_tenant_id uuid NULL REFERENCES public.tenants(id),
    reserved_reason varchar(64) NOT NULL
        CHECK (reserved_reason IN ('PLATFORM_RESERVED', 'TENANT_ACTIVE', 'TENANT_ARCHIVED')),
    recoverable_via_kyc boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT chk_reserved_subdomains_slug_format CHECK (
        slug = lower(btrim(slug))
        AND length(slug) BETWEEN 3 AND 63
        AND slug ~ '^[a-z0-9](?:[a-z0-9-]{1,61}[a-z0-9])$'
    )
);

INSERT INTO public.reserved_subdomains (
    slug, original_tenant_id, reserved_reason, recoverable_via_kyc, created_at, updated_at
) VALUES
    ('www', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('api', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('admin', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('app', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('auth', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('mail', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('noreply', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('cdn', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('static', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('assets', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('docs', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('help', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('support', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('status', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('billing', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('webhooks', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('internal', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('platform', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('shop', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('store', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('storefront', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('checkout', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('merchant', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('commerceos', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('health', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('oauth', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('sso', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('smtp', NULL, 'PLATFORM_RESERVED', false, now(), now()),
    ('ftp', NULL, 'PLATFORM_RESERVED', false, now(), now())
ON CONFLICT (slug) DO NOTHING;

CREATE TABLE public.tenant_domains (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    normalized_host varchar(253) NOT NULL,
    domain_type varchar(16) NOT NULL
        CHECK (domain_type IN ('SUBDOMAIN', 'CUSTOM')),
    challenge_hash char(64) NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('PENDING', 'VERIFIED', 'DISCONNECTED')),
    verified_at timestamptz NULL,
    tls_status varchar(24) NOT NULL
        CHECK (tls_status IN ('PENDING', 'PROVISIONING', 'ACTIVE', 'FAILED', 'REVOKED')),
    primary_flag boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_tenant_domains_host UNIQUE (normalized_host),
    CONSTRAINT chk_tenant_domains_host_norm CHECK (
        normalized_host = lower(btrim(normalized_host))
        AND length(normalized_host) BETWEEN 3 AND 253
    )
);

CREATE UNIQUE INDEX uk_tenant_domains_primary_verified
    ON public.tenant_domains (tenant_id)
    WHERE primary_flag AND status = 'VERIFIED';

CREATE INDEX idx_tenant_domains_tenant_status
    ON public.tenant_domains (tenant_id, status);

CREATE TABLE public.tenant_settings (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    legal_name varchar(160) NULL,
    support_email varchar(320) NULL,
    support_phone varchar(32) NULL,
    grievance_officer_name varchar(120) NULL,
    grievance_officer_contact varchar(320) NULL,
    gst_registration_type varchar(24) NOT NULL DEFAULT 'UNREGISTERED'
        CHECK (gst_registration_type IN ('UNREGISTERED', 'REGULAR', 'COMPOSITION')),
    gstin varchar(15) NULL,
    registered_state_code varchar(8) NULL,
    tax_inclusive_pricing boolean NOT NULL DEFAULT true,
    fiscal_series varchar(16) NOT NULL DEFAULT 'MAIN',
    shipping_settings_version bigint NOT NULL DEFAULT 1
        CHECK (shipping_settings_version >= 1),
    brand_defaults jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_tenant_settings_tenant UNIQUE (tenant_id),
    CONSTRAINT uk_tenant_settings_tenant_id UNIQUE (tenant_id, id)
);

CREATE TABLE public.onboarding_states (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    checklist jsonb NOT NULL DEFAULT '{}'::jsonb,
    test_checkout_verified_at timestamptz NULL,
    live_payment_verified_at timestamptz NULL,
    published_at timestamptz NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_onboarding_states_tenant UNIQUE (tenant_id),
    CONSTRAINT uk_onboarding_states_tenant_id UNIQUE (tenant_id, id)
);

CREATE TABLE public.platform_idempotency_records (
    id uuid PRIMARY KEY,
    actor_scope varchar(64) NOT NULL,
    operation varchar(64) NOT NULL,
    key_hash char(64) NOT NULL,
    request_hash char(64) NOT NULL,
    resource_id uuid NULL,
    response_state varchar(32) NOT NULL,
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_platform_idempotency_scope_op_key UNIQUE (actor_scope, operation, key_hash)
);

CREATE INDEX idx_platform_idempotency_expires_at
    ON public.platform_idempotency_records (expires_at);

REVOKE ALL ON TABLE public.tenants FROM PUBLIC;
REVOKE ALL ON TABLE public.reserved_subdomains FROM PUBLIC;
REVOKE ALL ON TABLE public.tenant_domains FROM PUBLIC;
REVOKE ALL ON TABLE public.tenant_settings FROM PUBLIC;
REVOKE ALL ON TABLE public.onboarding_states FROM PUBLIC;
REVOKE ALL ON TABLE public.platform_idempotency_records FROM PUBLIC;

GRANT SELECT, INSERT, UPDATE ON TABLE public.tenants TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.reserved_subdomains TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.tenant_domains TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.tenant_settings TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.onboarding_states TO app_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.platform_idempotency_records TO app_runtime;
