-- CommerceOS Phase 6C.2–6C.4: Durable Normalized Payment Transactions, Single-Funding Order Guarantee,
-- Commercial Capture Outcomes, and Atomic Phase 6C.5 Refund-Required Obligation Persistence.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.payment_transactions (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    attempt_id uuid NULL,
    connection_id uuid NOT NULL,
    expected_external_account_id varchar(128) NOT NULL
        CHECK (length(btrim(expected_external_account_id)) BETWEEN 1 AND 128),
    mode varchar(16) NOT NULL
        CHECK (mode IN ('TEST', 'LIVE')),
    provider varchar(32) NOT NULL
        CHECK (provider IN ('RAZORPAY')),
    provider_order_id varchar(128) NOT NULL
        CHECK (length(btrim(provider_order_id)) BETWEEN 1 AND 128),
    provider_payment_id varchar(128) NOT NULL
        CHECK (length(btrim(provider_payment_id)) BETWEEN 1 AND 128),
    type varchar(24) NOT NULL
        CHECK (type IN ('AUTHORIZATION', 'CAPTURE', 'FAILED')),
    amount_paise bigint NOT NULL
        CHECK (amount_paise > 0 AND amount_paise <= 9007199254740991),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    provider_state varchar(32) NOT NULL
        CHECK (length(btrim(provider_state)) BETWEEN 1 AND 32),
    signature_verified boolean NOT NULL DEFAULT false,
    authoritative_source varchar(32) NOT NULL
        CHECK (authoritative_source IN ('VERIFY_API', 'WEBHOOK', 'RECONCILIATION')),
    provider_event_id varchar(128) NULL,
    commercial_status varchar(32) NOT NULL
        CHECK (commercial_status IN (
            'PENDING_PROCESSING',
            'CONFIRMED_ORDER',
            'LATE_CAPTURE_RECOVERED',
            'REFUND_REQUIRED',
            'DUPLICATE_EXCESS_CAPTURE',
            'IGNORED_NON_CAPTURE'
        )),
    exception_code varchar(64) NULL,
    exception_reason varchar(255) NULL,
    occurred_at timestamptz NOT NULL,
    resolved_at timestamptz NULL,
    lease_owner varchar(64) NULL,
    lease_generation bigint NOT NULL DEFAULT 0
        CHECK (lease_generation >= 0),
    lease_until timestamptz NULL,
    reconcile_attempts integer NOT NULL DEFAULT 0
        CHECK (reconcile_attempts >= 0),
    next_reconcile_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_payment_transactions_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_payment_transactions_dedup UNIQUE (tenant_id, connection_id, provider_payment_id, type),
    CONSTRAINT fk_payment_transactions_tenant_order
        FOREIGN KEY (tenant_id, order_id)
        REFERENCES public.orders(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_payment_transactions_tenant_attempt
        FOREIGN KEY (tenant_id, attempt_id)
        REFERENCES public.payment_attempts(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_payment_transactions_tenant_connection
        FOREIGN KEY (tenant_id, connection_id)
        REFERENCES public.payment_connections(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_payment_transactions_timestamps
        CHECK (updated_at >= created_at)
);

-- DB-level guarantee: at most ONE captured payment transaction may commercially confirm/fund any order.
CREATE UNIQUE INDEX uk_payment_transactions_single_order_funding
    ON public.payment_transactions (tenant_id, order_id)
    WHERE commercial_status IN ('CONFIRMED_ORDER', 'LATE_CAPTURE_RECOVERED');

CREATE INDEX idx_payment_transactions_pending
    ON public.payment_transactions (tenant_id, next_reconcile_at ASC, created_at ASC, id ASC)
    WHERE commercial_status = 'PENDING_PROCESSING';

CREATE INDEX idx_payment_transactions_order
    ON public.payment_transactions (tenant_id, order_id, created_at DESC, id DESC);

ALTER TABLE public.payment_transactions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.payment_transactions FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.payment_transactions
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.payment_transactions FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.payment_transactions TO app_runtime;

CREATE TABLE public.refunds (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    payment_transaction_id uuid NULL,
    connection_id uuid NULL,
    provider_payment_id varchar(128) NULL,
    refund_channel varchar(24) NOT NULL
        CHECK (refund_channel IN ('GATEWAY', 'BANK_TRANSFER', 'UPI_PAYOUT')),
    operation_key varchar(128) NOT NULL
        CHECK (length(btrim(operation_key)) BETWEEN 1 AND 128),
    provider_refund_id varchar(128) NULL,
    amount_paise bigint NOT NULL
        CHECK (amount_paise > 0 AND amount_paise <= 9007199254740991),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    status varchar(24) NOT NULL
        CHECK (status IN ('REQUESTED', 'SUBMITTED', 'SUCCEEDED', 'FAILED')),
    reason_code varchar(64) NOT NULL
        CHECK (length(btrim(reason_code)) BETWEEN 1 AND 64),
    reason varchar(255) NOT NULL
        CHECK (length(btrim(reason)) BETWEEN 1 AND 255),
    initiated_by varchar(64) NOT NULL
        CHECK (length(btrim(initiated_by)) BETWEEN 1 AND 64),
    attempts integer NOT NULL DEFAULT 0
        CHECK (attempts >= 0),
    max_attempts integer NOT NULL DEFAULT 8
        CHECK (max_attempts >= 1),
    next_retry_at timestamptz NULL,
    lease_owner varchar(64) NULL,
    lease_generation bigint NOT NULL DEFAULT 0
        CHECK (lease_generation >= 0),
    lease_until timestamptz NULL,
    last_error varchar(255) NULL,
    resolved_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_refunds_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_refunds_tenant_op_key UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_refunds_tenant_order
        FOREIGN KEY (tenant_id, order_id)
        REFERENCES public.orders(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_refunds_tenant_tx
        FOREIGN KEY (tenant_id, payment_transaction_id)
        REFERENCES public.payment_transactions(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_refunds_tenant_connection
        FOREIGN KEY (tenant_id, connection_id)
        REFERENCES public.payment_connections(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_refunds_timestamps
        CHECK (updated_at >= created_at)
);

CREATE UNIQUE INDEX uk_refunds_system_exception_tx
    ON public.refunds (tenant_id, payment_transaction_id)
    WHERE payment_transaction_id IS NOT NULL AND initiated_by = 'SYSTEM_CAPTURE_PROCESSOR';

CREATE INDEX idx_refunds_pending
    ON public.refunds (tenant_id, status, next_retry_at ASC, created_at ASC, id ASC)
    WHERE status IN ('REQUESTED', 'SUBMITTED');

CREATE INDEX idx_refunds_order
    ON public.refunds (tenant_id, order_id, created_at DESC, id DESC);

ALTER TABLE public.refunds ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.refunds FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.refunds
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.refunds FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.refunds TO app_runtime;
