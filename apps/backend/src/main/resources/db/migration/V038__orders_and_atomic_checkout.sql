-- CommerceOS Phase 6A: Orders, Immutable Line/Addon Snapshots, Sequence Counters, Status History,
-- Tenant Idempotency Records, and Composite Tenant Foreign Key Attachment on V027/V034 Reservations.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.sequence_counters (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    series_type varchar(16) NOT NULL
        CHECK (series_type IN ('ORDER', 'INVOICE', 'CREDIT_NOTE')),
    fiscal_series varchar(32) NOT NULL
        CHECK (length(btrim(fiscal_series)) BETWEEN 1 AND 32),
    next_number bigint NOT NULL
        CHECK (next_number >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_sequence_counters_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_sequence_counters_tenant_series UNIQUE (tenant_id, series_type, fiscal_series),
    CONSTRAINT chk_sequence_counters_timestamps CHECK (updated_at >= created_at)
);

ALTER TABLE public.sequence_counters ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.sequence_counters FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.sequence_counters
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.sequence_counters FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.sequence_counters TO app_runtime;

CREATE TABLE public.orders (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    display_number varchar(32) NOT NULL
        CHECK (display_number ~ '^ORD-[0-9]{4}-[0-9]{5,}$'),
    customer_id uuid NULL,
    quote_id uuid NULL,
    cart_id uuid NULL,
    coupon_id uuid NULL,
    stock_reservation_group_id uuid NULL,
    coupon_redemption_id uuid NULL,
    parent_order_id uuid NULL,
    exchange_id uuid NULL,
    payment_method varchar(16) NOT NULL
        CHECK (payment_method IN ('PREPAID', 'COD')),
    is_test boolean NOT NULL DEFAULT false,
    guest_access_hash char(64) NULL,
    guest_access_expires_at timestamptz NULL,
    historical_customer_excluded boolean NOT NULL DEFAULT false,
    contact_snapshot jsonb NOT NULL,
    address_snapshot jsonb NOT NULL,
    policy_snapshot jsonb NOT NULL,
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    subtotal_paise bigint NOT NULL
        CHECK (subtotal_paise >= 0 AND subtotal_paise <= 9007199254740991),
    discount_paise bigint NOT NULL DEFAULT 0
        CHECK (discount_paise >= 0 AND discount_paise <= 9007199254740991),
    shipping_paise bigint NOT NULL DEFAULT 0
        CHECK (shipping_paise >= 0 AND shipping_paise <= 9007199254740991),
    shipping_discount_paise bigint NOT NULL DEFAULT 0
        CHECK (shipping_discount_paise >= 0 AND shipping_discount_paise <= 9007199254740991),
    cod_fee_paise bigint NOT NULL DEFAULT 0
        CHECK (cod_fee_paise >= 0 AND cod_fee_paise <= 9007199254740991),
    taxable_paise bigint NOT NULL
        CHECK (taxable_paise >= 0 AND taxable_paise <= 9007199254740991),
    cgst_paise bigint NOT NULL DEFAULT 0
        CHECK (cgst_paise >= 0 AND cgst_paise <= 9007199254740991),
    sgst_paise bigint NOT NULL DEFAULT 0
        CHECK (sgst_paise >= 0 AND sgst_paise <= 9007199254740991),
    utgst_paise bigint NOT NULL DEFAULT 0
        CHECK (utgst_paise >= 0 AND utgst_paise <= 9007199254740991),
    igst_paise bigint NOT NULL DEFAULT 0
        CHECK (igst_paise >= 0 AND igst_paise <= 9007199254740991),
    tax_paise bigint NOT NULL
        CHECK (
            tax_paise >= 0
            AND tax_paise <= 9007199254740991
            AND tax_paise = cgst_paise + sgst_paise + utgst_paise + igst_paise
        ),
    grand_total_paise bigint NOT NULL
        CHECK (
            grand_total_paise >= 0
            AND grand_total_paise <= 9007199254740991
            AND grand_total_paise = taxable_paise + tax_paise
        ),
    status varchar(24) NOT NULL
        CHECK (status IN ('PENDING_PAYMENT', 'CONFIRMED', 'PROCESSING', 'COMPLETED', 'CANCELLED', 'EXPIRED', 'RTO_RETURNED')),
    exception_flag boolean NOT NULL DEFAULT false,
    anonymized_at timestamptz NULL,
    reservation_expires_at timestamptz NULL,
    confirmed_at timestamptz NULL,
    expired_at timestamptz NULL,
    cancelled_at timestamptz NULL,
    completed_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_orders_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_orders_tenant_display_number UNIQUE (tenant_id, display_number),
    CONSTRAINT fk_orders_tenant_customer
        FOREIGN KEY (tenant_id, customer_id) REFERENCES public.customers(tenant_id, id),
    CONSTRAINT fk_orders_tenant_quote
        FOREIGN KEY (tenant_id, quote_id) REFERENCES public.checkout_quotes(tenant_id, id),
    CONSTRAINT fk_orders_tenant_cart
        FOREIGN KEY (tenant_id, cart_id) REFERENCES public.carts(tenant_id, id),
    CONSTRAINT fk_orders_tenant_coupon
        FOREIGN KEY (tenant_id, coupon_id) REFERENCES public.coupons(tenant_id, id),
    CONSTRAINT fk_orders_tenant_stock_res_group
        FOREIGN KEY (tenant_id, stock_reservation_group_id) REFERENCES public.stock_reservation_groups(tenant_id, id),
    CONSTRAINT fk_orders_tenant_coupon_redemption
        FOREIGN KEY (tenant_id, coupon_redemption_id) REFERENCES public.coupon_redemptions(tenant_id, id),
    CONSTRAINT fk_orders_tenant_parent
        FOREIGN KEY (tenant_id, parent_order_id) REFERENCES public.orders(tenant_id, id),
    CONSTRAINT chk_orders_guest_access_hash
        CHECK (guest_access_hash IS NULL OR guest_access_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_orders_guest_access_expiry
        CHECK ((guest_access_hash IS NULL) = (guest_access_expires_at IS NULL)),
    CONSTRAINT chk_orders_owner_exclusive
        CHECK (customer_id IS NULL OR guest_access_hash IS NULL),
    CONSTRAINT chk_orders_contact_object CHECK (jsonb_typeof(contact_snapshot) = 'object'),
    CONSTRAINT chk_orders_address_object CHECK (jsonb_typeof(address_snapshot) = 'object'),
    CONSTRAINT chk_orders_policy_object CHECK (jsonb_typeof(policy_snapshot) = 'object'),
    CONSTRAINT chk_orders_timestamps CHECK (updated_at >= created_at)
);

CREATE UNIQUE INDEX uk_orders_tenant_quote
    ON public.orders (tenant_id, quote_id)
    WHERE quote_id IS NOT NULL;

CREATE INDEX idx_orders_tenant_status_created
    ON public.orders (tenant_id, status, created_at DESC, id DESC);

CREATE INDEX idx_orders_tenant_created
    ON public.orders (tenant_id, created_at DESC, id DESC);

CREATE INDEX idx_orders_tenant_customer
    ON public.orders (tenant_id, customer_id, created_at DESC, id DESC)
    WHERE customer_id IS NOT NULL;

CREATE INDEX idx_orders_tenant_reservation_group
    ON public.orders (tenant_id, stock_reservation_group_id)
    WHERE stock_reservation_group_id IS NOT NULL;

ALTER TABLE public.orders ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.orders FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.orders
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.orders FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.orders TO app_runtime;

CREATE TABLE public.order_items (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    product_id uuid NOT NULL,
    variant_id uuid NOT NULL,
    cart_line_id varchar(64) NOT NULL
        CHECK (length(btrim(cart_line_id)) BETWEEN 1 AND 64),
    product_slug_snapshot varchar(160) NOT NULL,
    sku_snapshot varchar(80) NOT NULL,
    title_snapshot varchar(255) NOT NULL,
    option_signature_snapshot varchar(255) NOT NULL,
    options_snapshot jsonb NOT NULL DEFAULT '{}'::jsonb,
    hsn_code varchar(16) NULL,
    tax_class varchar(24) NOT NULL,
    tax_rule_id uuid NULL,
    tax_rule_version bigint NULL,
    gst_rate_bps integer NOT NULL
        CHECK (gst_rate_bps >= 0 AND gst_rate_bps <= 10000),
    cod_allowed_snapshot boolean NOT NULL,
    ordered_qty integer NOT NULL
        CHECK (ordered_qty > 0),
    allocated_qty integer NOT NULL DEFAULT 0
        CHECK (allocated_qty >= 0 AND allocated_qty <= ordered_qty),
    cancelled_qty integer NOT NULL DEFAULT 0
        CHECK (cancelled_qty >= 0 AND cancelled_qty <= ordered_qty),
    shipped_qty integer NOT NULL DEFAULT 0
        CHECK (shipped_qty >= 0 AND shipped_qty <= allocated_qty),
    delivered_qty integer NOT NULL DEFAULT 0
        CHECK (delivered_qty >= 0 AND delivered_qty <= shipped_qty),
    returned_qty integer NOT NULL DEFAULT 0
        CHECK (returned_qty >= 0 AND returned_qty <= delivered_qty),
    replacement_qty integer NOT NULL DEFAULT 0
        CHECK (replacement_qty >= 0 AND replacement_qty <= returned_qty),
    refunded_qty integer NOT NULL DEFAULT 0
        CHECK (refunded_qty >= 0 AND refunded_qty <= ordered_qty),
    unit_price_paise bigint NOT NULL
        CHECK (unit_price_paise >= 0 AND unit_price_paise <= 9007199254740991),
    addon_unit_total_paise bigint NOT NULL DEFAULT 0
        CHECK (addon_unit_total_paise >= 0 AND addon_unit_total_paise <= 9007199254740991),
    configured_unit_price_paise bigint NOT NULL
        CHECK (
            configured_unit_price_paise >= 0
            AND configured_unit_price_paise <= 9007199254740991
            AND configured_unit_price_paise = unit_price_paise + addon_unit_total_paise
        ),
    addon_total_paise bigint NOT NULL DEFAULT 0
        CHECK (addon_total_paise >= 0 AND addon_total_paise <= 9007199254740991),
    line_subtotal_paise bigint NOT NULL
        CHECK (line_subtotal_paise >= 0 AND line_subtotal_paise <= 9007199254740991),
    discount_paise bigint NOT NULL DEFAULT 0
        CHECK (discount_paise >= 0 AND discount_paise <= line_subtotal_paise),
    taxable_paise bigint NOT NULL
        CHECK (taxable_paise >= 0 AND taxable_paise <= 9007199254740991),
    cgst_paise bigint NOT NULL DEFAULT 0
        CHECK (cgst_paise >= 0 AND cgst_paise <= 9007199254740991),
    sgst_paise bigint NOT NULL DEFAULT 0
        CHECK (sgst_paise >= 0 AND sgst_paise <= 9007199254740991),
    utgst_paise bigint NOT NULL DEFAULT 0
        CHECK (utgst_paise >= 0 AND utgst_paise <= 9007199254740991),
    igst_paise bigint NOT NULL DEFAULT 0
        CHECK (igst_paise >= 0 AND igst_paise <= 9007199254740991),
    shipping_paise bigint NOT NULL DEFAULT 0
        CHECK (shipping_paise >= 0 AND shipping_paise <= 9007199254740991),
    line_total_paise bigint NOT NULL
        CHECK (line_total_paise >= 0 AND line_total_paise <= 9007199254740991),
    has_addons boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_order_items_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_order_items_tenant_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id),
    CONSTRAINT fk_order_items_tenant_product
        FOREIGN KEY (tenant_id, product_id) REFERENCES public.products(tenant_id, id),
    CONSTRAINT fk_order_items_tenant_variant
        FOREIGN KEY (tenant_id, variant_id) REFERENCES public.product_variants(tenant_id, id),
    CONSTRAINT chk_order_items_options_object CHECK (jsonb_typeof(options_snapshot) = 'object'),
    CONSTRAINT chk_order_items_alloc_cancel CHECK (allocated_qty + cancelled_qty <= ordered_qty)
);

CREATE INDEX idx_order_items_order_line
    ON public.order_items (tenant_id, order_id, created_at ASC, id ASC);

ALTER TABLE public.order_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.order_items FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.order_items
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.order_items FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.order_items TO app_runtime;

CREATE TABLE public.order_item_addons (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_item_id uuid NOT NULL,
    addon_definition_id uuid NULL,
    addon_code_snapshot varchar(64) NOT NULL,
    type varchar(24) NOT NULL
        CHECK (type IN ('TEXT', 'NUMBER', 'OPTION_COMPONENT')),
    label_snapshot varchar(160) NOT NULL,
    input_value varchar(255) NULL,
    configuration_hash_snapshot char(64) NULL,
    quantity integer NOT NULL
        CHECK (quantity > 0),
    price_paise bigint NOT NULL DEFAULT 0
        CHECK (price_paise >= 0 AND price_paise <= 9007199254740991),
    tax_paise bigint NOT NULL DEFAULT 0
        CHECK (tax_paise >= 0 AND tax_paise <= 9007199254740991),
    component_variant_id_snapshot uuid NULL,
    component_units_per_item integer NOT NULL DEFAULT 0
        CHECK (component_units_per_item >= 0),
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_order_item_addons_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_order_item_addons_tenant_item
        FOREIGN KEY (tenant_id, order_item_id) REFERENCES public.order_items(tenant_id, id),
    CONSTRAINT fk_order_item_addons_tenant_def
        FOREIGN KEY (tenant_id, addon_definition_id) REFERENCES public.addon_definitions(tenant_id, id),
    CONSTRAINT fk_order_item_addons_tenant_comp_var
        FOREIGN KEY (tenant_id, component_variant_id_snapshot) REFERENCES public.product_variants(tenant_id, id)
);

CREATE INDEX idx_order_item_addons_item_order
    ON public.order_item_addons (tenant_id, order_item_id, created_at ASC, id ASC);

ALTER TABLE public.order_item_addons ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.order_item_addons FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.order_item_addons
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.order_item_addons FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.order_item_addons TO app_runtime;

CREATE TABLE public.order_status_history (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    prior_status varchar(24) NULL
        CHECK (prior_status IS NULL OR prior_status IN ('PENDING_PAYMENT', 'CONFIRMED', 'PROCESSING', 'COMPLETED', 'CANCELLED', 'EXPIRED', 'RTO_RETURNED')),
    new_status varchar(24) NOT NULL
        CHECK (new_status IN ('PENDING_PAYMENT', 'CONFIRMED', 'PROCESSING', 'COMPLETED', 'CANCELLED', 'EXPIRED', 'RTO_RETURNED')),
    actor varchar(128) NOT NULL
        CHECK (length(btrim(actor)) BETWEEN 1 AND 128),
    actor_type varchar(32) NOT NULL
        CHECK (actor_type IN ('SHOPPER', 'MERCHANT_USER', 'PLATFORM_USER', 'SYSTEM', 'WEBHOOK')),
    reason varchar(300) NOT NULL
        CHECK (length(btrim(reason)) BETWEEN 1 AND 300),
    occurred_at timestamptz NOT NULL,
    correlation_id varchar(128) NULL,
    CONSTRAINT uk_order_status_history_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_order_status_history_tenant_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id)
);

CREATE INDEX idx_order_status_history_order_time
    ON public.order_status_history (tenant_id, order_id, occurred_at ASC, id ASC);

ALTER TABLE public.order_status_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.order_status_history FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.order_status_history
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.order_status_history FROM PUBLIC;
-- Append-only status transition audit ledger: zero UPDATE or DELETE for app_runtime.
GRANT SELECT, INSERT ON TABLE public.order_status_history TO app_runtime;

CREATE TABLE public.idempotency_records (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    actor_scope varchar(160) NOT NULL
        CHECK (length(btrim(actor_scope)) BETWEEN 1 AND 160),
    operation varchar(64) NOT NULL
        CHECK (length(btrim(operation)) BETWEEN 1 AND 64),
    key_hash char(64) NOT NULL
        CHECK (key_hash ~ '^[0-9a-f]{64}$'),
    request_hash char(64) NOT NULL
        CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    resource_id uuid NULL,
    response_state varchar(32) NOT NULL
        CHECK (response_state IN ('IN_PROGRESS', 'COMPLETED', 'FAILED')),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_idempotency_records_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_idempotency_records_scope UNIQUE (tenant_id, actor_scope, operation, key_hash),
    CONSTRAINT chk_idempotency_records_timestamps CHECK (expires_at > created_at AND updated_at >= created_at)
);

CREATE INDEX idx_idempotency_records_expires_at
    ON public.idempotency_records (expires_at);

ALTER TABLE public.idempotency_records ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.idempotency_records FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.idempotency_records
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.idempotency_records FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.idempotency_records TO app_runtime;

-- Attach deferred composite tenant foreign keys reserved in V027 (inventory) and V034 (coupons).
ALTER TABLE public.stock_reservation_groups
    ADD CONSTRAINT fk_stock_res_groups_tenant_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id);

ALTER TABLE public.stock_reservations
    ADD CONSTRAINT fk_stock_reservations_tenant_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id);

ALTER TABLE public.stock_reservations
    ADD CONSTRAINT fk_stock_reservations_tenant_order_item
        FOREIGN KEY (tenant_id, order_item_id) REFERENCES public.order_items(tenant_id, id);

ALTER TABLE public.stock_reservations
    ADD CONSTRAINT fk_stock_reservations_tenant_order_item_addon
        FOREIGN KEY (tenant_id, order_item_addon_id) REFERENCES public.order_item_addons(tenant_id, id);

ALTER TABLE public.coupon_redemptions
    ADD CONSTRAINT fk_coupon_redemptions_tenant_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id);

CREATE INDEX idx_stock_reservations_tenant_order
    ON public.stock_reservations (tenant_id, order_id)
    WHERE order_id IS NOT NULL;

CREATE INDEX idx_coupon_redemptions_tenant_order
    ON public.coupon_redemptions (tenant_id, order_id)
    WHERE order_id IS NOT NULL;
