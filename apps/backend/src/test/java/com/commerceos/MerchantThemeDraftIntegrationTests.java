package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL integration, security, concurrency, public isolation, immutability trigger,
 * and populated V063 -> V064 upgrade verification for Phase 10B.1.
 */
class MerchantThemeDraftIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String THEME_PATH = "/api/v1/merchant/storefront/theme";
    private static final String DRAFT_PATH = "/api/v1/merchant/storefront/theme/draft";
    private static final String VALIDATE_PATH = "/api/v1/merchant/storefront/theme/draft/validate";
    private static final String MEDIA_PATH = "/api/v1/merchant/storefront/theme/media";
    private static final String PASSWORD = "ThemeOwnerPass#2026";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    private String lastHostA;

    @Test
    void enforcesDraftCrudValidationContrastMediaOwnershipRbacConcurrencyAndPublicIsolation() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "th-own-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "Theme Owner"));
        var resA = provisionTenantResult("tha-" + s, "Theme Store A", ownerEmail, true);
        UUID tenantA = resA.tenantId();
        lastHostA = resA.primaryHost();
        UUID tenantB = provisionTenant("thb-" + s, "Theme Store B", ownerEmail, true);
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(tenantB, ownerEmail, SystemRole.OWNER);

        String catalogEmail = "th-cat-" + s + "@brand.test";
        LoginResult catalogUser = enrollMfa(registerAndVerifyMerchant(catalogEmail, PASSWORD, "Catalog Staff"));
        addMembership(tenantA, catalogEmail, SystemRole.CATALOG);

        String mgrEmail = "th-mgr-" + s + "@brand.test";
        LoginResult mgrNoExtra = enrollMfa(registerAndVerifyMerchant(mgrEmail, PASSWORD, "Plain Manager"));
        addMembership(tenantA, mgrEmail, SystemRole.MANAGER);

        UUID mediaA = seedPublishedImage(tenantA, "SKU-THA-" + s.toUpperCase(java.util.Locale.ROOT));
        UUID mediaB = seedPublishedImage(tenantB, "SKU-THB-" + s.toUpperCase(java.util.Locale.ROOT));

        // 10B1-17: Fresh tenant receives valid published default theme, no draft yet
        mockMvc.perform(get(THEME_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"0\""))
                .andExpect(jsonPath("$.published.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.published.revision").value(1))
                .andExpect(jsonPath("$.published.schemaVersion").value(1))
                .andExpect(jsonPath("$.draft").doesNotExist())
                .andExpect(jsonPath("$.hasUnpublishedChanges").value(false));

        // 10B1-03: Unknown privileged property rejected 400 MALFORMED_REQUEST
        mockMvc.perform(put(DRAFT_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validDraftPayload("#0F4C5C", "#FFFFFF", "INTER", "SHOWCASE", null)
                                .replace("\"presetCode\":", "\"customCss\":\"body{}\",\"presetCode\":")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));

        // 10B1-07: Unsafe light accent rejected 422 VALIDATION_FAILED
        mockMvc.perform(put(DRAFT_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validDraftPayload("#FACC15", "#171717", "GEIST", "EDITORIAL", null)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.violations[0].pointer").value("/settings/accentColor"));

        // Non-mutating /validate reports violations cleanly
        mockMvc.perform(post(VALIDATE_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validDraftPayload("#FACC15", "#FFFFFF", "GEIST", "EDITORIAL", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.violations").isNotEmpty());

        // 10B1-10: Cross-tenant media reference rejected 422
        mockMvc.perform(put(DRAFT_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validDraftPayload("#0F4C5C", "#FFFFFF", "INTER", "SHOWCASE", mediaB)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value("INVALID_MEDIA_REFERENCE"));

        // 10B1-12: Unauthorized roles rejected 403
        mockMvc.perform(put(DRAFT_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", catalogUser.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(catalogUser.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validDraftPayload("#0F4C5C", "#FFFFFF", "INTER", "SHOWCASE", mediaA)))
                .andExpect(status().isForbidden());
        mockMvc.perform(put(DRAFT_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", mgrNoExtra.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(mgrNoExtra.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validDraftPayload("#0F4C5C", "#FFFFFF", "INTER", "SHOWCASE", mediaA)))
                .andExpect(status().isForbidden());

        // 10B1-11 & 10B1-02: Create draft with own published media succeeds (201)
        mockMvc.perform(put(DRAFT_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validDraftPayload("#0F4C5C", "#FFFFFF", "INTER", "SHOWCASE", mediaA)))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.revision").value(2))
                .andExpect(jsonPath("$.settings.accentColor").value("#0F4C5C"))
                .andExpect(jsonPath("$.settings.logoMediaId").value(mediaA.toString()));

        // Tenant A media picker returns only mediaA (never mediaB)
        MvcResult mediaRes = mockMvc.perform(get(MEDIA_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(mediaRes.getResponse().getContentAsString()).contains(mediaA.toString());
        assertThat(mediaRes.getResponse().getContentAsString()).doesNotContain(mediaB.toString());

        // 10B1-13: Stale If-Match rejected 412
        mockMvc.perform(put(DRAFT_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"99\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validDraftPayload("#1E293B", "#FFFFFF", "GEIST", "EDITORIAL", null)))
                .andExpect(status().isPreconditionFailed());

        verifyConcurrencyPublicIsolationAndImmutability(s, owner, tenantA);
    }

    private void verifyConcurrencyPublicIsolationAndImmutability(String s, LoginResult owner, UUID tenantA)
            throws Exception {
        // 10B1-14: Concurrent draft updates with identical If-Match="1" yield exactly one 200 and one 412
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<Integer> f1 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(put(DRAFT_PATH)
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", owner.csrfToken())
                                .header("X-Tenant-Id", tenantA.toString())
                                .header("If-Match", "\"1\"")
                                .cookie(owner.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validDraftPayload("#1E293B", "#FFFFFF", "SYSTEM", "COMPACT_GRID", null)))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> f2 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(put(DRAFT_PATH)
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", owner.csrfToken())
                                .header("X-Tenant-Id", tenantA.toString())
                                .header("If-Match", "\"1\"")
                                .cookie(owner.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validDraftPayload("#3F3F46", "#FFFFFF", "INTER", "SHOWCASE", null)))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<Integer> statuses = List.of(f1.get(10, TimeUnit.SECONDS), f2.get(10, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(200, 412);
        } finally {
            pool.shutdownNow();
        }

        // 10B1-09 & 10B1-15: Public storefront config still serves PUBLISHED #171717 without draft data
        String hostA = lastHostA;
        testTenantContext.registerTrustedHost(
                hostA, new com.commerceos.shared.security.ResolvedTenantContext(tenantA, "https://" + hostA, true));
        long ts = testClock.instant().getEpochSecond();
        String sig = InternalHostSignatureVerifier.signHex(
                INTERNAL_HMAC_KEY_B64, "GET", "/api/v1/storefront/config", ts, hostA);
        MvcResult pubRes = mockMvc.perform(get("/api/v1/storefront/config")
                        .header("Host", hostA)
                        .header("X-Test-Trusted-Storefront-Host", hostA)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, hostA)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts))
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig))
                .andReturn();
        assertThat(pubRes.getResponse().getStatus())
                .as("Public config body=%s host=%s", pubRes.getResponse().getContentAsString(), hostA)
                .isEqualTo(200);
        JsonNode pubJson = jsonMapper.readTree(pubRes.getResponse().getContentAsString());
        assertThat(pubJson.at("/theme/revision").asLong()).isEqualTo(1L);
        assertThat(pubJson.at("/theme/settings/accentColor").asString()).isEqualTo("#171717");
        assertThat(pubRes.getResponse().getContentAsString())
                .doesNotContain("DRAFT")
                .doesNotContain("0F4C5C");

        // Immutability trigger blocks modifying published theme after merchant attribution / version >= 2
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement upd = conn.prepareStatement("""
                            UPDATE public.themes
                            SET preset_code = 'WARM_CRAFT', version = version + 1
                            WHERE tenant_id = ? AND status = 'PUBLISHED'
                            """)) {
                setT.setString(1, tenantA.toString());
                setT.execute();
                upd.setObject(1, tenantA);
                assertThatThrownBy(upd::executeUpdate)
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("immutable");
                conn.rollback();
            }
        }
    }

    @Test
    void populatedV063ToV064UpgradePreservesExistingThemesAndAppliesDraftConstraints() throws Exception {
        try (PostgreSQLContainer pg =
                IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW)) {
            pg.start();
            Flyway v063 = Flyway.configure()
                    .dataSource(pg.getJdbcUrl(), "migration_owner", MIGRATION_PW)
                    .locations("classpath:db/migration")
                    .target("063")
                    .validateOnMigrate(true)
                    .load();
            assertThat(v063.migrate().migrationsExecuted).isEqualTo(63);

            UUID tid = UUID.randomUUID();
            UUID themeId = UUID.randomUUID();
            try (Connection conn = DriverManager.getConnection(pg.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
                conn.setAutoCommit(false);
                try (PreparedStatement st = conn.prepareStatement("""
                        INSERT INTO public.tenants (
                            id, slug, name, status, storefront_published, provision_key, created_at, updated_at
                        ) VALUES (?, 'pre-v64', 'Pre V64 Store', 'ACTIVE', true, 'prov-pre-v64', now(), now())
                        """)) {
                    st.setObject(1, tid);
                    st.executeUpdate();
                }
                try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                        PreparedStatement st = conn.prepareStatement("""
                                INSERT INTO public.themes (
                                    id, tenant_id, preset_code, revision, status, settings,
                                    published_at, version, created_at, updated_at
                                ) VALUES (
                                    ?, ?, 'WARM_CRAFT', 1, 'PUBLISHED',
                                    ('{"brandName":"Pre V64","accentColor":"#0F4C5C","onAccentColor":"#FFFFFF",'
                                    || '"fontPreset":"INTER","layoutPreset":"SHOWCASE","navigation":[],'
                                    || '"footer":{"tagline":"Demo","showPolicyLinks":true}}')::jsonb,
                                    now(), 1, now(), now()
                                )
                                """)) {
                    setT.setString(1, tid.toString());
                    setT.execute();
                    st.setObject(1, themeId);
                    st.setObject(2, tid);
                    st.executeUpdate();
                }
                conn.commit();
            }

            Flyway v064 = Flyway.configure()
                    .dataSource(pg.getJdbcUrl(), "migration_owner", MIGRATION_PW)
                    .locations("classpath:db/migration")
                    .target("064")
                    .validateOnMigrate(true)
                    .load();
            assertThat(v064.migrate().migrationsExecuted).isEqualTo(1);

            verifyUpgradedThemeRow(pg.getJdbcUrl(), tid, themeId);
        }
    }

    private void verifyUpgradedThemeRow(String jdbcUrl, UUID tid, UUID themeId) throws SQLException {
        try (Connection conn = DriverManager.getConnection(jdbcUrl, "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement st = conn.prepareStatement("""
                            SELECT preset_code, schema_version, settings->>'accentColor'
                            FROM public.themes WHERE tenant_id = ? AND id = ?
                            """)) {
                setT.setString(1, tid.toString());
                setT.execute();
                st.setObject(1, tid);
                st.setObject(2, themeId);
                try (ResultSet rs = st.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).isEqualTo("WARM_CRAFT");
                    assertThat(rs.getInt(2)).isEqualTo(1);
                    assertThat(rs.getString(3)).isEqualTo("#0F4C5C");
                }
            }
            conn.commit();
        }
    }

    private String validDraftPayload(
            String accent, String onAccent, String fontPreset, String layoutPreset, UUID logoMediaId) {
        String logoPart = logoMediaId == null ? "" : ",\"logoMediaId\":\"" + logoMediaId + "\"";
        return """
                {
                  "presetCode": "WARM_CRAFT",
                  "settings": {
                    "brandName": "Atelier Demo",
                    "accentColor": "%s",
                    "onAccentColor": "%s",
                    "fontPreset": "%s",
                    "layoutPreset": "%s",
                    "navigation": [{"label": "Shop", "href": "/products"}],
                    "footer": {"tagline": "Refined essentials.", "showPolicyLinks": true}%s
                  }
                }
                """.formatted(accent, onAccent, fontPreset, layoutPreset, logoPart);
    }

    private com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult provisionTenantResult(
            String slug, String displayName, String ownerEmail, boolean published) {
        var result = tenantProvisioningService.provisionTenant(new ProvisionTenantCommand(
                "prov-th-" + slug, slug, displayName, "Asia/Kolkata", ownerEmail, displayName, "Brand tagline"));
        if (published) {
            tenantProvisioningService.publishStorefront(result.tenantId(), "platform:test");
        }
        return result;
    }

    private UUID provisionTenant(String slug, String displayName, String ownerEmail, boolean published) {
        return provisionTenantResult(slug, displayName, ownerEmail, published).tenantId();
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

    private UUID seedPublishedImage(UUID tenantId, String skuSuffix) throws Exception {
        UUID productId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                setT.setString(1, tenantId.toString());
                setT.execute();
            }
            try (PreparedStatement st = conn.prepareStatement("""
                    INSERT INTO public.products (
                        id, tenant_id, slug, title, description, status, tax_class, hsn_code,
                        country_of_origin, published_at, version, created_at, updated_at
                    ) VALUES (
                        ?, ?, ?, 'Media Host Product', 'Desc', 'PUBLISHED',
                        'STANDARD', '6109', 'IN', now(), 1, now(), now()
                    )
                    """)) {
                st.setObject(1, productId);
                st.setObject(2, tenantId);
                st.setString(3, "media-" + skuSuffix.toLowerCase(java.util.Locale.ROOT));
                st.executeUpdate();
            }
            try (PreparedStatement st = conn.prepareStatement("""
                    INSERT INTO public.product_images (
                        id, tenant_id, product_id, upload_id, object_key, quarantine_key, alt_text,
                        sort_order, status, active, expected_content_type, expected_size_bytes,
                        upload_expires_at, verified_content_type, verified_size_bytes, checksum,
                        derivative_width, derivative_height, version, created_at, updated_at
                    ) VALUES (
                        ?, ?, ?, ?, ?, ?, 'Brand logo asset',
                        0, 'PUBLISHED', true, 'image/png', 12000,
                        now() + interval '1 hour', 'image/png', 10000, repeat('a', 64),
                        640, 800, 1, now(), now()
                    )
                    """)) {
                st.setObject(1, mediaId);
                st.setObject(2, tenantId);
                st.setObject(3, productId);
                st.setObject(4, UUID.randomUUID());
                st.setString(5, "media/" + tenantId + "/" + productId + "/" + mediaId + "/main.png");
                st.setString(6, "quarantine/" + tenantId + "/" + mediaId + "/orig.png");
                st.executeUpdate();
            }
            conn.commit();
        }
        return mediaId;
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
