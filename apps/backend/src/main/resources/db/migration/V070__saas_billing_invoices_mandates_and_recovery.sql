-- CommerceOS Phase 10D.4: B2B SaaS Billing Invoices, Mandate/Pre-Debit State & Renewal Recovery
-- Forward-only migration executed strictly as migration_owner.
-- Completely isolated from merchant commerce public.invoices / credit_notes / sequence_counters.
-- Enforces FORCE RLS on public.billing_invoices (84th tenant FORCE RLS table), exact paise CHECK
-- constraints, immutable financial snapshot trigger, and column-level UPDATE grant strictly for
-- object_key NULL -> non-NULL attachment after private S3 PDF upload.

ALTER TABLE public.subscriptions
    ADD COLUMN mandate_status varchar(32) NOT NULL DEFAULT 'NOT_SETUP'
        CHECK (mandate_status IN (
            'NOT_SETUP', 'PENDING_AUTHORIZATION', 'AUTHORIZED', 'FAILED', 'REVOKED', 'CANCELLED'
        )),
    ADD COLUMN mandate_authorized_at timestamptz NULL,
    ADD COLUMN mandate_failed_at timestamptz NULL,
    ADD COLUMN mandate_revoked_at timestamptz NULL,
    ADD COLUMN mandate_last_error varchar(160) NULL,
    ADD COLUMN mandate_max_amount_paise bigint NULL
        CHECK (mandate_max_amount_paise IS NULL OR mandate_max_amount_paise >= 0),
    ADD COLUMN next_charge_at timestamptz NULL,
    ADD COLUMN pre_debit_status varchar(32) NOT NULL DEFAULT 'NOT_SCHEDULED'
        CHECK (pre_debit_status IN (
            'NOT_SCHEDULED', 'ELIGIBLE', 'QUEUED', 'NOTIFIED_PROVIDER', 'FAILED', 'NOT_REQUIRED'
        )),
    ADD COLUMN pre_debit_notified_at timestamptz NULL,
    ADD COLUMN pre_debit_scheduled_for timestamptz NULL,
    ADD COLUMN pre_debit_reference varchar(128) NULL,
    ADD COLUMN renewal_failure_count integer NOT NULL DEFAULT 0
        CHECK (renewal_failure_count >= 0),
    ADD COLUMN last_renewal_failure_at timestamptz NULL,
    ADD COLUMN next_retry_at timestamptz NULL,
    ADD COLUMN grace_started_at timestamptz NULL;

CREATE INDEX idx_subscriptions_grace_expiry
    ON public.subscriptions (grace_end ASC, id ASC)
    WHERE state = 'PAST_DUE' AND grace_end IS NOT NULL;

CREATE INDEX idx_subscriptions_pre_debit_due
    ON public.subscriptions (next_charge_at ASC, id ASC)
    WHERE state = 'ACTIVE' AND next_charge_at IS NOT NULL;

-- Global platform SaaS B2B invoice numbering sequence (distinct from tenant commerce sequence_counters).
CREATE TABLE public.platform_invoice_sequences (
    fiscal_series varchar(16) PRIMARY KEY
        CHECK (length(btrim(fiscal_series)) BETWEEN 4 AND 16),
    next_number bigint NOT NULL CHECK (next_number >= 1),
    updated_at timestamptz NOT NULL
);

REVOKE ALL ON TABLE public.platform_invoice_sequences FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.platform_invoice_sequences TO app_runtime;

-- Tenant-scoped immutable B2B SaaS billing invoices (distinct from merchant commerce public.invoices).
CREATE TABLE public.billing_invoices (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    subscription_id uuid NOT NULL,
    invoice_number varchar(48) NOT NULL
        CHECK (length(btrim(invoice_number)) BETWEEN 4 AND 48),
    fiscal_series varchar(16) NOT NULL
        CHECK (length(btrim(fiscal_series)) BETWEEN 4 AND 16),
    external_invoice_id varchar(128) NOT NULL
        CHECK (length(btrim(external_invoice_id)) BETWEEN 1 AND 128),
    provider varchar(32) NOT NULL CHECK (provider IN ('RAZORPAY')),
    provider_payment_id varchar(128) NULL,
    plan_code varchar(32) NOT NULL,
    plan_version integer NOT NULL CHECK (plan_version >= 1),
    billing_interval varchar(16) NOT NULL CHECK (billing_interval IN ('MONTHLY', 'ANNUAL')),
    period_start timestamptz NOT NULL,
    period_end timestamptz NOT NULL,
    currency char(3) NOT NULL CHECK (currency = 'INR'),
    base_amount_paise bigint NOT NULL CHECK (base_amount_paise >= 0),
    tax_rate_bps integer NOT NULL DEFAULT 0 CHECK (tax_rate_bps BETWEEN 0 AND 10000),
    cgst_paise bigint NOT NULL DEFAULT 0 CHECK (cgst_paise >= 0),
    sgst_paise bigint NOT NULL DEFAULT 0 CHECK (sgst_paise >= 0),
    igst_paise bigint NOT NULL DEFAULT 0 CHECK (igst_paise >= 0),
    tax_paise bigint NOT NULL DEFAULT 0 CHECK (tax_paise >= 0),
    total_amount_paise bigint NOT NULL CHECK (total_amount_paise >= 0),
    supply_type varchar(32) NOT NULL
        CHECK (supply_type IN ('UNCONFIGURED_PROVISIONAL', 'INTRA_STATE', 'INTER_STATE')),
    seller_legal_name varchar(160) NULL,
    seller_gstin varchar(32) NULL,
    seller_state_code varchar(8) NULL,
    merchant_legal_name varchar(160) NOT NULL,
    merchant_gstin varchar(32) NULL,
    place_of_supply varchar(8) NULL,
    sac_code varchar(16) NULL,
    gst_provisional boolean NOT NULL DEFAULT true,
    state varchar(24) NOT NULL CHECK (state IN ('PAID', 'VOID')),
    snapshot_json jsonb NOT NULL,
    object_key varchar(255) NULL,
    issued_at timestamptz NOT NULL,
    paid_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT uk_billing_invoices_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_billing_invoices_tenant_ext_inv UNIQUE (tenant_id, external_invoice_id),
    CONSTRAINT uk_billing_invoices_tenant_number UNIQUE (tenant_id, invoice_number),
    CONSTRAINT uk_billing_invoices_tenant_cycle UNIQUE (tenant_id, subscription_id, period_start, period_end),
    CONSTRAINT fk_billing_invoices_subscription
        FOREIGN KEY (tenant_id, subscription_id)
        REFERENCES public.subscriptions(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_billing_invoices_tax_sum CHECK (tax_paise = cgst_paise + sgst_paise + igst_paise),
    CONSTRAINT chk_billing_invoices_total CHECK (total_amount_paise = base_amount_paise + tax_paise),
    CONSTRAINT chk_billing_invoices_period CHECK (period_end > period_start)
);

CREATE INDEX idx_billing_invoices_tenant_issued
    ON public.billing_invoices (tenant_id, issued_at DESC, id DESC);

CREATE FUNCTION public.enforce_billing_invoice_immutability()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'public.billing_invoices rows are immutable and cannot be deleted';
    END IF;
    IF OLD.object_key IS NOT NULL AND NEW.object_key IS DISTINCT FROM OLD.object_key THEN
        RAISE EXCEPTION 'public.billing_invoices.object_key cannot be overwritten once attached';
    END IF;
    IF NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
        OR NEW.subscription_id IS DISTINCT FROM OLD.subscription_id
        OR NEW.invoice_number IS DISTINCT FROM OLD.invoice_number
        OR NEW.external_invoice_id IS DISTINCT FROM OLD.external_invoice_id
        OR NEW.base_amount_paise IS DISTINCT FROM OLD.base_amount_paise
        OR NEW.tax_paise IS DISTINCT FROM OLD.tax_paise
        OR NEW.total_amount_paise IS DISTINCT FROM OLD.total_amount_paise
        OR NEW.snapshot_json IS DISTINCT FROM OLD.snapshot_json THEN
        RAISE EXCEPTION 'public.billing_invoices financial snapshots are immutable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_billing_invoices_immutable
    BEFORE UPDATE OR DELETE ON public.billing_invoices
    FOR EACH ROW
    EXECUTE FUNCTION public.enforce_billing_invoice_immutability();

ALTER TABLE public.billing_invoices ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.billing_invoices FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation_policy ON public.billing_invoices
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.billing_invoices FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.billing_invoices TO app_runtime;
GRANT UPDATE (object_key) ON TABLE public.billing_invoices TO app_runtime;
