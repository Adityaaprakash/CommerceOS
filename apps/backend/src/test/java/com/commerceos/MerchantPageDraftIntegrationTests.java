package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL integration, security, delete-free section sync, concurrency,
 * and public-storefront isolation verification for Phase 10B.3.
 */
class MerchantPageDraftIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String PAGES_PATH = "/api/v1/merchant/storefront/pages";
    private static final String PASSWORD = "PageOwnerPass#2026";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Test
    void enforcesPageDraftCrudValidationRbacConcurrencyAndPublicIsolation() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "pg-own-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "Page Owner"));
        var resA = provisionTenantResult("pga-" + s, "Page Store A", ownerEmail, true);
        UUID tenantA = resA.tenantId();
        String hostA = resA.primaryHost();
        UUID tenantB = provisionTenantResult("pgb-" + s, "Page Store B", ownerEmail, true)
                .tenantId();
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(tenantB, ownerEmail, SystemRole.OWNER);

        String catEmail = "pg-cat-" + s + "@brand.test";
        LoginResult catUser = enrollMfa(registerAndVerifyMerchant(catEmail, PASSWORD, "Catalog Staff"));
        addMembership(tenantA, catEmail, SystemRole.CATALOG);

        String mgrEmail = "pg-mgr-" + s + "@brand.test";
        LoginResult mgrNoExtra = enrollMfa(registerAndVerifyMerchant(mgrEmail, PASSWORD, "Plain Manager"));
        addMembership(tenantA, mgrEmail, SystemRole.MANAGER);

        // Fresh tenant lists published home page with locked slug and no active draft
        mockMvc.perform(get(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].slug").value("home"))
                .andExpect(jsonPath("$.items[0].slugLocked").value(true))
                .andExpect(jsonPath("$.items[0].hasPublished").value(true))
                .andExpect(jsonPath("$.items[0].hasDraft").value(false));

        verifyValidationAndRbac(tenantA, owner, catUser, mgrNoExtra);
        verifyDraftLifecycleConcurrencyAndIsolation(tenantA, tenantB, hostA, owner, s);
    }

    private void verifyValidationAndRbac(UUID tenantA, LoginResult owner, LoginResult catUser, LoginResult mgrNoExtra)
            throws Exception {
        // Reserved slugs rejected 422 on create
        for (String reserved : List.of("home", "cart", "checkout", "products", "api")) {
            mockMvc.perform(post(PAGES_PATH)
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", owner.csrfToken())
                            .header("X-Tenant-Id", tenantA.toString())
                            .cookie(owner.sessionCookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createPayload(reserved, "Reserved", "Body", "[]")))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }

        // Script/HTML, unsafe URI, and unknown section props rejected 422
        mockMvc.perform(post(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload("bad-html", "Bad", "<script>alert(1)</script>", "[]")))
                .andExpect(status().isUnprocessableContent());

        String unsafeHref = "[{\"type\":\"ANNOUNCEMENT\",\"props\":{\"text\":\"Sale\",\"href\":\"javascript:x\"}}]";
        mockMvc.perform(post(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload("bad-uri", "Bad", "Safe body", unsafeHref)))
                .andExpect(status().isUnprocessableContent());

        String unknownProp = "[{\"type\":\"HERO\",\"props\":{\"heading\":\"Hi\",\"imageUrl\":\"https://evil/x.svg\"}}]";
        mockMvc.perform(post(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload("bad-prop", "Bad", "Safe body", unknownProp)))
                .andExpect(status().isUnprocessableContent());

        // Unsupported section type rejected 400
        String badType = "[{\"type\":\"RAW_HTML\",\"props\":{\"html\":\"<b>x</b>\"}}]";
        mockMvc.perform(post(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload("bad-type", "Bad", "Safe body", badType)))
                .andExpect(status().isBadRequest());

        // Unauthorized roles rejected 403
        mockMvc.perform(get(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(catUser.sessionCookie()))
                .andExpect(status().isForbidden());
        mockMvc.perform(post(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", mgrNoExtra.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(mgrNoExtra.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload("mgr-try", "Blocked", "Safe body", "[]")))
                .andExpect(status().isForbidden());
    }

    private void verifyDraftLifecycleConcurrencyAndIsolation(
            UUID tenantA, UUID tenantB, String hostA, LoginResult owner, String s) throws Exception {
        String customSlug = "about-craft-" + s;
        String sectionsTwo = "[{\"type\":\"HERO\",\"props\":{\"heading\":\"Craft\",\"ctaHref\":\"/collections\"}},"
                + "{\"type\":\"ANNOUNCEMENT\",\"props\":{\"text\":\"Free shipping\",\"href\":\"/products\"}}]";

        // Create custom draft page
        mockMvc.perform(post(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload(customSlug, "About Our Craft", "Plain text story.", sectionsTwo)))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.sections.length()").value(2));

        // Duplicate slug rejected 409
        mockMvc.perform(post(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload(customSlug, "Duplicate", "Dup body.", "[]")))
                .andExpect(status().isConflict());

        // Cross-tenant isolation: tenant B cannot read tenant A's draft page
        mockMvc.perform(get(PAGES_PATH + "/" + customSlug)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantB.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isNotFound());

        // Concurrent duplicate-slug creation race yields exactly one 201 and one 409
        String raceSlug = "race-slug-" + s;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Integer> createStatuses = runPair(pool, () -> postStatus(tenantA, owner, raceSlug, "Race Page"));
            assertThat(createStatuses).containsExactlyInAnyOrder(201, 409);

            // Overlay draft on existing published 'home' page, then shrink/reorder sections without DELETE
            String homeDraftOne = "[{\"type\":\"ANNOUNCEMENT\",\"props\":{\"text\":\"Draft banner\"}},"
                    + "{\"type\":\"HERO\",\"props\":{\"heading\":\"Draft Hero\"}}]";
            mockMvc.perform(put(PAGES_PATH + "/home/draft")
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", owner.csrfToken())
                            .header("X-Tenant-Id", tenantA.toString())
                            .header("If-Match", "\"0\"")
                            .cookie(owner.sessionCookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(savePayload("Home Draft v1", "Draft body v1", homeDraftOne)))
                    .andExpect(status().isCreated())
                    .andExpect(header().string("ETag", "\"1\""))
                    .andExpect(jsonPath("$.sections.length()").value(2));

            // Update shrinking 2 -> 1 section archives old draft row and creates version 2
            String homeDraftTwo = "[{\"type\":\"HERO\",\"props\":{\"heading\":\"Only Hero\"}}]";
            mockMvc.perform(put(PAGES_PATH + "/home/draft")
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", owner.csrfToken())
                            .header("X-Tenant-Id", tenantA.toString())
                            .header("If-Match", "\"1\"")
                            .cookie(owner.sessionCookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(savePayload("Home Draft v2", "Draft body v2", homeDraftTwo)))
                    .andExpect(status().isOk())
                    .andExpect(header().string("ETag", "\"2\""))
                    .andExpect(jsonPath("$.sections.length()").value(1))
                    .andExpect(jsonPath("$.sections[0].type").value("HERO"));

            // Stale If-Match rejected 412; concurrent If-Match="2" race yields one 200 and one 412
            mockMvc.perform(put(PAGES_PATH + "/home/draft")
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", owner.csrfToken())
                            .header("X-Tenant-Id", tenantA.toString())
                            .header("If-Match", "\"1\"")
                            .cookie(owner.sessionCookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(savePayload("Stale", "Stale", homeDraftTwo)))
                    .andExpect(status().isPreconditionFailed());

            List<Integer> updateStatuses =
                    runPair(pool, () -> putHomeDraftStatus(tenantA, owner, "2", "Concurrent Home"));
            assertThat(updateStatuses).containsExactlyInAnyOrder(200, 412);
        } finally {
            pool.shutdownNow();
        }

        // Public storefront endpoints exclude drafts completely
        testTenantContext.registerTrustedHost(hostA, new ResolvedTenantContext(tenantA, "https://" + hostA, true));
        verifyPublicGet(hostA, "/api/v1/storefront/pages/" + customSlug, 404);
        MvcResult pubHome = verifyPublicGet(hostA, "/api/v1/storefront/pages/home", 200);
        assertThat(pubHome.getResponse().getContentAsString())
                .doesNotContain("Home Draft")
                .doesNotContain("Concurrent Home")
                .doesNotContain("Draft banner");
        MvcResult pubCfg = verifyPublicGet(hostA, "/api/v1/storefront/config", 200);
        assertThat(pubCfg.getResponse().getContentAsString())
                .doesNotContain(customSlug)
                .doesNotContain(raceSlug);
    }

    private int postStatus(UUID tenantA, LoginResult owner, String slug, String title) throws Exception {
        return mockMvc.perform(post(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload(slug, title, "Race body.", "[]")))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private int putHomeDraftStatus(UUID tenantA, LoginResult owner, String version, String title) throws Exception {
        return mockMvc.perform(put(PAGES_PATH + "/home/draft")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"" + version + "\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(savePayload(title, "Body", "[]")))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private List<Integer> runPair(ExecutorService pool, ThrowingIntSupplier task) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Integer> f1 = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            return task.get();
        });
        Future<Integer> f2 = pool.submit(() -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            return task.get();
        });
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        return List.of(f1.get(10, TimeUnit.SECONDS), f2.get(10, TimeUnit.SECONDS));
    }

    private MvcResult verifyPublicGet(String host, String path, int expectedStatus) throws Exception {
        long ts = testClock.instant().getEpochSecond();
        String sig = InternalHostSignatureVerifier.signHex(INTERNAL_HMAC_KEY_B64, "GET", path, ts, host);
        MvcResult res = mockMvc.perform(get(path)
                        .header("Host", host)
                        .header("X-Test-Trusted-Storefront-Host", host)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, host)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts))
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(expectedStatus);
        return res;
    }

    @FunctionalInterface
    private interface ThrowingIntSupplier {
        int get() throws Exception;
    }

    private String createPayload(String slug, String title, String body, String sectionsJson) {
        return """
                {
                  "slug": "%s",
                  "title": "%s",
                  "seo": {"title": "%s SEO", "description": "Safe page description."},
                  "bodyText": "%s",
                  "sections": %s
                }
                """.formatted(slug, title, title, body, sectionsJson);
    }

    private String savePayload(String title, String body, String sectionsJson) {
        return """
                {
                  "title": "%s",
                  "seo": {"title": "%s SEO", "description": "Safe page description."},
                  "bodyText": "%s",
                  "sections": %s
                }
                """.formatted(title, title, body, sectionsJson);
    }

    private com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult provisionTenantResult(
            String slug, String displayName, String ownerEmail, boolean published) {
        var result = tenantProvisioningService.provisionTenant(new ProvisionTenantCommand(
                "prov-pg-" + slug, slug, displayName, "Asia/Kolkata", ownerEmail, displayName, "Brand tagline"));
        if (published) {
            tenantProvisioningService.publishStorefront(result.tenantId(), "platform:test");
        }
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
