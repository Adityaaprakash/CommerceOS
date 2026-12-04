-- CommerceOS Phase 5B: Coupons and Tenant-Scoped Relational Promotion Rules
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.coupons (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    normalized_code varchar(32) NOT NULL,
    name varchar(120) NOT NULL,
    description varchar(500) NULL,
    discount_type varchar(24) NOT NULL
        CHECK (discount_type IN ('FIXED', 'PERCENTAGE', 'FREE_SHIPPING')),
    discount_amount_paise bigint NULL
        CHECK (
            discount_amount_paise IS NULL
            OR (discount_amount_paise > 0 AND discount_amount_paise <= 9007199254740991)
        ),
    discount_rate_bps integer NULL
        CHECK (
            discount_rate_bps IS NULL
            OR (discount_rate_bps > 0 AND discount_rate_bps <= 10000)
        ),
    max_discount_paise bigint NULL
        CHECK (
            max_discount_paise IS NULL
            OR (max_discount_paise > 0 AND max_discount_paise <= 9007199254740991)
        ),
    min_subtotal_paise bigint NULL
        CHECK (
            min_subtotal_paise IS NULL
            OR (min_subtotal_paise >= 0 AND min_subtotal_paise <= 9007199254740991)
        ),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    valid_from timestamptz NOT NULL,
    valid_until timestamptz NULL
        CHECK (valid_until IS NULL OR valid_until > valid_from),
    usage_cap integer NULL
        CHECK (usage_cap IS NULL OR usage_cap >= 1),
    per_customer_cap integer NULL
        CHECK (per_customer_cap IS NULL OR per_customer_cap >= 1),
    applies_to_all boolean NOT NULL DEFAULT true,
    verified_customer_required boolean NOT NULL DEFAULT false,
    status varchar(24) NOT NULL DEFAULT 'DRAFT'
        CHECK (status IN ('DRAFT', 'ACTIVE', 'ARCHIVED')),
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_coupons_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT chk_coupons_code_format CHECK (
        normalized_code = upper(btrim(normalized_code))
        AND normalized_code ~ '^[A-Z0-9][A-Z0-9_-]{2,31}$'
    ),
    CONSTRAINT chk_coupons_name_nonblank CHECK (length(btrim(name)) BETWEEN 1 AND 120),
    CONSTRAINT chk_coupons_discount_config CHECK (
        (
            discount_type = 'FIXED'
            AND discount_amount_paise IS NOT NULL
            AND discount_rate_bps IS NULL
            AND max_discount_paise IS NULL
        )
        OR (
            discount_type = 'PERCENTAGE'
            AND discount_rate_bps IS NOT NULL
            AND discount_amount_paise IS NULL
        )
        OR (
            discount_type = 'FREE_SHIPPING'
            AND discount_amount_paise IS NULL
            AND discount_rate_bps IS NULL
        )
    ),
    CONSTRAINT chk_coupons_per_customer_verified CHECK (
        per_customer_cap IS NULL OR verified_customer_required = true
    )
);

CREATE UNIQUE INDEX uk_coupons_tenant_active_code
    ON public.coupons (tenant_id, normalized_code)
    WHERE status IN ('DRAFT', 'ACTIVE');

CREATE INDEX idx_coupons_tenant_status_created
    ON public.coupons (tenant_id, status, created_at DESC, id DESC);

CREATE INDEX idx_coupons_tenant_lookup
    ON public.coupons (tenant_id, normalized_code, status);

ALTER TABLE public.coupons ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.coupons FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.coupons
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.coupons FROM PUBLIC;
-- Coupons transition to ARCHIVED rather than destructive runtime DELETE to protect historical redemptions.
GRANT SELECT, INSERT, UPDATE ON TABLE public.coupons TO app_runtime;

CREATE TABLE public.promotion_rules (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    coupon_id uuid NOT NULL,
    rule_type varchar(32) NOT NULL
        CHECK (rule_type IN ('INCLUDE_PRODUCT', 'EXCLUDE_PRODUCT', 'INCLUDE_COLLECTION', 'EXCLUDE_COLLECTION')),
    product_id uuid NULL,
    collection_id uuid NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_promotion_rules_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_promotion_rules_tenant_coupon
        FOREIGN KEY (tenant_id, coupon_id) REFERENCES public.coupons(tenant_id, id),
    CONSTRAINT fk_promotion_rules_tenant_product
        FOREIGN KEY (tenant_id, product_id) REFERENCES public.products(tenant_id, id),
    CONSTRAINT fk_promotion_rules_tenant_collection
        FOREIGN KEY (tenant_id, collection_id) REFERENCES public.collections(tenant_id, id),
    CONSTRAINT chk_promotion_rules_target CHECK (
        (
            rule_type IN ('INCLUDE_PRODUCT', 'EXCLUDE_PRODUCT')
            AND product_id IS NOT NULL
            AND collection_id IS NULL
        )
        OR (
            rule_type IN ('INCLUDE_COLLECTION', 'EXCLUDE_COLLECTION')
            AND collection_id IS NOT NULL
            AND product_id IS NULL
        )
    )
);

CREATE UNIQUE INDEX uk_promotion_rules_product
    ON public.promotion_rules (tenant_id, coupon_id, rule_type, product_id)
    WHERE product_id IS NOT NULL;

CREATE UNIQUE INDEX uk_promotion_rules_collection
    ON public.promotion_rules (tenant_id, coupon_id, rule_type, collection_id)
    WHERE collection_id IS NOT NULL;

CREATE INDEX idx_promotion_rules_coupon
    ON public.promotion_rules (tenant_id, coupon_id);

ALTER TABLE public.promotion_rules ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.promotion_rules FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.promotion_rules
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.promotion_rules FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.promotion_rules TO app_runtime;
