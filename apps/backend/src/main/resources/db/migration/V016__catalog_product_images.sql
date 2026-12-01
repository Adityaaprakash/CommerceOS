-- CommerceOS Phase 3B: Product Images, Quarantine Upload Lifecycle & Verified Safe Derivatives
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.product_images (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    product_id uuid NOT NULL,
    variant_id uuid NULL,
    upload_id uuid NOT NULL,
    object_key varchar(512) NULL,
    quarantine_key varchar(512) NOT NULL,
    staged_key varchar(512) NULL,
    alt_text varchar(300) NOT NULL,
    sort_order integer NOT NULL DEFAULT 0
        CHECK (sort_order >= 0),
    status varchar(24) NOT NULL
        CHECK (status IN ('UPLOADING', 'QUARANTINED', 'SCANNING', 'PUBLISHED', 'REJECTED')),
    active boolean NOT NULL DEFAULT true,
    expected_content_type varchar(64) NOT NULL
        CHECK (expected_content_type IN ('image/jpeg', 'image/png')),
    expected_size_bytes bigint NOT NULL
        CHECK (expected_size_bytes > 0 AND expected_size_bytes <= 10485760),
    upload_expires_at timestamptz NOT NULL,
    upload_completed_at timestamptz NULL,
    verified_content_type varchar(64) NULL
        CHECK (verified_content_type IS NULL OR verified_content_type IN ('image/jpeg', 'image/png')),
    verified_size_bytes bigint NULL
        CHECK (verified_size_bytes IS NULL OR verified_size_bytes > 0),
    checksum varchar(64) NULL
        CHECK (checksum IS NULL OR checksum ~ '^[0-9a-f]{64}$'),
    source_checksum varchar(64) NULL
        CHECK (source_checksum IS NULL OR source_checksum ~ '^[0-9a-f]{64}$'),
    derivative_width integer NULL
        CHECK (derivative_width IS NULL OR derivative_width > 0),
    derivative_height integer NULL
        CHECK (derivative_height IS NULL OR derivative_height > 0),
    processing_attempt_id uuid NULL,
    processing_lease_until timestamptz NULL,
    rejection_reason varchar(240) NULL,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_product_images_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_product_images_quarantine_key UNIQUE (quarantine_key),
    CONSTRAINT uk_product_images_staged_key UNIQUE (staged_key),
    CONSTRAINT uk_product_images_object_key UNIQUE (object_key),
    CONSTRAINT fk_product_images_tenant_product
        FOREIGN KEY (tenant_id, product_id) REFERENCES public.products(tenant_id, id),
    CONSTRAINT fk_product_images_tenant_product_variant
        FOREIGN KEY (tenant_id, product_id, variant_id)
        REFERENCES public.product_variants(tenant_id, product_id, id),
    CONSTRAINT chk_product_images_alt_text_non_blank CHECK (
        length(btrim(alt_text)) BETWEEN 1 AND 300
    ),
    CONSTRAINT chk_product_images_quarantine_prefix CHECK (
        quarantine_key LIKE 'quarantine/' || tenant_id::text || '/' || id::text || '/%'
    ),
    CONSTRAINT chk_product_images_staged_prefix CHECK (
        staged_key IS NULL OR staged_key LIKE 'staging/' || tenant_id::text || '/' || id::text || '/%'
    ),
    CONSTRAINT chk_product_images_object_prefix CHECK (
        object_key IS NULL OR object_key LIKE 'media/' || tenant_id::text || '/' || product_id::text || '/' || id::text || '/%'
    ),
    CONSTRAINT chk_product_images_non_published_no_public_key CHECK (
        status = 'PUBLISHED' OR object_key IS NULL
    ),
    CONSTRAINT chk_product_images_published_requirements CHECK (
        status <> 'PUBLISHED'
        OR (
            object_key IS NOT NULL
            AND checksum IS NOT NULL
            AND verified_content_type IS NOT NULL
            AND verified_size_bytes IS NOT NULL
            AND derivative_width IS NOT NULL
            AND derivative_height IS NOT NULL
        )
    )
);

CREATE INDEX idx_product_images_tenant_product_order
    ON public.product_images (tenant_id, product_id, sort_order ASC, created_at ASC, id ASC);

CREATE INDEX idx_product_images_tenant_product_status_active
    ON public.product_images (tenant_id, product_id, status, active);

ALTER TABLE public.product_images ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.product_images FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.product_images
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.product_images FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.product_images TO app_runtime;
