-- CommerceOS Phase 4D: Tenant-Scoped DPDP Privacy Requests & Accountability History (BR-DATA-01)
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.privacy_requests (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    customer_id uuid NULL,
    shopper_identity_id uuid NULL,
    requester_email varchar(320) NULL,
    requester_ref_hash char(64) NOT NULL,
    type varchar(24) NOT NULL
        CHECK (type IN ('ACCESS', 'EXPORT', 'CORRECTION', 'DELETE')),
    status varchar(24) NOT NULL
        CHECK (status IN ('REQUESTED', 'VERIFIED', 'PROCESSING', 'COMPLETED', 'REJECTED')),
    verification_method varchar(32) NOT NULL
        CHECK (verification_method IN ('AUTHENTICATED_SESSION', 'VERIFIED_EMAIL_OTP')),
    operation_key varchar(128) NOT NULL,
    request_hash char(64) NOT NULL,
    requested_details jsonb NULL,
    due_at timestamptz NULL,
    decision varchar(32) NULL
        CHECK (decision IS NULL OR decision IN ('APPROVED', 'FULFILLED', 'REJECTED', 'DEFERRED_DOWNSTREAM')),
    decision_reason varchar(300) NULL,
    processed_by varchar(128) NULL,
    export_object_key varchar(255) NULL,
    export_expires_at timestamptz NULL,
    propagation_summary jsonb NULL,
    verified_at timestamptz NULL,
    processing_started_at timestamptz NULL,
    completed_at timestamptz NULL,
    rejected_at timestamptz NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_privacy_requests_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_privacy_requests_tenant_op_key UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_privacy_requests_tenant_customer FOREIGN KEY (tenant_id, customer_id)
        REFERENCES public.customers(tenant_id, id),
    CONSTRAINT fk_privacy_requests_tenant_shopper FOREIGN KEY (tenant_id, shopper_identity_id)
        REFERENCES public.shopper_identities(tenant_id, id),
    CONSTRAINT chk_privacy_requests_op_key_non_blank CHECK (
        length(btrim(operation_key)) BETWEEN 1 AND 128
    ),
    CONSTRAINT chk_privacy_requests_email_norm CHECK (
        requester_email IS NULL
        OR (requester_email = lower(btrim(requester_email)) AND length(requester_email) >= 3)
    ),
    CONSTRAINT chk_privacy_requests_hash_hex CHECK (
        requester_ref_hash ~ '^[0-9a-f]{64}$'
        AND request_hash ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT chk_privacy_requests_terminal_timestamps CHECK (
        (status = 'COMPLETED' AND completed_at IS NOT NULL AND rejected_at IS NULL)
        OR (status = 'REJECTED' AND rejected_at IS NOT NULL AND completed_at IS NULL)
        OR (status IN ('REQUESTED', 'VERIFIED', 'PROCESSING') AND completed_at IS NULL AND rejected_at IS NULL)
    )
);

CREATE UNIQUE INDEX uk_privacy_requests_active_per_customer_type
    ON public.privacy_requests (tenant_id, customer_id, type)
    WHERE status IN ('REQUESTED', 'VERIFIED', 'PROCESSING') AND customer_id IS NOT NULL;

CREATE INDEX idx_privacy_requests_tenant_customer_created
    ON public.privacy_requests (tenant_id, customer_id, created_at DESC, id DESC);

CREATE INDEX idx_privacy_requests_tenant_status_created
    ON public.privacy_requests (tenant_id, status, created_at DESC, id DESC);

ALTER TABLE public.privacy_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.privacy_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.privacy_requests
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.privacy_requests FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.privacy_requests TO app_runtime;
