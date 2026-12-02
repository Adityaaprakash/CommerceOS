-- CommerceOS Phase 4A: Tenant-Scoped Stock Locations & Single Active Location Enforcement (BR-TEN-04, BR-INV)
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.stock_locations (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    code varchar(64) NOT NULL,
    name varchar(120) NOT NULL,
    address_line1 varchar(200) NOT NULL,
    address_line2 varchar(200) NULL,
    city varchar(80) NOT NULL,
    state_code varchar(8) NOT NULL,
    postal_code varchar(6) NOT NULL,
    country_code char(2) NOT NULL DEFAULT 'IN'
        CHECK (country_code = 'IN'),
    active boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_stock_locations_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_stock_locations_tenant_code UNIQUE (tenant_id, code),
    CONSTRAINT chk_stock_locations_code_format CHECK (
        code = lower(btrim(code))
        AND length(code) BETWEEN 2 AND 64
        AND code ~ '^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])$'
    ),
    CONSTRAINT chk_stock_locations_name_non_blank CHECK (
        length(btrim(name)) BETWEEN 1 AND 120
    ),
    CONSTRAINT chk_stock_locations_address_non_blank CHECK (
        length(btrim(address_line1)) BETWEEN 1 AND 200
        AND (address_line2 IS NULL OR length(btrim(address_line2)) BETWEEN 1 AND 200)
        AND length(btrim(city)) BETWEEN 1 AND 80
    ),
    CONSTRAINT chk_stock_locations_state_code CHECK (
        state_code = upper(btrim(state_code))
        AND state_code ~ '^[A-Z0-9]{2,8}$'
    ),
    CONSTRAINT chk_stock_locations_postal_code CHECK (
        postal_code ~ '^[1-9][0-9]{5}$'
    )
);

-- Single active stock location per tenant enforced unconditionally by PostgreSQL in v1.
CREATE UNIQUE INDEX uk_stock_locations_single_active
    ON public.stock_locations (tenant_id)
    WHERE active = true;

CREATE INDEX idx_stock_locations_tenant_created
    ON public.stock_locations (tenant_id, active DESC, created_at ASC, id ASC);

ALTER TABLE public.stock_locations ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.stock_locations FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.stock_locations
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.stock_locations FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.stock_locations TO app_runtime;
