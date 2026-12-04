-- CommerceOS Phase 5B: Authoritative Coupon Counters and Coupon Redemptions
-- Order FK columns (order_id) remain nullable unreferenced UUIDs until Phase 6A creates public.orders
-- and attaches scoped composite foreign keys.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.coupon_counters (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    coupon_id uuid NOT NULL,
    counter_scope varchar(16) NOT NULL
        CHECK (counter_scope IN ('GLOBAL', 'CUSTOMER')),
    verified_customer_key varchar(128) NULL,
    reserved_count integer NOT NULL DEFAULT 0
        CHECK (reserved_count >= 0),
    redeemed_count integer NOT NULL DEFAULT 0
        CHECK (redeemed_count >= 0),
    overage_redeemed_count integer NOT NULL DEFAULT 0
        CHECK (overage_redeemed_count >= 0),
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_coupon_counters_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_coupon_counters_tenant_coupon
        FOREIGN KEY (tenant_id, coupon_id) REFERENCES public.coupons(tenant_id, id),
    CONSTRAINT chk_coupon_counters_scope_key CHECK (
        (counter_scope = 'GLOBAL' AND verified_customer_key IS NULL)
        OR (
            counter_scope = 'CUSTOMER'
            AND verified_customer_key IS NOT NULL
            AND length(btrim(verified_customer_key)) BETWEEN 1 AND 128
        )
    )
);

CREATE UNIQUE INDEX uk_coupon_counters_global
    ON public.coupon_counters (tenant_id, coupon_id)
    WHERE counter_scope = 'GLOBAL';

CREATE UNIQUE INDEX uk_coupon_counters_customer
    ON public.coupon_counters (tenant_id, coupon_id, verified_customer_key)
    WHERE counter_scope = 'CUSTOMER';

CREATE INDEX idx_coupon_counters_coupon
    ON public.coupon_counters (tenant_id, coupon_id);

ALTER TABLE public.coupon_counters ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.coupon_counters FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.coupon_counters
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.coupon_counters FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.coupon_counters TO app_runtime;

CREATE TABLE public.coupon_redemptions (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    coupon_id uuid NOT NULL,
    customer_id uuid NULL,
    verified_customer_key varchar(128) NULL,
    order_id uuid NULL,
    operation_key varchar(128) NOT NULL,
    request_hash char(64) NOT NULL,
    coupon_code_snapshot varchar(32) NOT NULL,
    coupon_version_snapshot bigint NOT NULL
        CHECK (coupon_version_snapshot >= 1),
    discount_type_snapshot varchar(24) NOT NULL
        CHECK (discount_type_snapshot IN ('FIXED', 'PERCENTAGE', 'FREE_SHIPPING')),
    eligible_basis_paise bigint NOT NULL
        CHECK (eligible_basis_paise >= 0 AND eligible_basis_paise <= 9007199254740991),
    discount_amount_paise bigint NOT NULL
        CHECK (discount_amount_paise >= 0 AND discount_amount_paise <= 9007199254740991),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    state varchar(24) NOT NULL
        CHECK (state IN ('RESERVED', 'REDEEMED', 'RELEASED', 'EXPIRED')),
    overage_flag boolean NOT NULL DEFAULT false,
    release_reason varchar(160) NULL,
    anonymized_at timestamptz NULL,
    reserved_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    redeemed_at timestamptz NULL,
    released_at timestamptz NULL,
    expired_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_coupon_redemptions_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_coupon_redemptions_tenant_operation UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_coupon_redemptions_tenant_coupon
        FOREIGN KEY (tenant_id, coupon_id) REFERENCES public.coupons(tenant_id, id),
    CONSTRAINT fk_coupon_redemptions_tenant_customer
        FOREIGN KEY (tenant_id, customer_id) REFERENCES public.customers(tenant_id, id),
    CONSTRAINT chk_coupon_redemptions_op_key CHECK (length(btrim(operation_key)) BETWEEN 1 AND 128),
    CONSTRAINT chk_coupon_redemptions_req_hash CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_coupon_redemptions_timestamps CHECK (expires_at > reserved_at AND updated_at >= created_at),
    CONSTRAINT chk_coupon_redemptions_state_timestamps CHECK (
        (state = 'RESERVED' AND redeemed_at IS NULL AND released_at IS NULL AND expired_at IS NULL)
        OR (state = 'REDEEMED' AND redeemed_at IS NOT NULL AND released_at IS NULL AND expired_at IS NULL)
        OR (state = 'RELEASED' AND released_at IS NOT NULL AND redeemed_at IS NULL AND expired_at IS NULL)
        OR (state = 'EXPIRED' AND expired_at IS NOT NULL AND redeemed_at IS NULL AND released_at IS NULL)
    )
);

CREATE UNIQUE INDEX uk_coupon_redemptions_active_order
    ON public.coupon_redemptions (tenant_id, coupon_id, order_id)
    WHERE order_id IS NOT NULL AND state IN ('RESERVED', 'REDEEMED');

CREATE INDEX idx_coupon_redemptions_expiry
    ON public.coupon_redemptions (tenant_id, expires_at, id)
    WHERE state = 'RESERVED';

CREATE INDEX idx_coupon_redemptions_customer
    ON public.coupon_redemptions (tenant_id, customer_id, created_at DESC)
    WHERE customer_id IS NOT NULL;

CREATE INDEX idx_coupon_redemptions_coupon_state
    ON public.coupon_redemptions (tenant_id, coupon_id, state);

ALTER TABLE public.coupon_redemptions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.coupon_redemptions FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.coupon_redemptions
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.coupon_redemptions FROM PUBLIC;
-- Redemptions transition via controlled state updates and are never destructively deleted by app_runtime.
GRANT SELECT, INSERT, UPDATE ON TABLE public.coupon_redemptions TO app_runtime;
