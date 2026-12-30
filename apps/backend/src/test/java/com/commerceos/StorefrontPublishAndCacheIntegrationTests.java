package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.storefront.application.StorefrontCdnPurgePort;
import com.commerceos.storefront.internal.cache.NoOpCdnPurgeAdapter;
import com.commerceos.storefront.internal.cache.StorefrontCacheInvalidationOutboxHandler;
import com.commerceos.storefront.internal.cache.StorefrontCacheService;
import com.commerceos.storefront.internal.config.StorefrontProperties;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL + Redis verification of Phase 10B.5 atomic theme/page publishing, immutable
 * revision history, rollback validation, optimistic locking concurrency, MFA step-up gating,
 * durable outbox invalidation fencing, and fail-open Redis degradation.
 */
class StorefrontPublishAndCacheIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String THEME_DRAFT = "/api/v1/merchant/storefront/theme/draft";
    private static final String THEME_PUBLISH = "/api/v1/merchant/storefront/theme/publish";
    private static final String THEME_REVS = "/api/v1/merchant/storefront/theme/revisions";
    private static final String THEME_ROLLBACK = "/api/v1/merchant/storefront/theme/rollback";
    private static final String PAGES = "/api/v1/merchant/storefront/pages";
    private static final String PASSWORD = "PublishOwnerPass#2026";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Autowired
    private StorefrontCacheService cacheService;

    @Autowired
    private StorefrontCacheInvalidationOutboxHandler outboxHandler;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    void publishesRollsBackConcurrentlyIsolatesTenantsAndFencesRedisInvalidation() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "pub-own-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "Publish Owner"));
        ProvisionTenantResult storeA = provisionTenantResult("puba-" + s, "Brand A", ownerEmail, true);
        ProvisionTenantResult storeB = provisionTenantResult("pubb-" + s, "Brand B", ownerEmail, true);
        ProvisionTenantResult storeUnpub = provisionTenantResult("pubu-" + s, "Unpublished Store", ownerEmail, false);
        UUID tenantA = storeA.tenantId();
        UUID tenantB = storeB.tenantId();
        UUID tenantUnpub = storeUnpub.tenantId();
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(tenantB, ownerEmail, SystemRole.OWNER);
        addMembership(tenantUnpub, ownerEmail, SystemRole.OWNER);

        String catEmail = "pub-cat-" + s + "@brand.test";
        LoginResult cat = enrollMfa(registerAndVerifyMerchant(catEmail, PASSWORD, "Catalog Staff"));
        addMembership(tenantA, catEmail, SystemRole.CATALOG);

        // Prewarm Redis caches for both Store A and Store B
        JsonNode initialCfgA = fetchPublicConfig(storeA.primaryHost());
        JsonNode initialCfgB = fetchPublicConfig(storeB.primaryHost());
        String initialThemeAId = initialCfgA.at("/theme/id").asString();
        assertThat(initialCfgA.at("/theme/settings/brandName").asString()).isEqualTo("Brand A");
        assertThat(initialCfgB.at("/theme/settings/brandName").asString()).isEqualTo("Brand B");
        assertThat(redisTemplate.opsForValue().get(StorefrontCacheService.themeKey(tenantA)))
                .isNotBlank();
        assertThat(redisTemplate.opsForValue().get(StorefrontCacheService.themeKey(tenantB)))
                .isNotBlank();

        // Draft theme for Store A and verify RBAC / If-Match gates
        mockMvc.perform(put(THEME_DRAFT)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(themePayload("Brand A Rev 2", "#1E3A8A")))
                .andExpect(status().isCreated());

        // CATALOG cannot publish (403)
        mockMvc.perform(post(THEME_PUBLISH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", cat.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(cat.sessionCookie()))
                .andExpect(status().isForbidden());

        // Stale If-Match rejected (412)
        mockMvc.perform(post(THEME_PUBLISH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"99\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isPreconditionFailed());

        // Concurrent double publish: strictly 1 succeeds (200), 1 fails (409 or 412)
        List<Integer> statuses = runConcurrentPublish(owner, tenantA, THEME_PUBLISH, "\"1\"");
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);

        // Store A updated immediately; Store B untouched; outbox + audit recorded
        JsonNode afterPubA = fetchPublicConfig(storeA.primaryHost());
        assertThat(afterPubA.at("/theme/settings/brandName").asString()).isEqualTo("Brand A Rev 2");
        assertThat(fetchPublicConfig(storeB.primaryHost())
                        .at("/theme/settings/brandName")
                        .asString())
                .isEqualTo("Brand B");
        assertThat(countOutboxEvents(tenantA, StorefrontCacheInvalidationOutboxHandler.EVENT_TYPE))
                .isEqualTo(1);
        assertThat(countAuditEvents(tenantA, "THEME_PUBLISHED")).isEqualTo(1);

        // Process durable outbox event and confirm idempotency + monotonic fence blocks stale regression
        int processed = outboxCoordinator.processTenantOnce(tenantA, "test-worker");
        assertThat(processed).isEqualTo(1);
        verifyFencedOutboxIdempotencyAndOutOfOrder(tenantA, storeA.primaryHost());

        // History retains original immutable theme row as ARCHIVED
        MvcResult histRes = mockMvc.perform(get(THEME_REVS)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode histItems =
                jsonMapper.readTree(histRes.getResponse().getContentAsString()).path("items");
        assertThat(histItems.size()).isEqualTo(2);

        // Rollback Store A back to initialThemeAId -> creates NEW immutable PUBLISHED copy (rev 3)
        MvcResult rbRes = mockMvc.perform(post(THEME_ROLLBACK)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetThemeId\":\"" + initialThemeAId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revisionOrVersion").value(3))
                .andExpect(jsonPath("$.storefrontPublished").value(true))
                .andReturn();
        UUID restoredThemeId = UUID.fromString(jsonMapper
                .readTree(rbRes.getResponse().getContentAsString())
                .path("publishedRevisionId")
                .asString());
        assertThat(restoredThemeId).isNotEqualTo(UUID.fromString(initialThemeAId));
        assertThat(fetchPublicConfig(storeA.primaryHost())
                        .at("/theme/settings/brandName")
                        .asString())
                .isEqualTo("Brand A");
        assertThat(countAuditEvents(tenantA, "THEME_ROLLED_BACK")).isEqualTo(1);

        // Unsafe historical ARCHIVED theme fails rollback validation (422)
        UUID unsafeArchivedId = insertUnsafeArchivedTheme(tenantA, 99L);
        mockMvc.perform(post(THEME_ROLLBACK)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetThemeId\":\"" + unsafeArchivedId + "\"}"))
                .andExpect(status().isUnprocessableContent());

        verifyPagePublishRollbackAndUnpublishedGate(
                owner, tenantA, storeA.primaryHost(), tenantUnpub, storeUnpub.primaryHost(), s);
    }

    private void verifyFencedOutboxIdempotencyAndOutOfOrder(UUID tenantA, String hostA) throws Exception {
        // Warm cache again, then dispatch stale sequence 1 (must be ignored without deleting cache)
        fetchPublicConfig(hostA);
        String cachedBefore = redisTemplate.opsForValue().get(StorefrontCacheService.themeKey(tenantA));
        assertThat(cachedBefore).isNotBlank();

        OutboxClaim staleClaim = new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantA,
                UUID.randomUUID(),
                "STOREFRONT_CONTENT",
                "theme",
                1L,
                StorefrontCacheInvalidationOutboxHandler.EVENT_TYPE,
                1,
                "{\"scope\":\"theme\",\"invalidationSeq\":1}",
                1,
                5,
                UUID.randomUUID(),
                testClock.instant().plusSeconds(30));
        outboxHandler.handle(staleClaim);
        assertThat(redisTemplate.opsForValue().get(StorefrontCacheService.themeKey(tenantA)))
                .isEqualTo(cachedBefore);

        // Higher sequence 200 clears cache idempotently (calling twice never errors)
        OutboxClaim freshClaim = new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantA,
                UUID.randomUUID(),
                "STOREFRONT_CONTENT",
                "theme",
                200L,
                StorefrontCacheInvalidationOutboxHandler.EVENT_TYPE,
                1,
                "{\"scope\":\"theme\",\"invalidationSeq\":200}",
                1,
                5,
                UUID.randomUUID(),
                testClock.instant().plusSeconds(30));
        outboxHandler.handle(freshClaim);
        assertThat(redisTemplate.opsForValue().get(StorefrontCacheService.themeKey(tenantA)))
                .isNull();
        outboxHandler.handle(freshClaim);
    }

    private void verifyPagePublishRollbackAndUnpublishedGate(
            LoginResult owner, UUID tenantA, String hostA, UUID tenantUnpub, String hostUnpub, String suffix)
            throws Exception {
        String slug = "release-" + suffix;
        // Create draft page -> not publicly visible yet
        MvcResult createdRes = mockMvc.perform(post(PAGES)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pagePayload(slug, "Release V1", "Initial launch notes.")))
                .andExpect(status().isCreated())
                .andReturn();
        String v1Id = jsonMapper
                .readTree(createdRes.getResponse().getContentAsString())
                .path("id")
                .asString();

        assertThat(fetchPublicPageStatus(hostA, slug)).isEqualTo(404);

        // Publish page v1
        mockMvc.perform(post(PAGES + "/" + slug + "/publish")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pageSlug").value(slug));
        assertThat(fetchPublicPage(hostA, slug).path("title").asString()).isEqualTo("Release V1");
        assertThat(fetchPublicConfig(hostA).path("publishedPageSlugs").toString())
                .contains(slug);

        // Create and publish draft v2
        mockMvc.perform(put(PAGES + "/" + slug + "/draft")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pageUpdatePayload("Release V2", "Updated release notes.")))
                .andExpect(status().isCreated());
        mockMvc.perform(post(PAGES + "/" + slug + "/publish")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk());
        assertThat(fetchPublicPage(hostA, slug).path("title").asString()).isEqualTo("Release V2");

        // Rollback page back to v1 -> creates new immutable PUBLISHED copy
        mockMvc.perform(post(PAGES + "/" + slug + "/rollback")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetPageId\":\"" + v1Id + "\"}"))
                .andExpect(status().isOk());
        assertThat(fetchPublicPage(hostA, slug).path("title").asString()).isEqualTo("Release V1");

        // Publishing theme on an UNPUBLISHED tenant NEVER sets storefront_published=true
        mockMvc.perform(put(THEME_DRAFT)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantUnpub.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(themePayload("Still Unpublished Brand", "#0F4C5C")))
                .andExpect(status().isCreated());
        mockMvc.perform(post(THEME_PUBLISH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantUnpub.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storefrontPublished").value(false));
        assertThat(fetchPublicConfigStatus(hostUnpub)).isEqualTo(403);
    }

    @Test
    void degradesSafelyWhenRedisUnavailableAndSurfacesRetryableOutboxFailure() {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> failingOps = org.mockito.Mockito.mock(ValueOperations.class);
        org.mockito.Mockito.when(failingOps.get(org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new DataAccessResourceFailureException("Redis down"));
        StringRedisTemplate failingRedis = org.mockito.Mockito.mock(StringRedisTemplate.class);
        org.mockito.Mockito.when(failingRedis.opsForValue()).thenReturn(failingOps);
        org.mockito.Mockito.when(failingRedis.execute(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyList(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenThrow(new DataAccessResourceFailureException("Redis down"));

        StorefrontCacheService degradedCache =
                new StorefrontCacheService(failingRedis, jsonMapper, new StorefrontProperties(false, null));
        UUID tenantId = UUID.randomUUID();
        assertThat(degradedCache.currentGen(tenantId)).isEqualTo("0");
        assertThat(degradedCache.getCachedTheme(tenantId)).isEmpty();
        assertThat(degradedCache.invalidateFencedBestEffort(tenantId, StorefrontCacheService.SCOPE_THEME, 1L))
                .isFalse();

        StorefrontCdnPurgePort cdn = new NoOpCdnPurgeAdapter();
        StorefrontCacheInvalidationOutboxHandler degradedHandler =
                new StorefrontCacheInvalidationOutboxHandler(degradedCache, cdn, jsonMapper);
        OutboxClaim claim = new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantId,
                UUID.randomUUID(),
                "STOREFRONT_CONTENT",
                "theme",
                1L,
                StorefrontCacheInvalidationOutboxHandler.EVENT_TYPE,
                1,
                "{\"scope\":\"theme\",\"invalidationSeq\":1}",
                1,
                5,
                UUID.randomUUID(),
                testClock.instant().plusSeconds(30));
        assertThatThrownBy(() -> degradedHandler.handle(claim))
                .isInstanceOf(OutboxHandlingException.class)
                .hasMessageContaining("Redis cache unavailable");
    }

    private List<Integer> runConcurrentPublish(LoginResult owner, UUID tenantId, String path, String ifMatch)
            throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> f1 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return mockMvc.perform(post(path)
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", owner.csrfToken())
                                .header("X-Tenant-Id", tenantId.toString())
                                .header("If-Match", ifMatch)
                                .cookie(owner.sessionCookie()))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> f2 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return mockMvc.perform(post(path)
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", owner.csrfToken())
                                .header("X-Tenant-Id", tenantId.toString())
                                .header("If-Match", ifMatch)
                                .cookie(owner.sessionCookie()))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            ready.await();
            go.countDown();
            return List.of(f1.get(), f2.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private JsonNode fetchPublicConfig(String host) throws Exception {
        MvcResult res = performPublicGet(host, "/api/v1/storefront/config");
        assertThat(res.getResponse().getStatus())
                .as(
                        "GET /api/v1/storefront/config host=%s body=%s",
                        host, res.getResponse().getContentAsString())
                .isEqualTo(200);
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }

    private int fetchPublicConfigStatus(String host) throws Exception {
        return performPublicGet(host, "/api/v1/storefront/config").getResponse().getStatus();
    }

    private JsonNode fetchPublicPage(String host, String slug) throws Exception {
        MvcResult res = performPublicGet(host, "/api/v1/storefront/pages/" + slug);
        assertThat(res.getResponse().getStatus())
                .as(
                        "GET /api/v1/storefront/pages/%s body=%s",
                        slug, res.getResponse().getContentAsString())
                .isEqualTo(200);
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }

    private int fetchPublicPageStatus(String host, String slug) throws Exception {
        return performPublicGet(host, "/api/v1/storefront/pages/" + slug)
                .getResponse()
                .getStatus();
    }

    private MvcResult performPublicGet(String host, String path) throws Exception {
        long ts = testClock.instant().getEpochSecond();
        String sig = InternalHostSignatureVerifier.signHex(INTERNAL_HMAC_KEY_B64, "GET", path, ts, host);
        return mockMvc.perform(get(path)
                        .header("Host", host)
                        .header("X-Test-Trusted-Storefront-Host", host)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, host)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts))
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig))
                .andReturn();
    }

    private UUID insertUnsafeArchivedTheme(UUID tenantId, long revision) throws Exception {
        UUID id = UUID.randomUUID();
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement st = conn.prepareStatement("""
                            INSERT INTO public.themes (
                                id, tenant_id, preset_code, revision, schema_version, status, settings,
                                version, created_at, updated_at
                            ) VALUES (?, ?, 'EDITORIAL_DEFAULT', ?, 1, 'ARCHIVED', CAST(? AS jsonb), 1, now(), now())
                            """)) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                st.setObject(1, id);
                st.setObject(2, tenantId);
                st.setLong(3, revision);
                st.setString(4, """
                        {"brandName":"Low Contrast","accentColor":"#FFFF00","onAccentColor":"#FFFFFF","fontPreset":"GEIST","layoutPreset":"EDITORIAL","navigation":[],"footer":{"tagline":"Bad","showPolicyLinks":true}}
                        """);
                st.executeUpdate();
                conn.commit();
            }
        }
        return id;
    }

    private int countOutboxEvents(UUID tenantId, String eventType) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement st = conn.prepareStatement(
                            "SELECT COUNT(*)::int FROM public.outbox_events WHERE tenant_id = ? AND type = ?")) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                st.setObject(1, tenantId);
                st.setString(2, eventType);
                try (ResultSet rs = st.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        }
    }

    private int countAuditEvents(UUID tenantId, String action) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement st = conn.prepareStatement(
                            "SELECT COUNT(*)::int FROM public.audit_logs WHERE tenant_id = ? AND action = ?")) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                st.setObject(1, tenantId);
                st.setString(2, action);
                try (ResultSet rs = st.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        }
    }

    private static String themePayload(String brandName, String accent) {
        return """
                {
                  "presetCode": "WARM_CRAFT",
                  "settings": {
                    "brandName": "%s",
                    "accentColor": "%s",
                    "onAccentColor": "#FFFFFF",
                    "fontPreset": "INTER",
                    "layoutPreset": "SHOWCASE",
                    "navigation": [{"label": "Shop", "href": "/products"}],
                    "footer": {"tagline": "Published tagline", "showPolicyLinks": true}
                  }
                }
                """.formatted(brandName, accent);
    }

    private static String pagePayload(String slug, String title, String body) {
        return """
                {
                  "slug": "%s",
                  "title": "%s",
                  "seo": {"title": "%s", "description": "Release notes"},
                  "bodyText": "%s",
                  "sections": [{"type": "HERO", "props": {"heading": "%s"}}]
                }
                """.formatted(slug, title, title, body, title);
    }

    private static String pageUpdatePayload(String title, String body) {
        return """
                {
                  "title": "%s",
                  "seo": {"title": "%s", "description": "Release notes"},
                  "bodyText": "%s",
                  "sections": [{"type": "HERO", "props": {"heading": "%s"}}]
                }
                """.formatted(title, title, body, title);
    }

    private ProvisionTenantResult provisionTenantResult(
            String slug, String displayName, String ownerEmail, boolean published) {
        var result = tenantProvisioningService.provisionTenant(new ProvisionTenantCommand(
                "prov-pub-" + slug, slug, displayName, "Asia/Kolkata", ownerEmail, displayName, "Brand tagline"));
        if (published) {
            tenantProvisioningService.publishStorefront(result.tenantId(), "platform:test");
        }
        testTenantContext.registerTrustedHost(
                result.primaryHost(),
                new com.commerceos.shared.security.ResolvedTenantContext(
                        result.tenantId(), "https://" + result.primaryHost(), published));
        return result;
    }

    private UUID queryUserId(String email) throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement st =
                        conn.prepareStatement("SELECT id FROM public.merchant_users WHERE normalized_email = ?")) {
            st.setString(1, email);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private void addMembership(UUID tenantId, String email, SystemRole role) throws Exception {
        UUID userId = queryUserId(email);
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement st = conn.prepareStatement("""
                            INSERT INTO public.memberships (
                                id, tenant_id, merchant_user_id, system_role, extra_permissions,
                                status, version, created_at, updated_at
                            ) VALUES (?, ?, ?, ?, '{}'::text[], 'ACTIVE', 1, now(), now())
                            """)) {
                setT.setString(1, tenantId.toString());
                setT.execute();
                st.setObject(1, UUID.randomUUID());
                st.setObject(2, tenantId);
                st.setObject(3, userId);
                st.setString(4, role.name());
                st.executeUpdate();
                conn.commit();
            }
        }
    }

    private LoginResult enrollMfa(LoginResult login) throws Exception {
        MvcResult enrollRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        String secret = jsonMapper
                .readTree(enrollRes.getResponse().getContentAsString())
                .path("manualEntrySecret")
                .asString();
        String code = totpService.formatCodeForInstant(decodeBase32(secret), testClock.instant());
        MvcResult confirmRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll/confirm")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authState").value("AUTHENTICATED"))
                .andReturn();
        JsonNode json = jsonMapper.readTree(confirmRes.getResponse().getContentAsString());
        return new LoginResult(
                json,
                confirmRes.getResponse().getCookie("__Host-cos_merchant"),
                json.path("csrfToken").asString(),
                confirmRes.getResponse().getHeaders(org.springframework.http.HttpHeaders.SET_COOKIE));
    }

    private static byte[] decodeBase32(String base32) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        String clean = base32.trim().replace("=", "").replace(" ", "").toUpperCase(java.util.Locale.ROOT);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0;
        int bitsLeft = 0;
        for (int i = 0; i < clean.length(); i++) {
            int val = alphabet.indexOf(clean.charAt(i));
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out.write((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out.toByteArray();
    }

    private static String uniqueSuffix() {
        return Integer.toHexString(SEQ.incrementAndGet()) + Long.toHexString(System.nanoTime() & 0xFFFFL);
    }
}
