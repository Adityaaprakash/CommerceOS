-- CommerceOS Phase 2B: SaaS Plans & Provisional Entitlement Matrix Seed
-- Forward-only migration executed as migration_owner.

CREATE TABLE public.plans (
    id uuid PRIMARY KEY,
    code varchar(32) NOT NULL,
    version integer NOT NULL CHECK (version >= 1),
    name varchar(80) NOT NULL,
    monthly_price_paise bigint NOT NULL CHECK (monthly_price_paise >= 0),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    status varchar(24) NOT NULL
        CHECK (status IN ('ACTIVE', 'LEGACY', 'ARCHIVED')),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_plans_code_version UNIQUE (code, version)
);

CREATE TABLE public.entitlements (
    id uuid PRIMARY KEY,
    plan_id uuid NOT NULL REFERENCES public.plans(id),
    feature_code varchar(64) NOT NULL,
    limit_value bigint NULL,
    enabled boolean NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_entitlements_plan_feature UNIQUE (plan_id, feature_code),
    CONSTRAINT chk_entitlements_limit_non_negative CHECK (limit_value IS NULL OR limit_value >= 0)
);

INSERT INTO public.plans (id, code, version, name, monthly_price_paise, currency, status, created_at, updated_at)
VALUES
    ('a1000000-0000-0000-0000-000000000001', 'STARTER', 1, 'Starter (Provisional)', 79900, 'INR', 'ACTIVE', now(), now()),
    ('a1000000-0000-0000-0000-000000000002', 'GROWTH', 1, 'Growth (Provisional)', 149900, 'INR', 'ACTIVE', now(), now()),
    ('a1000000-0000-0000-0000-000000000003', 'PRO', 1, 'Pro (Provisional)', 299900, 'INR', 'ACTIVE', now(), now())
ON CONFLICT (code, version) DO NOTHING;

INSERT INTO public.entitlements (id, plan_id, feature_code, limit_value, enabled, created_at, updated_at)
VALUES
    -- Starter (INR 799 / month)
    ('b1000000-0000-0000-0000-000000000101', 'a1000000-0000-0000-0000-000000000001', 'max_products', 100, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000102', 'a1000000-0000-0000-0000-000000000001', 'max_skus', 500, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000103', 'a1000000-0000-0000-0000-000000000001', 'max_monthly_orders', 250, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000104', 'a1000000-0000-0000-0000-000000000001', 'max_staff_seats', 2, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000105', 'a1000000-0000-0000-0000-000000000001', 'max_storage_mb', 1024, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000106', 'a1000000-0000-0000-0000-000000000001', 'custom_domain_enabled', 0, false, now(), now()),
    ('b1000000-0000-0000-0000-000000000107', 'a1000000-0000-0000-0000-000000000001', 'analytics_retention_days', 90, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000108', 'a1000000-0000-0000-0000-000000000001', 'feature_addons_enabled', 5, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000109', 'a1000000-0000-0000-0000-000000000001', 'feature_coupons_enabled', 10, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000110', 'a1000000-0000-0000-0000-000000000001', 'feature_csv_exports', NULL, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000111', 'a1000000-0000-0000-0000-000000000001', 'remove_platform_badge', NULL, false, now(), now()),

    -- Growth (INR 1,499 / month)
    ('b1000000-0000-0000-0000-000000000201', 'a1000000-0000-0000-0000-000000000002', 'max_products', 500, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000202', 'a1000000-0000-0000-0000-000000000002', 'max_skus', 2500, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000203', 'a1000000-0000-0000-0000-000000000002', 'max_monthly_orders', 1500, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000204', 'a1000000-0000-0000-0000-000000000002', 'max_staff_seats', 5, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000205', 'a1000000-0000-0000-0000-000000000002', 'max_storage_mb', 5120, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000206', 'a1000000-0000-0000-0000-000000000002', 'custom_domain_enabled', 1, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000207', 'a1000000-0000-0000-0000-000000000002', 'analytics_retention_days', 365, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000208', 'a1000000-0000-0000-0000-000000000002', 'feature_addons_enabled', 25, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000209', 'a1000000-0000-0000-0000-000000000002', 'feature_coupons_enabled', 50, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000210', 'a1000000-0000-0000-0000-000000000002', 'feature_csv_exports', NULL, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000211', 'a1000000-0000-0000-0000-000000000002', 'remove_platform_badge', NULL, true, now(), now()),

    -- Pro (INR 2,999 / month)
    ('b1000000-0000-0000-0000-000000000301', 'a1000000-0000-0000-0000-000000000003', 'max_products', 2500, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000302', 'a1000000-0000-0000-0000-000000000003', 'max_skus', 15000, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000303', 'a1000000-0000-0000-0000-000000000003', 'max_monthly_orders', 10000, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000304', 'a1000000-0000-0000-0000-000000000003', 'max_staff_seats', 15, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000305', 'a1000000-0000-0000-0000-000000000003', 'max_storage_mb', 25600, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000306', 'a1000000-0000-0000-0000-000000000003', 'custom_domain_enabled', 1, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000307', 'a1000000-0000-0000-0000-000000000003', 'analytics_retention_days', 730, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000308', 'a1000000-0000-0000-0000-000000000003', 'feature_addons_enabled', 100, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000309', 'a1000000-0000-0000-0000-000000000003', 'feature_coupons_enabled', 200, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000310', 'a1000000-0000-0000-0000-000000000003', 'feature_csv_exports', NULL, true, now(), now()),
    ('b1000000-0000-0000-0000-000000000311', 'a1000000-0000-0000-0000-000000000003', 'remove_platform_badge', NULL, true, now(), now())
ON CONFLICT (plan_id, feature_code) DO NOTHING;

REVOKE ALL ON TABLE public.plans FROM PUBLIC;
REVOKE ALL ON TABLE public.entitlements FROM PUBLIC;

GRANT SELECT ON TABLE public.plans TO app_runtime;
GRANT SELECT ON TABLE public.entitlements TO app_runtime;
