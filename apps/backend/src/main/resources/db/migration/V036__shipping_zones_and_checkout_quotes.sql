-- CommerceOS Phase 5D: tenant shipping configuration and immutable checkout quote snapshots.
-- Rule documents are deliberately data-only JSONB; they are validated by the checkout application
-- and are never evaluated as SQL or an executable expression language.

CREATE TABLE public.shipping_zones (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    name varchar(120) NOT NULL,
    postal_rules jsonb NOT NULL,
    method varchar(24) NOT NULL CHECK (method IN ('FLAT', 'WEIGHT_SLAB')),
    rate_rules jsonb NOT NULL,
    cod_rules jsonb NOT NULL DEFAULT '{}'::jsonb,
    active boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_shipping_zones_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_shipping_zones_tenant_name UNIQUE (tenant_id, name),
    CONSTRAINT chk_shipping_zones_postal_rules_object CHECK (jsonb_typeof(postal_rules) = 'object'),
    CONSTRAINT chk_shipping_zones_rate_rules_object CHECK (jsonb_typeof(rate_rules) = 'object'),
    CONSTRAINT chk_shipping_zones_cod_rules_object CHECK (jsonb_typeof(cod_rules) = 'object'),
    CONSTRAINT chk_shipping_zones_timestamps CHECK (updated_at >= created_at)
);

CREATE INDEX idx_shipping_zones_active ON public.shipping_zones (tenant_id, id) WHERE active;

ALTER TABLE public.shipping_zones ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shipping_zones FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shipping_zones
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);
REVOKE ALL ON TABLE public.shipping_zones FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.shipping_zones TO app_runtime;

CREATE TABLE public.checkout_quotes (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    cart_id uuid NOT NULL,
    cart_version bigint NOT NULL CHECK (cart_version >= 1),
    customer_id uuid NULL,
    guest_cart_token_hash char(64) NULL,
    coupon_id uuid NULL,
    shipping_zone_id uuid NULL,
    currency char(3) NOT NULL CHECK (currency = 'INR'),
    components jsonb NOT NULL,
    cod_fee_paise bigint NOT NULL DEFAULT 0 CHECK (cod_fee_paise >= 0),
    grand_total_paise bigint NOT NULL CHECK (grand_total_paise >= 0),
    address_snapshot jsonb NOT NULL,
    policy_version bigint NOT NULL DEFAULT 1 CHECK (policy_version >= 1),
    expires_at timestamptz NOT NULL,
    quote_hash char(64) NOT NULL CHECK (quote_hash ~ '^[0-9a-f]{64}$'),
    status varchar(16) NOT NULL CHECK (status IN ('ACTIVE', 'EXPIRED', 'INVALIDATED')),
    created_at timestamptz NOT NULL,
    invalidated_at timestamptz NULL,
    CONSTRAINT uk_checkout_quotes_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_checkout_quotes_tenant_cart FOREIGN KEY (tenant_id, cart_id) REFERENCES public.carts(tenant_id, id),
    CONSTRAINT fk_checkout_quotes_tenant_customer FOREIGN KEY (tenant_id, customer_id) REFERENCES public.customers(tenant_id, id),
    CONSTRAINT fk_checkout_quotes_tenant_coupon FOREIGN KEY (tenant_id, coupon_id) REFERENCES public.coupons(tenant_id, id),
    CONSTRAINT fk_checkout_quotes_tenant_zone FOREIGN KEY (tenant_id, shipping_zone_id) REFERENCES public.shipping_zones(tenant_id, id),
    CONSTRAINT chk_checkout_quotes_owner CHECK ((customer_id IS NOT NULL) <> (guest_cart_token_hash IS NOT NULL)),
    CONSTRAINT chk_checkout_quotes_guest_token_hash CHECK (guest_cart_token_hash IS NULL OR guest_cart_token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_checkout_quotes_components_object CHECK (jsonb_typeof(components) = 'object'),
    CONSTRAINT chk_checkout_quotes_address_object CHECK (jsonb_typeof(address_snapshot) = 'object'),
    CONSTRAINT chk_checkout_quotes_expiry CHECK (expires_at > created_at)
);

CREATE INDEX idx_checkout_quotes_active_expiry ON public.checkout_quotes (tenant_id, expires_at, id) WHERE status = 'ACTIVE';
CREATE INDEX idx_checkout_quotes_customer ON public.checkout_quotes (tenant_id, customer_id, created_at DESC) WHERE customer_id IS NOT NULL;

ALTER TABLE public.checkout_quotes ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.checkout_quotes FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.checkout_quotes
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);
REVOKE ALL ON TABLE public.checkout_quotes FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.checkout_quotes TO app_runtime;
