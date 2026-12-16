-- CommerceOS Phase 7E: Normalized Commerce Events, Daily Metrics (UTC/IST), and Watermark State.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.commerce_events (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    event_id uuid NOT NULL,
    source_outbox_id uuid NULL,
    dedup_key varchar(160) NOT NULL
        CHECK (length(btrim(dedup_key)) BETWEEN 1 AND 160),
    event_type varchar(96) NOT NULL
        CHECK (length(btrim(event_type)) BETWEEN 1 AND 96),
    source_event_type varchar(96) NOT NULL
        CHECK (length(btrim(source_event_type)) BETWEEN 1 AND 96),
    schema_version int NOT NULL
        CHECK (schema_version >= 1),
    source_kind varchar(24) NOT NULL
        CHECK (source_kind IN ('OUTBOX', 'BACKFILL', 'DIRECT')),
    aggregate_type varchar(64) NOT NULL
        CHECK (length(btrim(aggregate_type)) BETWEEN 1 AND 64),
    aggregate_id varchar(128) NOT NULL
        CHECK (length(btrim(aggregate_id)) BETWEEN 1 AND 128),
    order_id uuid NULL,
    reference_id varchar(128) NOT NULL
        CHECK (length(btrim(reference_id)) BETWEEN 1 AND 128),
    payment_method varchar(16) NULL
        CHECK (payment_method IS NULL OR payment_method IN ('PREPAID', 'COD')),
    is_test boolean NOT NULL DEFAULT false,
    eligible_for_metrics boolean NOT NULL DEFAULT true,
    exclusion_reason varchar(64) NULL
        CHECK (exclusion_reason IS NULL OR length(btrim(exclusion_reason)) BETWEEN 1 AND 64),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    subtotal_paise bigint NOT NULL DEFAULT 0
        CHECK (subtotal_paise >= 0 AND subtotal_paise <= 9007199254740991),
    discount_paise bigint NOT NULL DEFAULT 0
        CHECK (discount_paise >= 0 AND discount_paise <= 9007199254740991),
    shipping_paise bigint NOT NULL DEFAULT 0
        CHECK (shipping_paise >= 0 AND shipping_paise <= 9007199254740991),
    cod_fee_paise bigint NOT NULL DEFAULT 0
        CHECK (cod_fee_paise >= 0 AND cod_fee_paise <= 9007199254740991),
    tax_paise bigint NOT NULL DEFAULT 0
        CHECK (tax_paise >= 0 AND tax_paise <= 9007199254740991),
    merchandise_taxable_paise bigint NOT NULL DEFAULT 0
        CHECK (merchandise_taxable_paise >= 0 AND merchandise_taxable_paise <= 9007199254740991),
    grand_total_paise bigint NOT NULL DEFAULT 0
        CHECK (grand_total_paise >= 0 AND grand_total_paise <= 9007199254740991),
    captured_amount_paise bigint NOT NULL DEFAULT 0
        CHECK (captured_amount_paise >= 0 AND captured_amount_paise <= 9007199254740991),
    cod_collected_paise bigint NOT NULL DEFAULT 0
        CHECK (cod_collected_paise >= 0 AND cod_collected_paise <= 9007199254740991),
    refund_amount_paise bigint NOT NULL DEFAULT 0
        CHECK (refund_amount_paise >= 0 AND refund_amount_paise <= 9007199254740991),
    product_refund_paise bigint NOT NULL DEFAULT 0
        CHECK (product_refund_paise >= 0 AND product_refund_paise <= 9007199254740991),
    cancelled_unrefunded_product_paise bigint NOT NULL DEFAULT 0
        CHECK (cancelled_unrefunded_product_paise >= 0 AND cancelled_unrefunded_product_paise <= 9007199254740991),
    units_qty int NOT NULL DEFAULT 0
        CHECK (units_qty >= 0),
    full_order_cancelled boolean NOT NULL DEFAULT false,
    occurred_at timestamptz NOT NULL,
    ingested_at timestamptz NOT NULL,
    facts_payload jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(facts_payload) = 'object'),
    CONSTRAINT uk_commerce_events_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_commerce_events_tenant_event_id UNIQUE (tenant_id, event_id),
    CONSTRAINT uk_commerce_events_tenant_dedup UNIQUE (tenant_id, dedup_key),
    CONSTRAINT fk_commerce_events_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id),
    CONSTRAINT chk_commerce_events_test_excluded
        CHECK (NOT is_test OR eligible_for_metrics = false),
    CONSTRAINT chk_commerce_events_ingested_nonnull CHECK (ingested_at IS NOT NULL)
);

CREATE INDEX idx_commerce_events_tenant_occurred
    ON public.commerce_events (tenant_id, occurred_at ASC, id ASC)
    WHERE is_test = false AND eligible_for_metrics = true;

CREATE INDEX idx_commerce_events_tenant_order
    ON public.commerce_events (tenant_id, order_id, occurred_at DESC)
    WHERE order_id IS NOT NULL;

ALTER TABLE public.commerce_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.commerce_events FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.commerce_events
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.commerce_events FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.commerce_events TO app_runtime;

CREATE TABLE public.daily_metrics (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    metric_day date NOT NULL,
    timezone varchar(32) NOT NULL
        CHECK (timezone IN ('UTC', 'Asia/Kolkata')),
    definition_version int NOT NULL DEFAULT 1
        CHECK (definition_version >= 1),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    eligible_order_count int NOT NULL DEFAULT 0
        CHECK (eligible_order_count >= 0),
    prepaid_order_count int NOT NULL DEFAULT 0
        CHECK (prepaid_order_count >= 0),
    cod_order_count int NOT NULL DEFAULT 0
        CHECK (cod_order_count >= 0),
    replacement_order_count int NOT NULL DEFAULT 0
        CHECK (replacement_order_count >= 0),
    cancelled_order_count int NOT NULL DEFAULT 0
        CHECK (cancelled_order_count >= 0),
    refund_count int NOT NULL DEFAULT 0
        CHECK (refund_count >= 0),
    units_sold int NOT NULL DEFAULT 0
        CHECK (units_sold >= 0),
    gross_merchandise_value_paise bigint NOT NULL DEFAULT 0
        CHECK (gross_merchandise_value_paise >= 0),
    gross_sales_paise bigint NOT NULL DEFAULT 0
        CHECK (gross_sales_paise >= 0),
    discounts_paise bigint NOT NULL DEFAULT 0
        CHECK (discounts_paise >= 0),
    merchandise_taxable_paise bigint NOT NULL DEFAULT 0
        CHECK (merchandise_taxable_paise >= 0),
    shipping_paise bigint NOT NULL DEFAULT 0
        CHECK (shipping_paise >= 0),
    cod_fee_paise bigint NOT NULL DEFAULT 0
        CHECK (cod_fee_paise >= 0),
    tax_paise bigint NOT NULL DEFAULT 0
        CHECK (tax_paise >= 0),
    captured_payment_paise bigint NOT NULL DEFAULT 0
        CHECK (captured_payment_paise >= 0),
    cod_collected_paise bigint NOT NULL DEFAULT 0
        CHECK (cod_collected_paise >= 0),
    successful_refund_paise bigint NOT NULL DEFAULT 0
        CHECK (successful_refund_paise >= 0),
    recognized_product_refund_paise bigint NOT NULL DEFAULT 0
        CHECK (recognized_product_refund_paise >= 0),
    cancelled_unrefunded_product_paise bigint NOT NULL DEFAULT 0
        CHECK (cancelled_unrefunded_product_paise >= 0),
    net_sales_paise bigint NOT NULL DEFAULT 0,
    metrics jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(metrics) = 'object'),
    source_event_count int NOT NULL DEFAULT 0
        CHECK (source_event_count >= 0),
    last_aggregated_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_daily_metrics_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_daily_metrics_bucket
        UNIQUE (tenant_id, metric_day, timezone, definition_version, currency),
    CONSTRAINT chk_daily_metrics_order_breakdown
        CHECK (prepaid_order_count + cod_order_count = eligible_order_count),
    CONSTRAINT chk_daily_metrics_net_sales_formula
        CHECK (net_sales_paise = merchandise_taxable_paise - recognized_product_refund_paise - cancelled_unrefunded_product_paise),
    CONSTRAINT chk_daily_metrics_timestamps CHECK (updated_at >= created_at)
);

CREATE INDEX idx_daily_metrics_tenant_tz_day
    ON public.daily_metrics (tenant_id, timezone, definition_version, currency, metric_day DESC);

ALTER TABLE public.daily_metrics ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_metrics FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.daily_metrics
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.daily_metrics FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.daily_metrics TO app_runtime;

CREATE TABLE public.analytics_bucket_watermarks (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    metric_day date NOT NULL,
    timezone varchar(32) NOT NULL
        CHECK (timezone IN ('UTC', 'Asia/Kolkata')),
    dirty_seq bigint NOT NULL DEFAULT 1
        CHECK (dirty_seq >= 1),
    aggregated_seq bigint NOT NULL DEFAULT 0
        CHECK (aggregated_seq >= 0),
    last_aggregated_at timestamptz NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_analytics_bucket_watermarks_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_analytics_bucket_watermarks_bucket UNIQUE (tenant_id, metric_day, timezone),
    CONSTRAINT chk_analytics_watermarks_timestamps CHECK (updated_at >= created_at)
);

CREATE INDEX idx_analytics_watermarks_dirty
    ON public.analytics_bucket_watermarks (tenant_id, updated_at ASC, metric_day ASC)
    WHERE dirty_seq > aggregated_seq;

ALTER TABLE public.analytics_bucket_watermarks ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.analytics_bucket_watermarks FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.analytics_bucket_watermarks
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.analytics_bucket_watermarks FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.analytics_bucket_watermarks TO app_runtime;
