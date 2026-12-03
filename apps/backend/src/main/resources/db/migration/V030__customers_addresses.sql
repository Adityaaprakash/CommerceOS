-- CommerceOS Phase 4D: Tenant-Scoped Customer Addresses & Atomic Single-Default Constraint
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.customer_addresses (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    customer_id uuid NOT NULL,
    recipient_name varchar(120) NOT NULL,
    phone varchar(16) NOT NULL,
    line1 varchar(200) NOT NULL,
    line2 varchar(200) NULL,
    city varchar(80) NOT NULL,
    state_code varchar(8) NOT NULL,
    postal_code varchar(6) NOT NULL,
    country char(2) NOT NULL DEFAULT 'IN'
        CHECK (country = 'IN'),
    default_flag boolean NOT NULL DEFAULT false,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_customer_addresses_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_customer_addresses_tenant_customer FOREIGN KEY (tenant_id, customer_id)
        REFERENCES public.customers(tenant_id, id),
    CONSTRAINT chk_customer_addresses_recipient_non_blank CHECK (
        length(btrim(recipient_name)) BETWEEN 1 AND 120
    ),
    CONSTRAINT chk_customer_addresses_phone_format CHECK (
        phone ~ '^[6-9][0-9]{9}$'
    ),
    CONSTRAINT chk_customer_addresses_fields_non_blank CHECK (
        length(btrim(line1)) BETWEEN 1 AND 200
        AND (line2 IS NULL OR length(btrim(line2)) BETWEEN 1 AND 200)
        AND length(btrim(city)) BETWEEN 1 AND 80
    ),
    CONSTRAINT chk_customer_addresses_state_code CHECK (
        state_code = upper(btrim(state_code))
        AND state_code ~ '^[A-Z0-9]{2,8}$'
    ),
    CONSTRAINT chk_customer_addresses_postal_code CHECK (
        postal_code ~ '^[1-9][0-9]{5}$'
    )
);

-- At most one default delivery address per customer enforced unconditionally by PostgreSQL.
CREATE UNIQUE INDEX uk_customer_addresses_single_default
    ON public.customer_addresses (tenant_id, customer_id)
    WHERE default_flag = true;

CREATE INDEX idx_customer_addresses_tenant_customer
    ON public.customer_addresses (tenant_id, customer_id, default_flag DESC, created_at ASC, id ASC);

ALTER TABLE public.customer_addresses ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.customer_addresses FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.customer_addresses
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.customer_addresses FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.customer_addresses TO app_runtime;
