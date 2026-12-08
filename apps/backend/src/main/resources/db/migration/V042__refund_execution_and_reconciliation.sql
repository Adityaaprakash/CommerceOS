-- CommerceOS Phase 6C.5: Extend public.refunds with Execution Lifecycle, Provider Receipt Correlation,
-- Timeout Uncertainty, Cumulative Balance Indexes, and Lease Consistency Invariants.
-- Forward-only migration executed strictly as migration_owner.

ALTER TABLE public.refunds
    ADD COLUMN mode varchar(16) NULL
        CHECK (mode IS NULL OR mode IN ('TEST', 'LIVE')),
    ADD COLUMN expected_external_account_id varchar(128) NULL
        CHECK (expected_external_account_id IS NULL OR length(btrim(expected_external_account_id)) BETWEEN 1 AND 128),
    ADD COLUMN provider_receipt varchar(40) NULL
        CHECK (provider_receipt IS NULL OR length(btrim(provider_receipt)) BETWEEN 8 AND 40),
    ADD COLUMN execution_stage varchar(32) NOT NULL DEFAULT 'PENDING_CLAIM'
        CHECK (execution_stage IN (
            'PENDING_CLAIM',
            'IN_PROGRESS',
            'PROVIDER_PENDING',
            'RECONCILIATION_REQUIRED',
            'MANUAL_REVIEW_REQUIRED',
            'COMPLETED',
            'DEFINITIVELY_FAILED'
        )),
    ADD COLUMN outcome_uncertainty varchar(32) NOT NULL DEFAULT 'NONE'
        CHECK (outcome_uncertainty IN (
            'NONE',
            'TIMEOUT_AMBIGUOUS',
            'AMBIGUOUS_MULTIPLE_MATCHES',
            'LOCAL_PERSIST_FAILED',
            'RECONCILIATION_FAILED',
            'CONFLICTING_TERMINAL_STATE'
        )),
    ADD COLUMN provider_refund_status varchar(32) NULL
        CHECK (provider_refund_status IS NULL OR length(btrim(provider_refund_status)) BETWEEN 1 AND 32),
    ADD COLUMN exception_required boolean NOT NULL DEFAULT false,
    ADD COLUMN last_error_code varchar(64) NULL
        CHECK (last_error_code IS NULL OR length(btrim(last_error_code)) BETWEEN 1 AND 64),
    ADD COLUMN last_reconciled_at timestamptz NULL,
    ADD CONSTRAINT chk_refunds_lease_consistency
        CHECK ((lease_owner IS NULL AND lease_until IS NULL) OR (lease_owner IS NOT NULL AND lease_until IS NOT NULL)),
    ADD CONSTRAINT chk_refunds_gateway_succeeded_ref
        CHECK (
            refund_channel <> 'GATEWAY'
            OR status <> 'SUCCEEDED'
            OR (provider_refund_id IS NOT NULL AND resolved_at IS NOT NULL)
        );

UPDATE public.refunds r
SET mode = pt.mode,
    expected_external_account_id = pt.expected_external_account_id,
    provider_receipt = COALESCE(r.provider_receipt, 'rf_' || replace(r.id::text, '-', ''))
FROM public.payment_transactions pt
WHERE r.tenant_id = pt.tenant_id
  AND r.payment_transaction_id = pt.id;

UPDATE public.refunds
SET provider_receipt = 'rf_' || replace(id::text, '-', '')
WHERE refund_channel = 'GATEWAY'
  AND provider_receipt IS NULL;

CREATE UNIQUE INDEX uk_refunds_provider_refund_id
    ON public.refunds (tenant_id, connection_id, provider_refund_id)
    WHERE provider_refund_id IS NOT NULL;

CREATE UNIQUE INDEX uk_refunds_provider_receipt
    ON public.refunds (tenant_id, connection_id, provider_receipt)
    WHERE provider_receipt IS NOT NULL;

CREATE INDEX idx_refunds_tx_active
    ON public.refunds (tenant_id, payment_transaction_id)
    WHERE payment_transaction_id IS NOT NULL;

CREATE INDEX idx_refunds_reconcile_due
    ON public.refunds (tenant_id, next_retry_at ASC, created_at ASC, id ASC)
    WHERE status IN ('REQUESTED', 'SUBMITTED') AND exception_required = false;

CREATE INDEX idx_refunds_exceptions
    ON public.refunds (tenant_id, created_at DESC, id DESC)
    WHERE exception_required = true;
