-- CommerceOS Phase 4D: Tenant-Scoped Customer Profiles & Shopper Identity Linkage
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.customers (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    shopper_identity_id uuid NULL,
    normalized_email varchar(320) NULL,
    display_name varchar(120) NOT NULL,
    phone varchar(16) NULL,
    status varchar(24) NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'DISABLED', 'ANONYMIZED')),
    marketing_consent boolean NOT NULL DEFAULT false,
    anonymized_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_customers_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_customers_tenant_shopper FOREIGN KEY (tenant_id, shopper_identity_id)
        REFERENCES public.shopper_identities(tenant_id, id),
    CONSTRAINT chk_customers_display_name_non_blank CHECK (
        length(btrim(display_name)) BETWEEN 1 AND 120
    ),
    CONSTRAINT chk_customers_email_norm CHECK (
        normalized_email IS NULL
        OR (normalized_email = lower(btrim(normalized_email)) AND length(normalized_email) >= 3)
    ),
    CONSTRAINT chk_customers_phone_format CHECK (
        phone IS NULL OR phone ~ '^[6-9][0-9]{9}$'
    ),
    CONSTRAINT chk_customers_anonymized_state CHECK (
        (status = 'ANONYMIZED' AND anonymized_at IS NOT NULL AND normalized_email IS NULL AND phone IS NULL AND marketing_consent = false)
        OR (status IN ('ACTIVE', 'DISABLED') AND anonymized_at IS NULL)
    )
);

CREATE UNIQUE INDEX uk_customers_tenant_shopper_identity
    ON public.customers (tenant_id, shopper_identity_id)
    WHERE shopper_identity_id IS NOT NULL;

CREATE INDEX idx_customers_tenant_active_email
    ON public.customers (tenant_id, normalized_email)
    WHERE normalized_email IS NOT NULL AND anonymized_at IS NULL;

CREATE INDEX idx_customers_tenant_created_id
    ON public.customers (tenant_id, created_at DESC, id DESC);

CREATE INDEX idx_customers_active_name_trgm
    ON public.customers USING GIN (lower(display_name) gin_trgm_ops)
    WHERE anonymized_at IS NULL;

CREATE INDEX idx_customers_active_email_trgm
    ON public.customers USING GIN (normalized_email gin_trgm_ops)
    WHERE normalized_email IS NOT NULL AND anonymized_at IS NULL;

CREATE INDEX idx_customers_active_phone_trgm
    ON public.customers USING GIN (phone gin_trgm_ops)
    WHERE phone IS NOT NULL AND anonymized_at IS NULL;

ALTER TABLE public.customers ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.customers FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.customers
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.customers FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.customers TO app_runtime;
