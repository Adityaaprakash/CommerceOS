-- CommerceOS Phase 10E.2: Atomic Usage Counters & Expired Media Cleanup Indexing
-- Forward-only migration executed strictly as migration_owner.
-- Creates public.usage_counters (85th tenant FORCE RLS table; SELECT/INSERT/UPDATE only to app_runtime),
-- adds partial expiry indexes on public.product_images,
-- and idempotently backfills baseline usage counters per tenant respecting FORCE RLS.

CREATE TABLE public.usage_counters (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    entitlement_key varchar(64) NOT NULL,
    period varchar(16) NOT NULL,
    used_value bigint NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uk_usage_counters_tenant_key_period UNIQUE (tenant_id, entitlement_key, period),
    CONSTRAINT chk_usage_counters_used_non_negative CHECK (used_value >= 0),
    CONSTRAINT chk_usage_counters_key_allowed CHECK (
        entitlement_key IN (
            'max_products',
            'max_skus',
            'feature_addons_enabled',
            'feature_coupons_enabled',
            'max_staff_seats',
            'custom_domain_enabled',
            'max_storage_bytes',
            'max_monthly_orders'
        )
    ),
    CONSTRAINT chk_usage_counters_period_format CHECK (
        period = 'LIFETIME' OR period ~ '^[0-9]{4}-(0[1-9]|1[0-2])$'
    )
);

CREATE INDEX idx_product_images_tenant_uploading_expiry
    ON public.product_images (tenant_id, upload_expires_at ASC, id ASC)
    WHERE status = 'UPLOADING';

CREATE INDEX idx_product_images_global_uploading_expiry
    ON public.product_images (upload_expires_at ASC, id ASC)
    WHERE status = 'UPLOADING';

-- Safe per-tenant backfill respecting FORCE ROW LEVEL SECURITY on all source tenant tables.
DO $$
DECLARE
    t_rec record;
    v_period varchar(16);
BEGIN
    FOR t_rec IN
        SELECT id, timezone
        FROM public.tenants
        ORDER BY created_at ASC, id ASC
    LOOP
        PERFORM set_config('app.tenant_id', t_rec.id::text, true);
        v_period := to_char(now() AT TIME ZONE t_rec.timezone, 'YYYY-MM');

        INSERT INTO public.usage_counters (tenant_id, entitlement_key, period, used_value, updated_at)
        VALUES (
            t_rec.id,
            'max_products',
            'LIFETIME',
            COALESCE(
                (SELECT COUNT(*) FROM public.products p WHERE p.tenant_id = t_rec.id AND p.status <> 'ARCHIVED'),
                0
            )::bigint,
            now()
        )
        ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE
            SET used_value = EXCLUDED.used_value,
                updated_at = now();

        INSERT INTO public.usage_counters (tenant_id, entitlement_key, period, used_value, updated_at)
        VALUES (
            t_rec.id,
            'max_skus',
            'LIFETIME',
            COALESCE(
                (
                    SELECT COUNT(*)
                    FROM public.product_variants pv
                    INNER JOIN public.products p
                        ON p.tenant_id = pv.tenant_id AND p.id = pv.product_id
                    WHERE pv.tenant_id = t_rec.id
                      AND pv.active = true
                      AND p.status <> 'ARCHIVED'
                ),
                0
            )::bigint,
            now()
        )
        ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE
            SET used_value = EXCLUDED.used_value,
                updated_at = now();

        INSERT INTO public.usage_counters (tenant_id, entitlement_key, period, used_value, updated_at)
        VALUES (
            t_rec.id,
            'feature_addons_enabled',
            'LIFETIME',
            COALESCE(
                (SELECT COUNT(*) FROM public.addon_definitions a WHERE a.tenant_id = t_rec.id AND a.active = true),
                0
            )::bigint,
            now()
        )
        ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE
            SET used_value = EXCLUDED.used_value,
                updated_at = now();

        INSERT INTO public.usage_counters (tenant_id, entitlement_key, period, used_value, updated_at)
        VALUES (
            t_rec.id,
            'feature_coupons_enabled',
            'LIFETIME',
            COALESCE(
                (SELECT COUNT(*) FROM public.coupons c WHERE c.tenant_id = t_rec.id AND c.status = 'ACTIVE'),
                0
            )::bigint,
            now()
        )
        ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE
            SET used_value = EXCLUDED.used_value,
                updated_at = now();

        INSERT INTO public.usage_counters (tenant_id, entitlement_key, period, used_value, updated_at)
        VALUES (
            t_rec.id,
            'max_staff_seats',
            'LIFETIME',
            (
                COALESCE(
                    (SELECT COUNT(*) FROM public.memberships m WHERE m.tenant_id = t_rec.id AND m.status = 'ACTIVE'),
                    0
                )
                + COALESCE(
                    (
                        SELECT COUNT(*)
                        FROM public.staff_invitations si
                        WHERE si.tenant_id = t_rec.id
                          AND si.status = 'PENDING'
                          AND si.expires_at > now()
                    ),
                    0
                )
            )::bigint,
            now()
        )
        ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE
            SET used_value = EXCLUDED.used_value,
                updated_at = now();

        INSERT INTO public.usage_counters (tenant_id, entitlement_key, period, used_value, updated_at)
        VALUES (
            t_rec.id,
            'custom_domain_enabled',
            'LIFETIME',
            COALESCE(
                (
                    SELECT COUNT(*)
                    FROM public.tenant_domains td
                    WHERE td.tenant_id = t_rec.id
                      AND td.domain_type = 'CUSTOM'
                      AND td.status <> 'DISCONNECTED'
                ),
                0
            )::bigint,
            now()
        )
        ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE
            SET used_value = EXCLUDED.used_value,
                updated_at = now();

        INSERT INTO public.usage_counters (tenant_id, entitlement_key, period, used_value, updated_at)
        VALUES (
            t_rec.id,
            'max_storage_bytes',
            'LIFETIME',
            COALESCE(
                (
                    SELECT COALESCE(SUM(COALESCE(pi.verified_size_bytes, pi.expected_size_bytes)), 0)
                    FROM public.product_images pi
                    WHERE pi.tenant_id = t_rec.id
                      AND pi.active = true
                      AND (
                          pi.status IN ('QUARANTINED', 'SCANNING', 'PUBLISHED')
                          OR (pi.status = 'UPLOADING' AND pi.upload_expires_at > now())
                      )
                ),
                0
            )::bigint,
            now()
        )
        ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE
            SET used_value = EXCLUDED.used_value,
                updated_at = now();

        INSERT INTO public.usage_counters (tenant_id, entitlement_key, period, used_value, updated_at)
        VALUES (
            t_rec.id,
            'max_monthly_orders',
            v_period,
            COALESCE(
                (
                    SELECT COUNT(*)
                    FROM public.orders o
                    WHERE o.tenant_id = t_rec.id
                      AND o.is_test = false
                      AND to_char(o.created_at AT TIME ZONE t_rec.timezone, 'YYYY-MM') = v_period
                ),
                0
            )::bigint,
            now()
        )
        ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE
            SET used_value = EXCLUDED.used_value,
                updated_at = now();
    END LOOP;
    PERFORM set_config('app.tenant_id', '', true);
END $$;

ALTER TABLE public.usage_counters ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.usage_counters FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation_policy ON public.usage_counters
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.usage_counters FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.usage_counters TO app_runtime;
