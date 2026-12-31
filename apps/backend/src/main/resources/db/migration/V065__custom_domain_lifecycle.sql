-- CommerceOS Phase 10C.1: Custom Domain Lifecycle, Optimistic Concurrency, Challenge Metadata & Routing Flag
-- Forward-only migration executed strictly as migration_owner.
-- Preserves V001-V064, global host uniqueness, ADR-012 permanent subdomains, and 81 FORCE RLS tables.
-- Zero new tables and zero DELETE/TRUNCATE grants to app_runtime.

ALTER TABLE public.tenant_domains
    ADD COLUMN version bigint NOT NULL DEFAULT 1,
    ADD COLUMN challenge_generation integer NOT NULL DEFAULT 0,
    ADD COLUMN challenge_expires_at timestamptz NULL,
    ADD COLUMN challenge_rotated_at timestamptz NULL,
    ADD COLUMN verification_attempts integer NOT NULL DEFAULT 0,
    ADD COLUMN last_verification_error_code varchar(64) NULL,
    ADD COLUMN last_verified_check_at timestamptz NULL,
    ADD COLUMN routing_enabled boolean NOT NULL DEFAULT false,
    ADD COLUMN disconnected_at timestamptz NULL,
    ADD COLUMN disconnect_reason varchar(160) NULL,
    ADD COLUMN created_by_user_id uuid NULL REFERENCES public.merchant_users(id),
    ADD COLUMN updated_by_user_id uuid NULL REFERENCES public.merchant_users(id),
    ADD COLUMN disconnected_by_user_id uuid NULL REFERENCES public.merchant_users(id),
    ADD CONSTRAINT chk_tenant_domains_version_positive CHECK (version >= 1),
    ADD CONSTRAINT chk_tenant_domains_challenge_gen_non_negative CHECK (challenge_generation >= 0),
    ADD CONSTRAINT chk_tenant_domains_verify_attempts_non_negative CHECK (verification_attempts >= 0),
    ADD CONSTRAINT chk_tenant_domains_challenge_hash_hex
        CHECK (challenge_hash IS NULL OR challenge_hash ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT chk_tenant_domains_routing_requires_verified
        CHECK (NOT routing_enabled OR status = 'VERIFIED'),
    ADD CONSTRAINT chk_tenant_domains_disconnected_invariants
        CHECK (
            status <> 'DISCONNECTED'
            OR (NOT primary_flag AND NOT routing_enabled AND tls_status <> 'ACTIVE')
        );

UPDATE public.tenant_domains
SET challenge_generation = 1
WHERE domain_type = 'CUSTOM'
  AND challenge_hash IS NOT NULL
  AND challenge_generation = 0;

UPDATE public.tenant_domains
SET routing_enabled = true
WHERE status = 'VERIFIED'
  AND (
      domain_type = 'SUBDOMAIN'
      OR (domain_type = 'CUSTOM' AND tls_status = 'ACTIVE')
  );

CREATE INDEX idx_tenant_domains_tenant_created
    ON public.tenant_domains (tenant_id, created_at DESC, id DESC);

CREATE INDEX idx_tenant_domains_routing_active
    ON public.tenant_domains (normalized_host)
    WHERE status = 'VERIFIED' AND routing_enabled = true;
