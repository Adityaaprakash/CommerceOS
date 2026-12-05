-- CommerceOS Phase 5C: Shopping Carts and Configured Cart Items
-- Enforces strict exclusive owner semantics (customer_id XOR guest_token_hash unless DPDP anonymized),
-- active single-cart-per-customer uniqueness, unique configured line key (tenant_id, cart_id, variant_id, configuration_hash),
-- composite tenant foreign keys, and PostgreSQL FORCE ROW LEVEL SECURITY.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.carts (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    customer_id uuid NULL,
    guest_token_hash char(64) NULL,
    status varchar(16) NOT NULL
        CHECK (status IN ('ACTIVE', 'MERGED', 'CONVERTED', 'EXPIRED')),
    applied_coupon_code varchar(32) NULL
        CHECK (applied_coupon_code IS NULL OR applied_coupon_code ~ '^[A-Z0-9][A-Z0-9_-]{2,31}$'),
    merged_into_cart_id uuid NULL,
    merged_at timestamptz NULL,
    anonymized_at timestamptz NULL,
    expires_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_carts_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_carts_tenant_customer
        FOREIGN KEY (tenant_id, customer_id) REFERENCES public.customers(tenant_id, id),
    CONSTRAINT fk_carts_tenant_merged_target
        FOREIGN KEY (tenant_id, merged_into_cart_id) REFERENCES public.carts(tenant_id, id),
    CONSTRAINT chk_carts_guest_token_hex
        CHECK (guest_token_hash IS NULL OR guest_token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_carts_owner_exclusive CHECK (
        (((customer_id IS NOT NULL) <> (guest_token_hash IS NOT NULL)) AND anonymized_at IS NULL)
        OR (status = 'EXPIRED' AND customer_id IS NULL AND guest_token_hash IS NULL AND anonymized_at IS NOT NULL)
    ),
    CONSTRAINT chk_carts_merge_metadata CHECK (
        (status = 'MERGED'
            AND guest_token_hash IS NOT NULL
            AND customer_id IS NULL
            AND merged_into_cart_id IS NOT NULL
            AND merged_at IS NOT NULL)
        OR (status <> 'MERGED' AND merged_into_cart_id IS NULL AND merged_at IS NULL)
    ),
    CONSTRAINT chk_carts_timestamps CHECK (updated_at >= created_at AND expires_at > created_at)
);

CREATE UNIQUE INDEX uk_carts_tenant_active_customer
    ON public.carts (tenant_id, customer_id)
    WHERE status = 'ACTIVE' AND customer_id IS NOT NULL;

CREATE UNIQUE INDEX uk_carts_tenant_guest_token
    ON public.carts (tenant_id, guest_token_hash)
    WHERE guest_token_hash IS NOT NULL;

CREATE INDEX idx_carts_tenant_expiry
    ON public.carts (tenant_id, expires_at, id)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_carts_tenant_customer_lookup
    ON public.carts (tenant_id, customer_id)
    WHERE customer_id IS NOT NULL;

ALTER TABLE public.carts ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.carts FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.carts
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.carts FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.carts TO app_runtime;

CREATE TABLE public.cart_items (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    cart_id uuid NOT NULL,
    product_id uuid NOT NULL,
    variant_id uuid NOT NULL,
    configuration jsonb NOT NULL DEFAULT '[]'::jsonb,
    configuration_hash char(64) NOT NULL,
    quantity integer NOT NULL
        CHECK (quantity >= 1 AND quantity <= 50),
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_cart_items_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_cart_items_configured_line UNIQUE (tenant_id, cart_id, variant_id, configuration_hash),
    CONSTRAINT fk_cart_items_tenant_cart
        FOREIGN KEY (tenant_id, cart_id) REFERENCES public.carts(tenant_id, id),
    CONSTRAINT fk_cart_items_tenant_product
        FOREIGN KEY (tenant_id, product_id) REFERENCES public.products(tenant_id, id),
    CONSTRAINT fk_cart_items_tenant_variant
        FOREIGN KEY (tenant_id, variant_id) REFERENCES public.product_variants(tenant_id, id),
    CONSTRAINT chk_cart_items_config_hash CHECK (configuration_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_cart_items_config_array CHECK (jsonb_typeof(configuration) = 'array'),
    CONSTRAINT chk_cart_items_timestamps CHECK (updated_at >= created_at)
);

CREATE INDEX idx_cart_items_cart_order
    ON public.cart_items (tenant_id, cart_id, created_at ASC, id ASC);

ALTER TABLE public.cart_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.cart_items FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.cart_items
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.cart_items FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.cart_items TO app_runtime;
