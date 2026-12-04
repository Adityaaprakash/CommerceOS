-- CommerceOS Phase 5A: Pricing & India GST Tax Rules + Tenant GST Settings Optimistic Concurrency
-- Forward-only migration executed strictly as migration_owner.

ALTER TABLE public.tenant_settings
    ADD COLUMN version bigint NOT NULL DEFAULT 1
        CONSTRAINT chk_tenant_settings_version CHECK (version >= 1),
    ADD CONSTRAINT chk_tenant_settings_gstin_format CHECK (
        gstin IS NULL
        OR (
            gstin = upper(btrim(gstin))
            AND gstin ~ '^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z]{1}[1-9A-Z]{1}Z[0-9A-Z]{1}$'
        )
    ),
    ADD CONSTRAINT chk_tenant_settings_registered_state_code CHECK (
        registered_state_code IS NULL
        OR (
            registered_state_code = upper(btrim(registered_state_code))
            AND registered_state_code ~ '^[A-Z0-9]{2,8}$'
        )
    ),
    ADD CONSTRAINT chk_tenant_settings_gst_mode_consistency CHECK (
        (gst_registration_type = 'UNREGISTERED' AND gstin IS NULL)
        OR (gst_registration_type IN ('REGULAR', 'COMPOSITION'))
    );

CREATE TABLE public.tax_rules (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    tax_class varchar(32) NOT NULL
        CHECK (tax_class IN ('STANDARD', 'REDUCED', 'EXEMPT', 'ZERO_RATED')),
    hsn_code varchar(8) NULL
        CHECK (hsn_code IS NULL OR hsn_code ~ '^[0-9]{4}([0-9]{2}([0-9]{2})?)?$'),
    min_unit_price_paise bigint NOT NULL DEFAULT 0
        CHECK (min_unit_price_paise >= 0 AND min_unit_price_paise <= 9007199254740991),
    max_unit_price_paise bigint NULL
        CHECK (
            max_unit_price_paise IS NULL
            OR (max_unit_price_paise >= min_unit_price_paise AND max_unit_price_paise <= 9007199254740991)
        ),
    gst_rate_bps integer NOT NULL
        CHECK (gst_rate_bps >= 0 AND gst_rate_bps <= 10000),
    effective_from timestamptz NOT NULL,
    effective_to timestamptz NULL
        CHECK (effective_to IS NULL OR effective_to > effective_from),
    status varchar(24) NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('DRAFT', 'ACTIVE', 'ARCHIVED')),
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_tax_rules_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT chk_tax_rules_zero_rate_classes CHECK (
        tax_class NOT IN ('EXEMPT', 'ZERO_RATED') OR gst_rate_bps = 0
    )
);

-- Prevents duplicate exact active rules across identical tenant, class, HSN, price band, and start timestamp.
CREATE UNIQUE INDEX uk_tax_rules_active_exact
    ON public.tax_rules (
        tenant_id,
        tax_class,
        COALESCE(hsn_code, ''),
        min_unit_price_paise,
        COALESCE(max_unit_price_paise, -1),
        effective_from
    )
    WHERE status = 'ACTIVE';

CREATE INDEX idx_tax_rules_tenant_lookup
    ON public.tax_rules (tenant_id, status, tax_class, hsn_code, effective_from, min_unit_price_paise);

CREATE INDEX idx_tax_rules_tenant_created
    ON public.tax_rules (tenant_id, created_at DESC, id DESC);

ALTER TABLE public.tax_rules ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.tax_rules FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.tax_rules
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.tax_rules FROM PUBLIC;
-- Historical tax rules are never deleted at runtime; deactivated rules transition to ARCHIVED.
GRANT SELECT, INSERT, UPDATE ON TABLE public.tax_rules TO app_runtime;
