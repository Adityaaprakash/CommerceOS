-- CommerceOS Phase 6D.1 / 6D.2: Tenant-Scoped COD Collection Obligations and Lifecycle Ledger.
-- Forward-only migration executed strictly as migration_owner.

ALTER TABLE public.orders
    ADD CONSTRAINT uk_orders_tenant_id_payment_method UNIQUE (tenant_id, id, payment_method);

CREATE TABLE public.cod_collections (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    payment_method varchar(16) NOT NULL DEFAULT 'COD'
        CHECK (payment_method = 'COD'),
    expected_amount_paise bigint NOT NULL
        CHECK (expected_amount_paise >= 0 AND expected_amount_paise <= 9007199254740991),
    collected_amount_paise bigint NULL
        CHECK (
            collected_amount_paise IS NULL
            OR (collected_amount_paise >= 0 AND collected_amount_paise <= 9007199254740991)
        ),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    status varchar(24) NOT NULL
        CHECK (status IN ('DUE', 'COLLECTED', 'RECONCILED', 'FAILED', 'RETURNED')),
    collection_source varchar(32) NULL
        CHECK (
            collection_source IS NULL
            OR collection_source IN ('COURIER', 'MERCHANT', 'MANUAL_DELIVERY', 'SHIPROCKET_WEBHOOK')
        ),
    collection_evidence varchar(255) NULL
        CHECK (collection_evidence IS NULL OR (length(btrim(collection_evidence)) BETWEEN 1 AND 255)),
    collected_at timestamptz NULL,
    collected_by varchar(128) NULL
        CHECK (collected_by IS NULL OR (length(btrim(collected_by)) BETWEEN 1 AND 128)),
    remittance_ref varchar(128) NULL
        CHECK (remittance_ref IS NULL OR (length(btrim(remittance_ref)) BETWEEN 1 AND 128)),
    reconciled_at timestamptz NULL,
    reconciled_by varchar(128) NULL
        CHECK (reconciled_by IS NULL OR (length(btrim(reconciled_by)) BETWEEN 1 AND 128)),
    failure_reason varchar(255) NULL
        CHECK (failure_reason IS NULL OR (length(btrim(failure_reason)) BETWEEN 1 AND 255)),
    return_reason varchar(255) NULL
        CHECK (return_reason IS NULL OR (length(btrim(return_reason)) BETWEEN 1 AND 255)),
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_cod_collections_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_cod_collections_tenant_order UNIQUE (tenant_id, order_id),
    CONSTRAINT fk_cod_collections_tenant_cod_order
        FOREIGN KEY (tenant_id, order_id, payment_method)
        REFERENCES public.orders(tenant_id, id, payment_method)
        ON DELETE RESTRICT,
    CONSTRAINT chk_cod_collections_timestamps
        CHECK (
            updated_at >= created_at
            AND (
                reconciled_at IS NULL
                OR (collected_at IS NOT NULL AND reconciled_at >= collected_at)
            )
        ),
    CONSTRAINT chk_cod_collections_state_fields
        CHECK (
            (
                status = 'DUE'
                AND collected_amount_paise IS NULL
                AND collected_at IS NULL
                AND collected_by IS NULL
                AND collection_source IS NULL
                AND collection_evidence IS NULL
                AND remittance_ref IS NULL
                AND reconciled_at IS NULL
                AND reconciled_by IS NULL
                AND failure_reason IS NULL
                AND return_reason IS NULL
            )
            OR (
                status = 'COLLECTED'
                AND collected_amount_paise = expected_amount_paise
                AND collected_at IS NOT NULL
                AND collected_by IS NOT NULL
                AND collection_source IS NOT NULL
                AND collection_evidence IS NOT NULL
                AND remittance_ref IS NULL
                AND reconciled_at IS NULL
                AND reconciled_by IS NULL
                AND failure_reason IS NULL
                AND return_reason IS NULL
            )
            OR (
                status = 'RECONCILED'
                AND collected_amount_paise = expected_amount_paise
                AND collected_at IS NOT NULL
                AND collected_by IS NOT NULL
                AND collection_source IS NOT NULL
                AND collection_evidence IS NOT NULL
                AND remittance_ref IS NOT NULL
                AND reconciled_at IS NOT NULL
                AND reconciled_by IS NOT NULL
                AND failure_reason IS NULL
                AND return_reason IS NULL
            )
            OR (
                status = 'FAILED'
                AND failure_reason IS NOT NULL
                AND collected_amount_paise IS NULL
                AND collected_at IS NULL
                AND collected_by IS NULL
                AND collection_source IS NULL
                AND collection_evidence IS NULL
                AND remittance_ref IS NULL
                AND reconciled_at IS NULL
                AND reconciled_by IS NULL
                AND return_reason IS NULL
            )
            OR (
                status = 'RETURNED'
                AND return_reason IS NOT NULL
                AND remittance_ref IS NULL
                AND reconciled_at IS NULL
                AND reconciled_by IS NULL
                AND failure_reason IS NULL
                AND (
                    collected_amount_paise IS NULL
                    OR (
                        collected_amount_paise = expected_amount_paise
                        AND collected_at IS NOT NULL
                        AND collected_by IS NOT NULL
                        AND collection_source IS NOT NULL
                        AND collection_evidence IS NOT NULL
                    )
                )
            )
        )
);

CREATE INDEX idx_cod_collections_tenant_status
    ON public.cod_collections (tenant_id, status, created_at DESC, id DESC);

CREATE INDEX idx_cod_collections_due_reconcile
    ON public.cod_collections (tenant_id, created_at ASC, id ASC)
    WHERE status IN ('DUE', 'COLLECTED');

ALTER TABLE public.cod_collections ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.cod_collections FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.cod_collections
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.cod_collections FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.cod_collections TO app_runtime;
