-- CommerceOS Phase 6B: Merchant Payment Connections (Envelope-Encrypted Credentials)
-- and Concurrency-Safe Leased Payment Attempts.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.payment_connections (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    connection_ref varchar(64) NOT NULL
        CHECK (connection_ref ~ '^pconn_[A-Za-z0-9_-]{8,56}$'),
    provider varchar(32) NOT NULL
        CHECK (provider IN ('RAZORPAY')),
    mode varchar(16) NOT NULL
        CHECK (mode IN ('TEST', 'LIVE')),
    external_account_id varchar(128) NOT NULL
        CHECK (length(btrim(external_account_id)) BETWEEN 1 AND 128),
    key_id_masked varchar(64) NOT NULL
        CHECK (length(btrim(key_id_masked)) BETWEEN 4 AND 64),
    encrypted_credentials text NOT NULL
        CHECK (length(encrypted_credentials) > 0),
    encrypted_webhook_secret text NULL,
    encryption_key_id varchar(64) NOT NULL
        CHECK (length(btrim(encryption_key_id)) BETWEEN 1 AND 64),
    credential_version bigint NOT NULL DEFAULT 1
        CHECK (credential_version >= 1),
    status varchar(24) NOT NULL
        CHECK (status IN ('ACTIVE', 'DISABLED')),
    validation_status varchar(24) NOT NULL DEFAULT 'UNVERIFIED'
        CHECK (validation_status IN ('UNVERIFIED', 'VERIFIED', 'INVALID')),
    last_validated_at timestamptz NULL,
    last_validation_error varchar(255) NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_payment_connections_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_payment_connections_tenant_ref UNIQUE (tenant_id, connection_ref),
    CONSTRAINT chk_payment_connections_timestamps CHECK (updated_at >= created_at)
);

-- Enforce at most one active merchant connection per (tenant, provider, mode).
CREATE UNIQUE INDEX uk_payment_connections_active_mode
    ON public.payment_connections (tenant_id, provider, mode)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_payment_connections_tenant_provider_mode
    ON public.payment_connections (tenant_id, provider, mode, status, created_at DESC, id DESC);

ALTER TABLE public.payment_connections ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.payment_connections FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.payment_connections
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.payment_connections FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.payment_connections TO app_runtime;

CREATE TABLE public.payment_attempts (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    order_id uuid NOT NULL,
    connection_id uuid NOT NULL,
    connection_ref varchar(64) NOT NULL
        CHECK (length(btrim(connection_ref)) BETWEEN 8 AND 64),
    credential_version bigint NOT NULL
        CHECK (credential_version >= 1),
    provider varchar(32) NOT NULL
        CHECK (provider IN ('RAZORPAY')),
    mode varchar(16) NOT NULL
        CHECK (mode IN ('TEST', 'LIVE')),
    expected_external_account_id varchar(128) NOT NULL
        CHECK (length(btrim(expected_external_account_id)) BETWEEN 1 AND 128),
    attempt_number integer NOT NULL
        CHECK (attempt_number >= 1),
    local_operation_key varchar(40) NOT NULL
        CHECK (local_operation_key ~ '^[A-Za-z0-9_-]{8,40}$'),
    request_hash char(64) NOT NULL
        CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    provider_order_id varchar(128) NULL,
    provider_payment_id varchar(128) NULL,
    provider_payment_status varchar(32) NULL,
    signature_verified boolean NOT NULL DEFAULT false,
    verified_at timestamptz NULL,
    state varchar(24) NOT NULL
        CHECK (state IN ('CREATED', 'INITIATING', 'PENDING', 'AUTHORIZED', 'CAPTURED', 'FAILED', 'EXPIRED')),
    outcome_uncertainty varchar(32) NOT NULL DEFAULT 'NONE'
        CHECK (outcome_uncertainty IN (
            'NONE',
            'TIMEOUT_AMBIGUOUS',
            'AMBIGUOUS_MULTIPLE_MATCHES',
            'RECONCILIATION_FAILED',
            'LOCAL_PERSIST_FAILED'
        )),
    expected_amount_paise bigint NOT NULL
        CHECK (expected_amount_paise > 0 AND expected_amount_paise <= 9007199254740991),
    currency char(3) NOT NULL DEFAULT 'INR'
        CHECK (currency = 'INR'),
    lease_owner varchar(64) NULL,
    lease_generation bigint NOT NULL DEFAULT 0
        CHECK (lease_generation >= 0),
    lease_until timestamptz NULL,
    reconcile_attempts integer NOT NULL DEFAULT 0
        CHECK (reconcile_attempts >= 0),
    provider_order_created boolean NOT NULL DEFAULT false,
    failure_code varchar(64) NULL,
    failure_reason varchar(255) NULL,
    expires_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_payment_attempts_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_payment_attempts_tenant_op_key UNIQUE (tenant_id, local_operation_key),
    CONSTRAINT uk_payment_attempts_order_attempt_num UNIQUE (tenant_id, order_id, attempt_number),
    CONSTRAINT fk_payment_attempts_tenant_order
        FOREIGN KEY (tenant_id, order_id)
        REFERENCES public.orders(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_payment_attempts_tenant_connection
        FOREIGN KEY (tenant_id, connection_id)
        REFERENCES public.payment_connections(tenant_id, id)
        ON DELETE RESTRICT,
    CONSTRAINT chk_payment_attempts_lease_consistency
        CHECK (
            (state = 'INITIATING' AND lease_owner IS NOT NULL AND lease_until IS NOT NULL)
            OR (state <> 'INITIATING')
        ),
    CONSTRAINT chk_payment_attempts_timestamps
        CHECK (updated_at >= created_at AND expires_at >= created_at)
);

-- Unique provider order identity per tenant & connection once assigned.
CREATE UNIQUE INDEX uk_payment_attempts_provider_order
    ON public.payment_attempts (tenant_id, connection_id, provider_order_id)
    WHERE provider_order_id IS NOT NULL;

-- Database-level guarantee: at most one non-failed/non-expired payment attempt per order.
CREATE UNIQUE INDEX uk_payment_attempts_active_order
    ON public.payment_attempts (tenant_id, order_id)
    WHERE state IN ('CREATED', 'INITIATING', 'PENDING', 'AUTHORIZED', 'CAPTURED');

CREATE INDEX idx_payment_attempts_order_created
    ON public.payment_attempts (tenant_id, order_id, attempt_number DESC, id DESC);

CREATE INDEX idx_payment_attempts_expiry
    ON public.payment_attempts (expires_at)
    WHERE state IN ('CREATED', 'INITIATING', 'PENDING');

ALTER TABLE public.payment_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.payment_attempts FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.payment_attempts
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.payment_attempts FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.payment_attempts TO app_runtime;
