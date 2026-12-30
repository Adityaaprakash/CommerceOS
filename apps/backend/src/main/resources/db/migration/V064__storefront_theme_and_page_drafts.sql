-- CommerceOS Phase 10B.1: Storefront Theme & Page Draft Attribution, Schema Versioning,
-- Single-Draft Invariants, and Published/Archived Theme Snapshot Immutability.
-- Forward-only migration executed strictly as migration_owner.
-- Preserves all existing V021 published themes, pages, sections, and FORCE RLS counts (81 tables).

ALTER TABLE public.themes
    ADD COLUMN schema_version integer NOT NULL DEFAULT 1,
    ADD COLUMN based_on_theme_id uuid NULL,
    ADD COLUMN created_by_user_id uuid NULL REFERENCES public.merchant_users(id),
    ADD COLUMN updated_by_user_id uuid NULL REFERENCES public.merchant_users(id),
    ADD CONSTRAINT chk_themes_schema_version_bounds CHECK (schema_version BETWEEN 1 AND 100),
    ADD CONSTRAINT fk_themes_tenant_based_on
        FOREIGN KEY (tenant_id, based_on_theme_id) REFERENCES public.themes(tenant_id, id);

CREATE UNIQUE INDEX uk_themes_single_draft
    ON public.themes (tenant_id)
    WHERE status = 'DRAFT';

CREATE INDEX idx_themes_tenant_status_rev
    ON public.themes (tenant_id, status, revision DESC, id DESC);

-- Guard historical PUBLISHED and ARCHIVED theme snapshots from unintended mutation while
-- permitting PUBLISHED -> ARCHIVED transitions (10B.5) and idempotent unattributed baseline
-- initialization (version = 1, revision = 1, created_by_user_id IS NULL).
CREATE FUNCTION public.guard_published_theme_immutability()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = public
AS $$
BEGIN
    IF OLD.status = 'PUBLISHED' AND NEW.status = 'PUBLISHED' THEN
        IF OLD.settings IS DISTINCT FROM NEW.settings
           OR OLD.preset_code IS DISTINCT FROM NEW.preset_code
           OR OLD.revision IS DISTINCT FROM NEW.revision
           OR OLD.schema_version IS DISTINCT FROM NEW.schema_version THEN
            IF NOT (
                OLD.version = 1
                AND NEW.version = 1
                AND OLD.revision = 1
                AND OLD.created_by_user_id IS NULL
                AND NEW.created_by_user_id IS NULL
            ) THEN
                RAISE EXCEPTION 'Published theme snapshots are immutable; edit a DRAFT revision instead.'
                    USING ERRCODE = '23514';
            END IF;
        END IF;
    END IF;
    IF OLD.status = 'ARCHIVED' THEN
        IF OLD.settings IS DISTINCT FROM NEW.settings
           OR OLD.preset_code IS DISTINCT FROM NEW.preset_code
           OR OLD.revision IS DISTINCT FROM NEW.revision
           OR OLD.schema_version IS DISTINCT FROM NEW.schema_version
           OR NEW.status <> 'ARCHIVED' THEN
            RAISE EXCEPTION 'Archived theme snapshots are immutable.'
                USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.guard_published_theme_immutability() FROM PUBLIC;

CREATE TRIGGER trg_themes_guard_immutability
    BEFORE UPDATE ON public.themes
    FOR EACH ROW
    EXECUTE FUNCTION public.guard_published_theme_immutability();

-- Prepare public.pages for safe draft overlays alongside existing PUBLISHED rows (used in 10B.3).
-- Replaces the broad unscoped-slug index with a single-DRAFT-per-slug invariant so a published
-- page with revision_id IS NULL can coexist cleanly with an editable DRAFT of the same slug.
ALTER TABLE public.pages
    ADD COLUMN based_on_page_id uuid NULL,
    ADD COLUMN created_by_user_id uuid NULL REFERENCES public.merchant_users(id),
    ADD COLUMN updated_by_user_id uuid NULL REFERENCES public.merchant_users(id),
    ADD CONSTRAINT fk_pages_tenant_based_on
        FOREIGN KEY (tenant_id, based_on_page_id) REFERENCES public.pages(tenant_id, id);

DROP INDEX public.uk_pages_tenant_unscoped_slug;

CREATE UNIQUE INDEX uk_pages_tenant_single_draft_slug
    ON public.pages (tenant_id, slug)
    WHERE status = 'DRAFT';

CREATE INDEX idx_pages_tenant_based_on
    ON public.pages (tenant_id, based_on_page_id)
    WHERE based_on_page_id IS NOT NULL;
