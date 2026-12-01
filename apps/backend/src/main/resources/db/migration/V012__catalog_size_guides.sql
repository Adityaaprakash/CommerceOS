-- CommerceOS Phase 3A: Domain-Neutral Reusable Size Guides
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.size_guides (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    code varchar(64) NOT NULL,
    title varchar(160) NOT NULL,
    unit_default varchar(4) NOT NULL
        CHECK (unit_default IN ('CM', 'IN')),
    measurements jsonb NOT NULL,
    fit_notes varchar(1000) NULL,
    active boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 1
        CHECK (version >= 1),
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    CONSTRAINT uk_size_guides_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_size_guides_tenant_code UNIQUE (tenant_id, code),
    CONSTRAINT chk_size_guides_code_format CHECK (
        code = lower(btrim(code))
        AND length(code) BETWEEN 2 AND 64
        AND code ~ '^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])$'
    ),
    CONSTRAINT chk_size_guides_title_non_blank CHECK (
        length(btrim(title)) BETWEEN 1 AND 160
    ),
    CONSTRAINT chk_size_guides_measurements_shape CHECK (
        jsonb_typeof(measurements) = 'object'
        AND octet_length(measurements::text) <= 65536
        AND (measurements ? 'columns')
        AND (measurements ? 'rows')
        AND jsonb_typeof(measurements -> 'columns') = 'array'
        AND jsonb_typeof(measurements -> 'rows') = 'array'
        AND jsonb_array_length(measurements -> 'columns') BETWEEN 1 AND 20
        AND jsonb_array_length(measurements -> 'rows') BETWEEN 1 AND 50
    ),
    CONSTRAINT chk_size_guides_fit_notes_len CHECK (
        fit_notes IS NULL OR length(fit_notes) <= 1000
    )
);

CREATE INDEX idx_size_guides_tenant_created
    ON public.size_guides (tenant_id, created_at DESC, id DESC);

CREATE INDEX idx_size_guides_tenant_active_created
    ON public.size_guides (tenant_id, active, created_at DESC, id DESC);

ALTER TABLE public.size_guides ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.size_guides FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.size_guides
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.size_guides FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON TABLE public.size_guides TO app_runtime;
