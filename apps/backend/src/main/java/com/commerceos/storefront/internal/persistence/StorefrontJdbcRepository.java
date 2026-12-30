package com.commerceos.storefront.internal.persistence;

import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.storefront.domain.PageSection;
import com.commerceos.storefront.domain.PageSectionType;
import com.commerceos.storefront.domain.PageSeo;
import com.commerceos.storefront.domain.PageStatus;
import com.commerceos.storefront.domain.StorefrontPage;
import com.commerceos.storefront.domain.StorefrontSchemaPolicy;
import com.commerceos.storefront.domain.StorefrontTheme;
import com.commerceos.storefront.domain.ThemeFooterConfig;
import com.commerceos.storefront.domain.ThemeNavItem;
import com.commerceos.storefront.domain.ThemeSettings;
import com.commerceos.storefront.domain.ThemeStatus;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * JDBC repository for tenant-scoped {@code themes}, {@code pages}, and {@code page_sections}
 * protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class StorefrontJdbcRepository {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JsonMapper jsonMapper;

    public StorefrontJdbcRepository(
            JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor, JsonMapper jsonMapper) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public boolean hasAnyTheme(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer count = jdbcClient
                .sql("SELECT COUNT(*)::int FROM public.themes WHERE tenant_id = :tenantId")
                .param("tenantId", tenantId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    public Optional<StorefrontTheme> findPublishedTheme(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, preset_code, revision, schema_version, status, settings,
                               based_on_theme_id, created_by_user_id, updated_by_user_id,
                               published_at, version, created_at, updated_at
                        FROM public.themes
                        WHERE tenant_id = :tenantId
                          AND status = 'PUBLISHED'
                        ORDER BY revision DESC, id DESC
                        LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .query(this::mapTheme)
                .optional();
    }

    public Optional<StorefrontTheme> findDraftTheme(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, preset_code, revision, schema_version, status, settings,
                               based_on_theme_id, created_by_user_id, updated_by_user_id,
                               published_at, version, created_at, updated_at
                        FROM public.themes
                        WHERE tenant_id = :tenantId
                          AND status = 'DRAFT'
                        ORDER BY revision DESC, id DESC
                        LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .query(this::mapTheme)
                .optional();
    }

    public Optional<StorefrontTheme> findThemeById(UUID tenantId, UUID themeId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, preset_code, revision, schema_version, status, settings,
                               based_on_theme_id, created_by_user_id, updated_by_user_id,
                               published_at, version, created_at, updated_at
                        FROM public.themes
                        WHERE tenant_id = :tenantId
                          AND id = :themeId
                        LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .param("themeId", themeId)
                .query(this::mapTheme)
                .optional();
    }

    public Optional<StorefrontPage> findPageById(UUID tenantId, UUID pageId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, revision_id, based_on_page_id, title, seo, body_text,
                               status, created_by_user_id, updated_by_user_id, published_at, version,
                               created_at, updated_at
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND id = :pageId
                        LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .param("pageId", pageId)
                .query(this::mapPage)
                .optional();
    }

    public List<StorefrontTheme> listThemesByTenant(UUID tenantId, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, preset_code, revision, schema_version, status, settings,
                               based_on_theme_id, created_by_user_id, updated_by_user_id,
                               published_at, version, created_at, updated_at
                        FROM public.themes
                        WHERE tenant_id = :tenantId
                        ORDER BY revision DESC, id DESC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("limit", limit)
                .query(this::mapTheme)
                .list();
    }

    public List<StorefrontPage> listPageRevisionsBySlug(UUID tenantId, String slug, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, revision_id, based_on_page_id, title, seo, body_text,
                               status, created_by_user_id, updated_by_user_id, published_at, version,
                               created_at, updated_at
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND slug = :slug
                        ORDER BY version DESC, updated_at DESC, id DESC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .param("limit", limit)
                .query(this::mapPage)
                .list();
    }

    public long findMaxThemeRevision(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long maxRev = jdbcClient
                .sql("SELECT COALESCE(MAX(revision), 0)::bigint FROM public.themes WHERE tenant_id = :tenantId")
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();
        return maxRev == null ? 0L : maxRev;
    }

    public long sumThemeVersions(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long sum = jdbcClient
                .sql("SELECT COALESCE(SUM(version), 0)::bigint FROM public.themes WHERE tenant_id = :tenantId")
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();
        return sum == null ? 0L : sum;
    }

    public List<UUID> lockTenantThemes(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT id FROM public.themes WHERE tenant_id = :tenantId ORDER BY id ASC FOR UPDATE")
                .param("tenantId", tenantId)
                .query(UUID.class)
                .list();
    }

    public int archivePublishedTheme(UUID tenantId, UUID themeId, UUID updatedByUserId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.themes
                        SET status = 'ARCHIVED',
                            updated_by_user_id = :updatedByUserId,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :themeId
                          AND status = 'PUBLISHED'
                        """)
                .param("updatedByUserId", updatedByUserId)
                .param("updatedAt", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("themeId", themeId)
                .update();
    }

    public int promoteDraftThemeToPublished(
            UUID tenantId, UUID draftId, long expectedVersion, UUID updatedByUserId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.themes
                        SET status = 'PUBLISHED',
                            published_at = :publishedAt,
                            updated_by_user_id = :updatedByUserId,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :draftId
                          AND status = 'DRAFT'
                          AND version = :expectedVersion
                        """)
                .param("publishedAt", toUtcOffset(now))
                .param("updatedByUserId", updatedByUserId)
                .param("updatedAt", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("draftId", draftId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public List<UUID> lockTenantPagesBySlug(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND slug = :slug
                        ORDER BY id ASC
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query(UUID.class)
                .list();
    }

    public long sumPageVersionsBySlug(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long sum = jdbcClient
                .sql("""
                        SELECT COALESCE(SUM(version), 0)::bigint
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND slug = :slug
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query(Long.class)
                .single();
        return sum == null ? 0L : sum;
    }

    public long findMaxPageVersionBySlug(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long maxVer = jdbcClient
                .sql("""
                        SELECT COALESCE(MAX(version), 0)::bigint
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND slug = :slug
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query(Long.class)
                .single();
        return maxVer == null ? 0L : maxVer;
    }

    public int archivePublishedPage(UUID tenantId, UUID pageId, UUID updatedByUserId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.pages
                        SET status = 'ARCHIVED',
                            updated_by_user_id = :updatedByUserId,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :pageId
                          AND status = 'PUBLISHED'
                        """)
                .param("updatedByUserId", updatedByUserId)
                .param("updatedAt", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("pageId", pageId)
                .update();
    }

    public int promoteDraftPageToPublished(
            UUID tenantId, UUID draftId, long expectedVersion, UUID updatedByUserId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.pages
                        SET status = 'PUBLISHED',
                            published_at = :publishedAt,
                            updated_by_user_id = :updatedByUserId,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :draftId
                          AND status = 'DRAFT'
                          AND version = :expectedVersion
                        """)
                .param("publishedAt", toUtcOffset(now))
                .param("updatedByUserId", updatedByUserId)
                .param("updatedAt", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("draftId", draftId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public int updateDraftThemeWithVersion(
            UUID tenantId,
            UUID draftId,
            String presetCode,
            int schemaVersion,
            ThemeSettings settings,
            UUID updatedByUserId,
            long expectedVersion,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String settingsJson = writeJson(settings);
        return jdbcClient
                .sql("""
                        UPDATE public.themes
                        SET preset_code = :presetCode,
                            schema_version = :schemaVersion,
                            settings = CAST(:settings AS jsonb),
                            updated_by_user_id = :updatedByUserId,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :draftId
                          AND status = 'DRAFT'
                          AND version = :expectedVersion
                        """)
                .param("presetCode", presetCode)
                .param("schemaVersion", schemaVersion)
                .param("settings", settingsJson)
                .param("updatedByUserId", updatedByUserId)
                .param("updatedAt", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("draftId", draftId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public Optional<StorefrontPage> findPublishedPageBySlug(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, revision_id, based_on_page_id, title, seo, body_text,
                               status, created_by_user_id, updated_by_user_id, published_at, version,
                               created_at, updated_at
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND slug = :slug
                          AND status = 'PUBLISHED'
                        LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query(this::mapPage)
                .optional();
    }

    public List<String> listPublishedPageSlugsExcluding(UUID tenantId, String excludedSlug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT slug
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND status = 'PUBLISHED'
                          AND slug <> :excludedSlug
                        ORDER BY slug ASC
                        """)
                .param("tenantId", tenantId)
                .param("excludedSlug", excludedSlug)
                .query(String.class)
                .list();
    }

    public Optional<StorefrontPage> findDraftPageBySlug(UUID tenantId, String slug) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, revision_id, based_on_page_id, title, seo, body_text,
                               status, created_by_user_id, updated_by_user_id, published_at, version,
                               created_at, updated_at
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND slug = :slug
                          AND status = 'DRAFT'
                        LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .param("slug", slug)
                .query(this::mapPage)
                .optional();
    }

    public List<StorefrontPage> listPublishedPages(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, revision_id, based_on_page_id, title, seo, body_text,
                               status, created_by_user_id, updated_by_user_id, published_at, version,
                               created_at, updated_at
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND status = 'PUBLISHED'
                        ORDER BY slug ASC
                        """)
                .param("tenantId", tenantId)
                .query(this::mapPage)
                .list();
    }

    public List<StorefrontPage> listDraftPages(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, slug, revision_id, based_on_page_id, title, seo, body_text,
                               status, created_by_user_id, updated_by_user_id, published_at, version,
                               created_at, updated_at
                        FROM public.pages
                        WHERE tenant_id = :tenantId
                          AND status = 'DRAFT'
                        ORDER BY slug ASC
                        """)
                .param("tenantId", tenantId)
                .query(this::mapPage)
                .list();
    }

    public int archiveDraftPageWithVersion(
            UUID tenantId, String slug, long expectedVersion, UUID updatedByUserId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.pages
                        SET status = 'ARCHIVED',
                            updated_by_user_id = :updatedByUserId,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND slug = :slug
                          AND status = 'DRAFT'
                          AND version = :expectedVersion
                        """)
                .param("updatedByUserId", updatedByUserId)
                .param("updatedAt", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("slug", slug)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public List<PageSection> findSectionsByPageId(UUID tenantId, UUID pageId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, page_id, type, position, props, schema_version, created_at, updated_at
                        FROM public.page_sections
                        WHERE tenant_id = :tenantId
                          AND page_id = :pageId
                        ORDER BY position ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("pageId", pageId)
                .query(this::mapSection)
                .list();
    }

    public void insertTheme(StorefrontTheme theme) {
        tenantTxExecutor.bindCurrentTransactionToTenant(theme.tenantId());
        String settingsJson = writeJson(theme.settings());
        jdbcClient
                .sql("""
                        INSERT INTO public.themes (
                            id, tenant_id, preset_code, revision, schema_version, status, settings,
                            based_on_theme_id, created_by_user_id, updated_by_user_id,
                            published_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :presetCode, :revision, :schemaVersion, :status, CAST(:settings AS jsonb),
                            :basedOnThemeId, :createdByUserId, :updatedByUserId,
                            :publishedAt, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", theme.id())
                .param("tenantId", theme.tenantId())
                .param("presetCode", theme.presetCode())
                .param("revision", theme.revision())
                .param("schemaVersion", theme.schemaVersion())
                .param("status", theme.status().name())
                .param("settings", settingsJson)
                .param("basedOnThemeId", theme.basedOnThemeId())
                .param("createdByUserId", theme.createdByUserId())
                .param("updatedByUserId", theme.updatedByUserId())
                .param("publishedAt", toUtcOffset(theme.publishedAt()))
                .param("version", theme.version())
                .param("createdAt", toUtcOffset(theme.createdAt()))
                .param("updatedAt", toUtcOffset(theme.updatedAt()))
                .update();
    }

    public void insertPage(StorefrontPage page) {
        tenantTxExecutor.bindCurrentTransactionToTenant(page.tenantId());
        String seoJson = writeJson(page.seo());
        jdbcClient
                .sql("""
                        INSERT INTO public.pages (
                            id, tenant_id, slug, revision_id, based_on_page_id, title, seo, body_text,
                            status, created_by_user_id, updated_by_user_id, published_at, version,
                            created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :slug, :revisionId, :basedOnPageId, :title,
                            CAST(:seo AS jsonb), :bodyText,
                            :status, :createdByUserId, :updatedByUserId, :publishedAt, :version,
                            :createdAt, :updatedAt
                        )
                        """)
                .param("id", page.id())
                .param("tenantId", page.tenantId())
                .param("slug", page.slug())
                .param("revisionId", page.revisionId())
                .param("basedOnPageId", page.basedOnPageId())
                .param("title", page.title())
                .param("seo", seoJson)
                .param("bodyText", page.bodyText())
                .param("status", page.status().name())
                .param("createdByUserId", page.createdByUserId())
                .param("updatedByUserId", page.updatedByUserId())
                .param("publishedAt", toUtcOffset(page.publishedAt()))
                .param("version", page.version())
                .param("createdAt", toUtcOffset(page.createdAt()))
                .param("updatedAt", toUtcOffset(page.updatedAt()))
                .update();
    }

    public void insertPageSection(PageSection section) {
        tenantTxExecutor.bindCurrentTransactionToTenant(section.tenantId());
        String propsJson = writeJson(section.props());
        jdbcClient
                .sql("""
                        INSERT INTO public.page_sections (
                            id, tenant_id, page_id, type, position, props, schema_version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :pageId, :type, :position, CAST(:props AS jsonb),
                            :schemaVersion, :createdAt, :updatedAt
                        )
                        """)
                .param("id", section.id())
                .param("tenantId", section.tenantId())
                .param("pageId", section.pageId())
                .param("type", section.type().name())
                .param("position", section.position())
                .param("props", propsJson)
                .param("schemaVersion", section.schemaVersion())
                .param("createdAt", toUtcOffset(section.createdAt()))
                .param("updatedAt", toUtcOffset(section.updatedAt()))
                .update();
    }

    public boolean updateBaselineThemeIfUnmodified(
            UUID tenantId, String presetCode, ThemeSettings settings, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String settingsJson = writeJson(settings);
        int updated = jdbcClient
                .sql("""
                        UPDATE public.themes
                        SET preset_code = :presetCode,
                            settings = CAST(:settings AS jsonb),
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND status = 'PUBLISHED'
                          AND version = 1
                          AND revision = 1
                        """)
                .param("presetCode", presetCode)
                .param("settings", settingsJson)
                .param("updatedAt", toUtcOffset(now))
                .param("tenantId", tenantId)
                .update();
        return updated == 1;
    }

    public void updateBaselinePageSectionProps(
            UUID tenantId, UUID pageId, int position, PageSectionType type, Map<String, Object> props, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String propsJson = writeJson(props);
        jdbcClient
                .sql("""
                        UPDATE public.page_sections ps
                        SET props = CAST(:props AS jsonb),
                            updated_at = :updatedAt
                        FROM public.pages p
                        WHERE ps.tenant_id = :tenantId
                          AND ps.page_id = :pageId
                          AND ps.position = :position
                          AND ps.type = :type
                          AND p.id = ps.page_id
                          AND p.tenant_id = ps.tenant_id
                          AND p.version = 1
                        """)
                .param("props", propsJson)
                .param("updatedAt", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("pageId", pageId)
                .param("position", position)
                .param("type", type.name())
                .update();
    }

    /**
     * Ensures newly provisioned or uninitialized tenants receive safe domain-neutral defaults
     * without overwriting any existing storefront configuration and without publishing fabricated
     * legal/policy pages.
     */
    public boolean ensureInitialStorefrontDefaults(
            UUID tenantId, String displayName, String brandTagline, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (hasAnyTheme(tenantId)) {
            return false;
        }
        String safeBrandName = StorefrontSchemaPolicy.requirePlainText(
                displayName == null || displayName.isBlank() ? "Storefront" : displayName, "brandName", 1, 120);
        String safeTagline = brandTagline == null || brandTagline.isBlank()
                ? "Curated commerce storefront"
                : StorefrontSchemaPolicy.sanitizeOptionalText(brandTagline, "brandTagline", 160);

        UUID themeId = UUID.nameUUIDFromBytes((tenantId + ":theme:1").getBytes(StandardCharsets.UTF_8));
        ThemeSettings settings = StorefrontSchemaPolicy.validateThemeSettings(new ThemeSettings(
                safeBrandName,
                "#171717",
                "#FFFFFF",
                "GEIST",
                "EDITORIAL",
                List.of(new ThemeNavItem("Collections", "/collections"), new ThemeNavItem("About", "/pages/about")),
                new ThemeFooterConfig(safeTagline, true)));
        insertTheme(new StorefrontTheme(
                themeId, tenantId, "EDITORIAL_DEFAULT", 1L, ThemeStatus.PUBLISHED, settings, now, 1L, now, now));

        if (findPublishedPageBySlug(tenantId, "home").isEmpty()) {
            UUID homeId = UUID.nameUUIDFromBytes((tenantId + ":page:home:1").getBytes(StandardCharsets.UTF_8));
            StorefrontPage homePage = new StorefrontPage(
                    homeId,
                    tenantId,
                    "home",
                    themeId,
                    safeBrandName,
                    StorefrontSchemaPolicy.validateSeo(
                            new PageSeo(safeBrandName, "Storefront catalog and collections")),
                    null,
                    PageStatus.PUBLISHED,
                    now,
                    1L,
                    now,
                    now);
            insertPage(homePage);

            List<PageSection> sections = List.of(
                    section(
                            homeId,
                            tenantId,
                            PageSectionType.ANNOUNCEMENT,
                            0,
                            Map.of("text", "Welcome to " + safeBrandName, "href", "/collections"),
                            now),
                    section(
                            homeId,
                            tenantId,
                            PageSectionType.HERO,
                            1,
                            Map.of(
                                    "heading",
                                    safeBrandName,
                                    "subheading",
                                    safeTagline,
                                    "ctaLabel",
                                    "Explore Collections",
                                    "ctaHref",
                                    "/collections"),
                            now),
                    section(
                            homeId,
                            tenantId,
                            PageSectionType.FEATURED_COLLECTIONS,
                            2,
                            Map.of("heading", "Featured Collections", "maxItems", 4),
                            now),
                    section(
                            homeId,
                            tenantId,
                            PageSectionType.NEW_ARRIVALS,
                            3,
                            Map.of("heading", "New Arrivals", "maxItems", 8),
                            now),
                    section(
                            homeId,
                            tenantId,
                            PageSectionType.TRUST_POLICY_STRIP,
                            4,
                            Map.of("items", List.of("Transparent Pricing", "Verified Checkout")),
                            now),
                    section(homeId, tenantId, PageSectionType.FOOTER, 5, Map.of("copyright", safeBrandName), now));
            StorefrontSchemaPolicy.validateSections(sections);
            for (PageSection sec : sections) {
                insertPageSection(sec);
            }
        }
        return true;
    }

    private static PageSection section(
            UUID pageId, UUID tenantId, PageSectionType type, int pos, Map<String, Object> props, Instant now) {
        UUID sectionId = UUID.nameUUIDFromBytes((pageId + ":" + pos).getBytes(StandardCharsets.UTF_8));
        return new PageSection(
                sectionId,
                tenantId,
                pageId,
                type,
                pos,
                StorefrontSchemaPolicy.validateSectionProps(type, props),
                1,
                now,
                now);
    }

    private StorefrontTheme mapTheme(ResultSet rs, int rowNum) throws SQLException {
        ThemeSettings settings;
        try {
            settings = jsonMapper.readValue(rs.getString("settings"), ThemeSettings.class);
        } catch (JacksonException ex) {
            throw new SQLException("Corrupted theme settings JSON in database", ex);
        }
        return new StorefrontTheme(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("preset_code"),
                rs.getLong("revision"),
                rs.getInt("schema_version"),
                ThemeStatus.valueOf(rs.getString("status")),
                settings,
                rs.getObject("based_on_theme_id", UUID.class),
                rs.getObject("created_by_user_id", UUID.class),
                rs.getObject("updated_by_user_id", UUID.class),
                toInstant(rs.getObject("published_at", OffsetDateTime.class)),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private StorefrontPage mapPage(ResultSet rs, int rowNum) throws SQLException {
        PageSeo seo;
        try {
            seo = jsonMapper.readValue(rs.getString("seo"), PageSeo.class);
        } catch (JacksonException ex) {
            throw new SQLException("Corrupted page SEO JSON in database", ex);
        }
        return new StorefrontPage(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("slug"),
                rs.getObject("revision_id", UUID.class),
                rs.getObject("based_on_page_id", UUID.class),
                rs.getString("title"),
                seo,
                rs.getString("body_text"),
                PageStatus.valueOf(rs.getString("status")),
                rs.getObject("created_by_user_id", UUID.class),
                rs.getObject("updated_by_user_id", UUID.class),
                toInstant(rs.getObject("published_at", OffsetDateTime.class)),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private PageSection mapSection(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> props;
        try {
            props = jsonMapper.readValue(rs.getString("props"), MAP_TYPE);
        } catch (JacksonException ex) {
            throw new SQLException("Corrupted page section props JSON in database", ex);
        }
        return new PageSection(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("page_id", UUID.class),
                PageSectionType.valueOf(rs.getString("type")),
                rs.getInt("position"),
                props,
                rs.getInt("schema_version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private String writeJson(Object value) {
        try {
            return jsonMapper.writeValueAsString(value);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize storefront JSON", ex);
        }
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
