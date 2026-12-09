-- CommerceOS Phase 7A: Manual Fulfilment Shipments, Shipment Items, Immutable Invoices & Invoice Items.
-- Forward-only migration executed strictly as migration_owner. V001..V043 remain unmodified.

-- Composite uniqueness on order_items allows shipment_items and invoice_items to enforce
-- same-tenant AND same-order referential integrity directly at the PostgreSQL foreign-key layer.
ALTER TABLE public.order_items
    ADD CONSTRAINT uk_order_items_tenant_id_order UNIQUE (tenant_id, id, order_id);

CREATE TABLE public.shipments (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    origin_location_id uuid NOT NULL,
    carrier varchar(120) NOT NULL
        CHECK (length(btrim(carrier)) BETWEEN 1 AND 120),
    tracking_number varchar(120) NULL
        CHECK (tracking_number IS NULL OR length(btrim(tracking_number)) BETWEEN 1 AND 120),
    tracking_url varchar(512) NULL
        CHECK (tracking_url IS NULL OR tracking_url ~ '^https://[A-Za-z0-9.-]+(:[0-9]+)?(/.*)?$'),
    state varchar(32) NOT NULL
        CHECK (
            state IN (
                'DRAFT',
                'PACKED',
                'SHIPPED',
                'DELIVERED',
                'DELIVERY_EXCEPTION',
                'RTO',
                'RETURNED_TO_ORIGIN'
            )
        ),
    operation_key varchar(128) NOT NULL
        CHECK (length(btrim(operation_key)) BETWEEN 1 AND 128),
    address_snapshot jsonb NOT NULL,
    charge_paise bigint NOT NULL DEFAULT 0
        CHECK (charge_paise >= 0 AND charge_paise <= 9007199254740991),
    created_by varchar(128) NOT NULL
        CHECK (length(btrim(created_by)) BETWEEN 1 AND 128),
    packed_by varchar(128) NULL
        CHECK (packed_by IS NULL OR length(btrim(packed_by)) BETWEEN 1 AND 128),
    packed_at timestamptz NULL,
    dispatched_by varchar(128) NULL
        CHECK (dispatched_by IS NULL OR length(btrim(dispatched_by)) BETWEEN 1 AND 128),
    shipped_at timestamptz NULL,
    delivered_by varchar(128) NULL
        CHECK (delivered_by IS NULL OR length(btrim(delivered_by)) BETWEEN 1 AND 128),
    delivered_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_shipments_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_shipments_tenant_id_order UNIQUE (tenant_id, id, order_id),
    CONSTRAINT uk_shipments_tenant_op_key UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_shipments_tenant_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id),
    CONSTRAINT fk_shipments_tenant_origin
        FOREIGN KEY (tenant_id, origin_location_id) REFERENCES public.stock_locations(tenant_id, id),
    CONSTRAINT chk_shipments_address_object CHECK (jsonb_typeof(address_snapshot) = 'object'),
    CONSTRAINT chk_shipments_state_fields CHECK (
        (
            state = 'DRAFT'
            AND packed_at IS NULL AND packed_by IS NULL
            AND shipped_at IS NULL AND dispatched_by IS NULL
            AND delivered_at IS NULL AND delivered_by IS NULL
        ) OR (
            state = 'PACKED'
            AND packed_at IS NOT NULL AND packed_by IS NOT NULL
            AND shipped_at IS NULL AND dispatched_by IS NULL
            AND delivered_at IS NULL AND delivered_by IS NULL
        ) OR (
            state IN ('SHIPPED', 'DELIVERY_EXCEPTION', 'RTO')
            AND packed_at IS NOT NULL AND packed_by IS NOT NULL
            AND shipped_at IS NOT NULL AND dispatched_by IS NOT NULL
            AND delivered_at IS NULL AND delivered_by IS NULL
        ) OR (
            state = 'DELIVERED'
            AND packed_at IS NOT NULL AND packed_by IS NOT NULL
            AND shipped_at IS NOT NULL AND dispatched_by IS NOT NULL
            AND delivered_at IS NOT NULL AND delivered_by IS NOT NULL
        ) OR (
            state = 'RETURNED_TO_ORIGIN'
            AND packed_at IS NOT NULL AND packed_by IS NOT NULL
            AND shipped_at IS NOT NULL AND dispatched_by IS NOT NULL
        )
    ),
    CONSTRAINT chk_shipments_timestamps CHECK (
        updated_at >= created_at
        AND (packed_at IS NULL OR packed_at >= created_at)
        AND (shipped_at IS NULL OR (packed_at IS NOT NULL AND shipped_at >= packed_at))
        AND (delivered_at IS NULL OR (shipped_at IS NOT NULL AND delivered_at >= shipped_at))
    )
);

CREATE INDEX idx_shipments_tenant_order
    ON public.shipments (tenant_id, order_id, created_at ASC, id ASC);

CREATE INDEX idx_shipments_tenant_state
    ON public.shipments (tenant_id, state, created_at DESC, id DESC);

ALTER TABLE public.shipments ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shipments FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shipments
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.shipments FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.shipments TO app_runtime;

CREATE TABLE public.shipment_items (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    shipment_id uuid NOT NULL,
    order_id uuid NOT NULL,
    order_item_id uuid NOT NULL,
    quantity integer NOT NULL
        CHECK (quantity > 0),
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_shipment_items_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_shipment_items_shipment_item UNIQUE (tenant_id, shipment_id, order_item_id),
    CONSTRAINT fk_shipment_items_tenant_shipment
        FOREIGN KEY (tenant_id, shipment_id, order_id) REFERENCES public.shipments(tenant_id, id, order_id),
    CONSTRAINT fk_shipment_items_tenant_order_item
        FOREIGN KEY (tenant_id, order_item_id, order_id) REFERENCES public.order_items(tenant_id, id, order_id)
);

CREATE INDEX idx_shipment_items_order_item
    ON public.shipment_items (tenant_id, order_item_id, created_at ASC, id ASC);

ALTER TABLE public.shipment_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.shipment_items FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.shipment_items
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.shipment_items FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.shipment_items TO app_runtime;

CREATE TABLE public.invoices (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    shipment_id uuid NULL,
    type varchar(24) NOT NULL
        CHECK (type IN ('INVOICE', 'CREDIT_NOTE')),
    document_kind varchar(32) NOT NULL
        CHECK (document_kind IN ('TAX_INVOICE', 'BILL_OF_SUPPLY', 'COMPOSITION_BILL_OF_SUPPLY', 'CREDIT_NOTE')),
    original_invoice_id uuid NULL,
    fiscal_series varchar(32) NOT NULL
        CHECK (fiscal_series ~ '^[A-Z0-9][A-Z0-9_-]{0,31}$'),
    invoice_number varchar(64) NOT NULL
        CHECK (length(btrim(invoice_number)) BETWEEN 1 AND 64),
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
    snapshot jsonb NOT NULL
        CHECK (jsonb_typeof(snapshot) = 'object'),
    issued_by varchar(128) NOT NULL
        CHECK (length(btrim(issued_by)) BETWEEN 1 AND 128),
    issued_at timestamptz NOT NULL,
    pdf_status varchar(24) NOT NULL DEFAULT 'PENDING'
        CHECK (pdf_status IN ('PENDING', 'READY', 'FAILED')),
    object_key varchar(255) NULL
        CHECK (object_key IS NULL OR length(btrim(object_key)) BETWEEN 1 AND 255),
    pdf_sha256 char(64) NULL
        CHECK (pdf_sha256 IS NULL OR pdf_sha256 ~ '^[0-9a-f]{64}$'),
    pdf_size_bytes bigint NULL
        CHECK (pdf_size_bytes IS NULL OR pdf_size_bytes > 0),
    pdf_generated_at timestamptz NULL,
    pdf_last_error varchar(255) NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_invoices_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_invoices_tenant_series_number UNIQUE (tenant_id, fiscal_series, invoice_number),
    CONSTRAINT fk_invoices_tenant_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id),
    CONSTRAINT fk_invoices_tenant_shipment
        FOREIGN KEY (tenant_id, shipment_id, order_id) REFERENCES public.shipments(tenant_id, id, order_id),
    CONSTRAINT fk_invoices_tenant_original
        FOREIGN KEY (tenant_id, original_invoice_id) REFERENCES public.invoices(tenant_id, id),
    CONSTRAINT chk_invoices_type_kind CHECK (
        (
            type = 'INVOICE'
            AND document_kind IN ('TAX_INVOICE', 'BILL_OF_SUPPLY', 'COMPOSITION_BILL_OF_SUPPLY')
            AND original_invoice_id IS NULL
        ) OR (
            type = 'CREDIT_NOTE'
            AND document_kind = 'CREDIT_NOTE'
            AND original_invoice_id IS NOT NULL
        )
    ),
    CONSTRAINT chk_invoices_pdf_fields CHECK (
        (
            pdf_status = 'READY'
            AND object_key IS NOT NULL
            AND pdf_sha256 IS NOT NULL
            AND pdf_size_bytes IS NOT NULL
            AND pdf_generated_at IS NOT NULL
        ) OR (
            pdf_status IN ('PENDING', 'FAILED')
        )
    ),
    CONSTRAINT chk_invoices_timestamps CHECK (
        updated_at >= created_at
        AND issued_at >= created_at
        AND (pdf_generated_at IS NULL OR pdf_generated_at >= issued_at)
    )
);

CREATE UNIQUE INDEX uk_invoices_tenant_shipment_invoice
    ON public.invoices (tenant_id, shipment_id)
    WHERE shipment_id IS NOT NULL AND type = 'INVOICE';

CREATE INDEX idx_invoices_tenant_order
    ON public.invoices (tenant_id, order_id, issued_at ASC, id ASC);

CREATE OR REPLACE FUNCTION public.protect_invoice_financial_immutability()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.id <> OLD.id
        OR NEW.tenant_id <> OLD.tenant_id
        OR NEW.order_id <> OLD.order_id
        OR NEW.shipment_id IS DISTINCT FROM OLD.shipment_id
        OR NEW.type <> OLD.type
        OR NEW.document_kind <> OLD.document_kind
        OR NEW.original_invoice_id IS DISTINCT FROM OLD.original_invoice_id
        OR NEW.fiscal_series <> OLD.fiscal_series
        OR NEW.invoice_number <> OLD.invoice_number
        OR NEW.currency <> OLD.currency
        OR NEW.subtotal_paise <> OLD.subtotal_paise
        OR NEW.discount_paise <> OLD.discount_paise
        OR NEW.shipping_paise <> OLD.shipping_paise
        OR NEW.shipping_discount_paise <> OLD.shipping_discount_paise
        OR NEW.cod_fee_paise <> OLD.cod_fee_paise
        OR NEW.taxable_paise <> OLD.taxable_paise
        OR NEW.cgst_paise <> OLD.cgst_paise
        OR NEW.sgst_paise <> OLD.sgst_paise
        OR NEW.utgst_paise <> OLD.utgst_paise
        OR NEW.igst_paise <> OLD.igst_paise
        OR NEW.tax_paise <> OLD.tax_paise
        OR NEW.grand_total_paise <> OLD.grand_total_paise
        OR NEW.snapshot IS DISTINCT FROM OLD.snapshot
        OR NEW.issued_by <> OLD.issued_by
        OR NEW.issued_at <> OLD.issued_at
        OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'Issued invoice commercial identity and financial fields are immutable (invoice_id=%)', OLD.id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_invoices_protect_financial_immutability
    BEFORE UPDATE ON public.invoices
    FOR EACH ROW
    EXECUTE FUNCTION public.protect_invoice_financial_immutability();

ALTER TABLE public.invoices ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.invoices FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.invoices
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.invoices FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.invoices TO app_runtime;

CREATE TABLE public.invoice_items (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    invoice_id uuid NOT NULL,
    order_id uuid NOT NULL,
    order_item_id uuid NOT NULL,
    quantity integer NOT NULL
        CHECK (quantity > 0),
    sku_snapshot varchar(80) NOT NULL,
    title_snapshot varchar(255) NOT NULL,
    hsn_code varchar(16) NULL,
    tax_class varchar(24) NOT NULL,
    gst_rate_bps integer NOT NULL
        CHECK (gst_rate_bps >= 0 AND gst_rate_bps <= 10000),
    subtotal_paise bigint NOT NULL
        CHECK (subtotal_paise >= 0 AND subtotal_paise <= 9007199254740991),
    discount_paise bigint NOT NULL DEFAULT 0
        CHECK (discount_paise >= 0 AND discount_paise <= subtotal_paise),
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
    line_total_paise bigint NOT NULL
        CHECK (
            line_total_paise >= 0
            AND line_total_paise <= 9007199254740991
            AND line_total_paise = taxable_paise + tax_paise
        ),
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_invoice_items_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_invoice_items_invoice_item UNIQUE (tenant_id, invoice_id, order_item_id),
    CONSTRAINT fk_invoice_items_tenant_invoice
        FOREIGN KEY (tenant_id, invoice_id) REFERENCES public.invoices(tenant_id, id),
    CONSTRAINT fk_invoice_items_tenant_order_item
        FOREIGN KEY (tenant_id, order_item_id, order_id) REFERENCES public.order_items(tenant_id, id, order_id)
);

CREATE INDEX idx_invoice_items_order_item
    ON public.invoice_items (tenant_id, order_item_id, created_at ASC, id ASC);

ALTER TABLE public.invoice_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.invoice_items FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.invoice_items
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.invoice_items FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.invoice_items TO app_runtime;
