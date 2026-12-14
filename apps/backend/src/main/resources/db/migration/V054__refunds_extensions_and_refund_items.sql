-- CommerceOS Phase 7C.4: Extend public.refunds for online/offline channels, return/cancellation linkage,
-- and add immutable tenant-scoped public.refund_items with per-item/component cumulative protection.
-- Forward-only migration executed strictly as migration_owner.

ALTER TABLE public.refunds
    ADD COLUMN cod_collection_id uuid NULL,
    ADD COLUMN return_request_id uuid NULL,
    ADD COLUMN cancellation_request_id uuid NULL,
    ADD COLUMN refund_source_type varchar(32) NOT NULL DEFAULT 'MERCHANT_MANUAL'
        CHECK (refund_source_type IN (
            'SYSTEM_LATE_CAPTURE',
            'SYSTEM_CANCELLATION',
            'EXTERNAL_PROVIDER',
            'RETURN_OBLIGATION',
            'RETURN_FALLBACK',
            'CANCELLATION_REQUEST',
            'MERCHANT_MANUAL'
        )),
    ADD COLUMN offline_payout_ref varchar(128) NULL
        CHECK (offline_payout_ref IS NULL OR length(btrim(offline_payout_ref)) BETWEEN 1 AND 128),
    ADD COLUMN offline_settled_at timestamptz NULL,
    ADD COLUMN request_hash char(64) NULL
        CHECK (request_hash IS NULL OR request_hash ~ '^[0-9a-f]{64}$');

UPDATE public.refunds
SET refund_source_type = 'SYSTEM_LATE_CAPTURE'
WHERE initiated_by = 'SYSTEM_CAPTURE_PROCESSOR';

UPDATE public.refunds
SET refund_source_type = 'EXTERNAL_PROVIDER'
WHERE initiated_by = 'EXTERNAL_PROVIDER';

UPDATE public.refunds
SET refund_source_type = 'SYSTEM_CANCELLATION',
    cancellation_request_id = CASE
        WHEN operation_key ~ '^cancellation:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        THEN substring(operation_key FROM '^cancellation:(.*)$')::uuid
        ELSE cancellation_request_id
    END
WHERE initiated_by = 'ORDER_CANCELLATION';

ALTER TABLE public.refunds
    ADD CONSTRAINT fk_refunds_tenant_cod_collection
        FOREIGN KEY (tenant_id, cod_collection_id)
        REFERENCES public.cod_collections(tenant_id, id)
        ON DELETE RESTRICT,
    ADD CONSTRAINT fk_refunds_tenant_return_request
        FOREIGN KEY (tenant_id, return_request_id, order_id)
        REFERENCES public.return_requests(tenant_id, id, order_id)
        ON DELETE RESTRICT,
    ADD CONSTRAINT fk_refunds_tenant_cancellation
        FOREIGN KEY (tenant_id, cancellation_request_id)
        REFERENCES public.cancellation_requests(tenant_id, id)
        ON DELETE RESTRICT,
    ADD CONSTRAINT chk_refunds_funding_exclusivity
        CHECK (NOT (payment_transaction_id IS NOT NULL AND cod_collection_id IS NOT NULL)),
    ADD CONSTRAINT chk_refunds_gateway_funding
        CHECK (refund_channel <> 'GATEWAY' OR payment_transaction_id IS NOT NULL),
    ADD CONSTRAINT chk_refunds_offline_cod_settled
        CHECK (
            refund_channel NOT IN ('BANK_TRANSFER', 'UPI_PAYOUT')
            OR (
                payment_transaction_id IS NULL
                AND cod_collection_id IS NOT NULL
                AND status = 'SUCCEEDED'
                AND execution_stage = 'COMPLETED'
                AND outcome_uncertainty = 'NONE'
                AND offline_payout_ref IS NOT NULL
                AND offline_settled_at IS NOT NULL
                AND resolved_at IS NOT NULL
            )
        );

CREATE INDEX idx_refunds_cod_active
    ON public.refunds (tenant_id, cod_collection_id)
    WHERE cod_collection_id IS NOT NULL;

CREATE UNIQUE INDEX uk_refunds_active_cancellation
    ON public.refunds (tenant_id, cancellation_request_id)
    WHERE cancellation_request_id IS NOT NULL AND (status <> 'FAILED' OR outcome_uncertainty <> 'NONE');

CREATE TABLE public.refund_items (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    refund_id uuid NOT NULL,
    order_id uuid NOT NULL,
    order_item_id uuid NULL,
    return_item_id uuid NULL,
    return_resolution_obligation_id uuid NULL,
    component_type varchar(24) NOT NULL
        CHECK (component_type IN ('ITEM', 'SHIPPING', 'COD_FEE', 'ORDER_ADJUSTMENT')),
    quantity integer NOT NULL DEFAULT 0
        CHECK (quantity >= 0),
    amount_paise bigint NOT NULL
        CHECK (amount_paise > 0 AND amount_paise <= 9007199254740991),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uk_refund_items_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT fk_refund_items_tenant_refund
        FOREIGN KEY (tenant_id, refund_id)
        REFERENCES public.refunds(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_refund_items_tenant_order
        FOREIGN KEY (tenant_id, order_id)
        REFERENCES public.orders(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_refund_items_tenant_order_item
        FOREIGN KEY (tenant_id, order_item_id, order_id)
        REFERENCES public.order_items(tenant_id, id, order_id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_refund_items_tenant_return_item
        FOREIGN KEY (tenant_id, return_item_id)
        REFERENCES public.return_items(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_refund_items_tenant_obligation
        FOREIGN KEY (tenant_id, return_resolution_obligation_id)
        REFERENCES public.return_resolution_obligations(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_refund_items_component_shape
        CHECK (
            (component_type = 'ITEM' AND order_item_id IS NOT NULL AND quantity > 0)
            OR (
                component_type IN ('SHIPPING', 'COD_FEE', 'ORDER_ADJUSTMENT')
                AND order_item_id IS NULL
                AND return_item_id IS NULL
                AND return_resolution_obligation_id IS NULL
                AND quantity = 0
            )
        )
);

CREATE INDEX idx_refund_items_tenant_refund
    ON public.refund_items (tenant_id, refund_id);

CREATE INDEX idx_refund_items_tenant_order
    ON public.refund_items (tenant_id, order_id, component_type);

CREATE INDEX idx_refund_items_tenant_order_item
    ON public.refund_items (tenant_id, order_item_id)
    WHERE order_item_id IS NOT NULL;

CREATE INDEX idx_refund_items_tenant_obligation
    ON public.refund_items (tenant_id, return_resolution_obligation_id)
    WHERE return_resolution_obligation_id IS NOT NULL;

ALTER TABLE public.refund_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.refund_items FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.refund_items
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.refund_items FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.refund_items TO app_runtime;
