-- CommerceOS Phase 7E.4: Asynchronous Merchant CSV Export Jobs.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.export_jobs (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    requester_id uuid NOT NULL REFERENCES public.merchant_users(id),
    type varchar(32) NOT NULL
        CHECK (type IN ('SALES', 'INVENTORY', 'TAX')),
    filters jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(filters) = 'object'),
    timezone varchar(32) NOT NULL
        CHECK (timezone IN ('UTC', 'Asia/Kolkata')),
    range_start_date date NULL,
    range_end_date date NULL,
    status varchar(24) NOT NULL
        CHECK (status IN ('PENDING', 'PROCESSING', 'RETRY_PENDING', 'READY', 'FAILED', 'EXPIRED')),
    idempotency_key_hash char(64) NOT NULL
        CHECK (idempotency_key_hash ~ '^[0-9a-f]{64}$'),
    request_hash char(64) NOT NULL
        CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    attempt_count int NOT NULL DEFAULT 0
        CHECK (attempt_count >= 0),
    next_attempt_at timestamptz NOT NULL,
    claim_token uuid NULL,
    lease_until timestamptz NULL,
    source_watermark_seq bigint NULL
        CHECK (source_watermark_seq IS NULL OR source_watermark_seq >= 0),
    snapshot_at timestamptz NULL,
    object_key varchar(512) NULL
        CHECK (object_key IS NULL OR (length(btrim(object_key)) BETWEEN 1 AND 512 AND object_key NOT LIKE '%..%')),
    file_name varchar(160) NULL
        CHECK (file_name IS NULL OR length(btrim(file_name)) BETWEEN 1 AND 160),
    content_type varchar(64) NULL
        CHECK (content_type IS NULL OR content_type = 'text/csv; charset=utf-8'),
    row_count int NULL
        CHECK (row_count IS NULL OR row_count >= 0),
    file_size_bytes bigint NULL
        CHECK (file_size_bytes IS NULL OR file_size_bytes >= 0),
    checksum_sha256 char(64) NULL
        CHECK (checksum_sha256 IS NULL OR checksum_sha256 ~ '^[0-9a-f]{64}$'),
    expires_at timestamptz NULL,
    artifact_cleanup_status varchar(24) NOT NULL DEFAULT 'NOT_APPLICABLE'
        CHECK (artifact_cleanup_status IN ('NOT_APPLICABLE', 'RETAINED', 'CLEANUP_PENDING', 'CLEANED')),
    artifact_cleaned_at timestamptz NULL,
    safe_error varchar(128) NULL
        CHECK (safe_error IS NULL OR length(btrim(safe_error)) BETWEEN 1 AND 128),
    requested_at timestamptz NOT NULL,
    started_at timestamptz NULL,
    completed_at timestamptz NULL,
    updated_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    CONSTRAINT uk_export_jobs_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_export_jobs_tenant_idempotency UNIQUE (tenant_id, idempotency_key_hash),
    CONSTRAINT fk_export_jobs_tenant_requester
        FOREIGN KEY (tenant_id, requester_id) REFERENCES public.memberships(tenant_id, merchant_user_id),
    CONSTRAINT chk_export_jobs_date_range
        CHECK (
            (range_start_date IS NULL AND range_end_date IS NULL)
            OR (range_start_date IS NOT NULL AND range_end_date IS NOT NULL AND range_start_date <= range_end_date)
        ),
    CONSTRAINT chk_export_jobs_claim_consistency
        CHECK (
            (status = 'PROCESSING' AND claim_token IS NOT NULL AND lease_until IS NOT NULL)
            OR (status <> 'PROCESSING' AND claim_token IS NULL AND lease_until IS NULL)
        ),
    CONSTRAINT chk_export_jobs_ready_artifact
        CHECK (
            status <> 'READY'
            OR (
                object_key IS NOT NULL
                AND file_name IS NOT NULL
                AND content_type IS NOT NULL
                AND row_count IS NOT NULL
                AND file_size_bytes IS NOT NULL
                AND checksum_sha256 IS NOT NULL
                AND expires_at IS NOT NULL
                AND completed_at IS NOT NULL
                AND artifact_cleanup_status = 'RETAINED'
            )
        ),
    CONSTRAINT chk_export_jobs_cleaned_consistency
        CHECK (
            artifact_cleanup_status <> 'CLEANED'
            OR (status = 'EXPIRED' AND object_key IS NULL AND artifact_cleaned_at IS NOT NULL)
        )
);

CREATE INDEX idx_export_jobs_tenant_requested
    ON public.export_jobs (tenant_id, requested_at DESC, id DESC);

CREATE INDEX idx_export_jobs_worker_claim
    ON public.export_jobs (tenant_id, next_attempt_at ASC, requested_at ASC, id ASC)
    WHERE status IN ('PENDING', 'RETRY_PENDING', 'PROCESSING');

CREATE INDEX idx_export_jobs_artifact_cleanup
    ON public.export_jobs (tenant_id, expires_at ASC, id ASC)
    WHERE status IN ('READY', 'EXPIRED') AND artifact_cleanup_status IN ('RETAINED', 'CLEANUP_PENDING');

ALTER TABLE public.export_jobs ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.export_jobs FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.export_jobs
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.export_jobs FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.export_jobs TO app_runtime;
