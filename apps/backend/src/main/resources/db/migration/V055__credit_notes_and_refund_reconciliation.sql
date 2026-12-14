-- CommerceOS Phase 7C.5: Durable refund-to-credit-note reconciliation links under FORCE RLS
-- protecting multi-invoice split allocations and immutable CREDIT_NOTE history.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.refund_credit_note_links (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    refund_id uuid NOT NULL,
    order_id uuid NOT NULL,
    original_invoice_id uuid NOT NULL,
    credit_note_id uuid NOT NULL,
    operation_key varchar(160) NOT NULL
        CHECK (length(btrim(operation_key)) BETWEEN 1 AND 160),
    allocated_subtotal_paise bigint NOT NULL
        CHECK (allocated_subtotal_paise >= 0 AND allocated_subtotal_paise <= 9007199254740991),
    allocated_discount_paise bigint NOT NULL
        CHECK (allocated_discount_paise >= 0 AND allocated_discount_paise <= 9007199254740991),
    allocated_shipping_paise bigint NOT NULL
        CHECK (allocated_shipping_paise >= 0 AND allocated_shipping_paise <= 9007199254740991),
    allocated_shipping_discount_paise bigint NOT NULL
        CHECK (allocated_shipping_discount_paise >= 0 AND allocated_shipping_discount_paise <= 9007199254740991),
    allocated_cod_fee_paise bigint NOT NULL
        CHECK (allocated_cod_fee_paise >= 0 AND allocated_cod_fee_paise <= 9007199254740991),
    allocated_taxable_paise bigint NOT NULL
        CHECK (allocated_taxable_paise >= 0 AND allocated_taxable_paise <= 9007199254740991),
    allocated_tax_paise bigint NOT NULL
        CHECK (allocated_tax_paise >= 0 AND allocated_tax_paise <= 9007199254740991),
    allocated_total_paise bigint NOT NULL
        CHECK (
            allocated_total_paise >= 0
            AND allocated_total_paise <= 9007199254740991
            AND allocated_total_paise = allocated_taxable_paise + allocated_tax_paise
        ),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uk_refund_cn_links_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_refund_cn_links_refund_invoice UNIQUE (tenant_id, refund_id, original_invoice_id),
    CONSTRAINT uk_refund_cn_links_credit_note UNIQUE (tenant_id, credit_note_id),
    CONSTRAINT uk_refund_cn_links_operation UNIQUE (tenant_id, original_invoice_id, operation_key),
    CONSTRAINT fk_refund_cn_links_tenant_refund
        FOREIGN KEY (tenant_id, refund_id) REFERENCES public.refunds(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT fk_refund_cn_links_tenant_order
        FOREIGN KEY (tenant_id, order_id) REFERENCES public.orders(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT fk_refund_cn_links_tenant_original_invoice
        FOREIGN KEY (tenant_id, original_invoice_id) REFERENCES public.invoices(tenant_id, id) ON DELETE RESTRICT,
    CONSTRAINT fk_refund_cn_links_tenant_credit_note
        FOREIGN KEY (tenant_id, credit_note_id) REFERENCES public.invoices(tenant_id, id) ON DELETE RESTRICT
);

CREATE INDEX idx_refund_cn_links_tenant_order
    ON public.refund_credit_note_links (tenant_id, order_id, created_at ASC, id ASC);

CREATE INDEX idx_refund_cn_links_tenant_refund
    ON public.refund_credit_note_links (tenant_id, refund_id);

CREATE INDEX idx_refund_cn_links_tenant_orig_invoice
    ON public.refund_credit_note_links (tenant_id, original_invoice_id);

ALTER TABLE public.refund_credit_note_links ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.refund_credit_note_links FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.refund_credit_note_links
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.refund_credit_note_links FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.refund_credit_note_links TO app_runtime;
