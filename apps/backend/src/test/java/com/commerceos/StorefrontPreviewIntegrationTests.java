package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.storefront.application.StorefrontPreviewDtos.PreviewTarget;
import com.commerceos.storefront.application.StorefrontPreviewService;
import com.commerceos.storefront.application.StorefrontPreviewTokenService;
import com.commerceos.storefront.application.StorefrontPreviewTokenService.PreviewTokenClaims;
import com.commerceos.storefront.domain.ThemeStatus;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL security, isolation, expiry, wrong-purpose, draft-supersession, and
 * unpublished-store preview verification for Phase 10B.4.
 */
class StorefrontPreviewIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String ISSUE_PATH = "/api/v1/merchant/storefront/preview-tokens";
    private static final String RESOLVE_PATH = StorefrontPreviewService.RESOLVE_URI_PATH;
    private static final String THEME_DRAFT_PATH = "/api/v1/merchant/storefront/theme/draft";
    private static final String PAGES_PATH = "/api/v1/merchant/storefront/pages";
    private static final String PASSWORD = "PreviewOwnerPass#2026";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Autowired
    private StorefrontPreviewTokenService previewTokenService;

    @Test
    void enforcesSignedPreviewIssuanceVerificationIsolationSupersessionAndUnpublishedPolicy() throws Exception {
        String s = uniqueSuffix();
        String ownerEmail = "pv-own-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(ownerEmail, PASSWORD, "Preview Owner"));
        var resA = provisionTenantResult("pva-" + s, "Preview Store A", ownerEmail, false);
        var resB = provisionTenantResult("pvb-" + s, "Preview Store B", ownerEmail, true);
        UUID tenantA = resA.tenantId();
        String hostA = resA.primaryHost();
        String hostB = resB.primaryHost();
        addMembership(tenantA, ownerEmail, SystemRole.OWNER);
        addMembership(resB.tenantId(), ownerEmail, SystemRole.OWNER);

        String catEmail = "pv-cat-" + s + "@brand.test";
        LoginResult catUser = enrollMfa(registerAndVerifyMerchant(catEmail, PASSWORD, "Catalog Staff"));
        addMembership(tenantA, catEmail, SystemRole.CATALOG);

        // Save theme draft + new custom page draft on UNPUBLISHED tenant A
        mockMvc.perform(put(THEME_DRAFT_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"0\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(themePayload("Preview Brand A", "#1E3A8A")))
                .andExpect(status().isCreated());

        String draftSlug = "lookbook-" + s;
        mockMvc.perform(post(PAGES_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "slug": "%s",
                                  "title": "Draft Lookbook A",
                                  "seo": {"title": "Lookbook A", "description": "Private draft"},
                                  "bodyText": "Private preview prose; safe punctuation.",
                                  "sections": [{"type": "HERO", "props": {"heading": "Draft Lookbook Hero"}}]
                                }
                                """.formatted(draftSlug)))
                .andExpect(status().isCreated());

        // 10B4-02: Unauthorized CATALOG user cannot issue preview token
        mockMvc.perform(post(ISSUE_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", catUser.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(catUser.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"THEME\"}"))
                .andExpect(status().isForbidden());

        // 10B4-01: Authorized OWNER obtains signed preview token for draft theme + page
        MvcResult issuedRes = mockMvc.perform(post(ISSUE_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"PAGE\",\"pageSlug\":\"" + draftSlug + "\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(jsonPath("$.themeKind").value("DRAFT"))
                .andExpect(jsonPath("$.pageKind").value("DRAFT"))
                .andExpect(jsonPath("$.replayPolicy").value("MULTI_READ_READONLY"))
                .andReturn();
        JsonNode issued = jsonMapper.readTree(issuedRes.getResponse().getContentAsString());
        String token = issued.path("token").asString();
        String themeRevisionId = issued.path("themeRevisionId").asString();

        // 10B4-03, 09, 10, 12, 13, 17: Valid token resolves unpublished tenant draft with no-store & noindex
        MvcResult resolved = performResolve(hostA, token);
        assertThat(resolved.getResponse().getStatus()).isEqualTo(200);
        assertThat(resolved.getResponse().getHeader("Cache-Control"))
                .contains("no-store")
                .contains("private");
        assertThat(resolved.getResponse().getHeader("X-Robots-Tag")).isEqualTo("noindex, nofollow");
        assertThat(resolved.getResponse().getHeader("Referrer-Policy")).isEqualTo("no-referrer");
        JsonNode snap = jsonMapper.readTree(resolved.getResponse().getContentAsString());
        assertThat(snap.at("/storefrontPublished").asBoolean()).isFalse();
        assertThat(snap.at("/config/theme/settings/brandName").asString()).isEqualTo("Preview Brand A");
        assertThat(snap.at("/config/theme/settings/accentColor").asString()).isEqualTo("#1E3A8A");
        assertThat(snap.at("/targetPage/title").asString()).isEqualTo("Draft Lookbook A");

        // Multi-read semantics: valid token works again within TTL
        assertThat(performResolve(hostA, token).getResponse().getStatus()).isEqualTo(200);

        // Tenant A remains unpublished on normal public route
        long ts = testClock.instant().getEpochSecond();
        String cfgSig = InternalHostSignatureVerifier.signHex(
                INTERNAL_HMAC_KEY_B64, "GET", "/api/v1/storefront/config", ts, hostA);
        mockMvc.perform(get("/api/v1/storefront/config")
                        .header("Host", hostA)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, hostA)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts))
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, cfgSig))
                .andExpect(status().isForbidden());

        verifyRejectionsAndSupersession(owner, tenantA, hostA, hostB, token, themeRevisionId, draftSlug);
    }

    private void verifyRejectionsAndSupersession(
            LoginResult owner,
            UUID tenantA,
            String hostA,
            String hostB,
            String token,
            String themeRevisionId,
            String draftSlug)
            throws Exception {
        // 10B4-04: Tampered signature rejected
        String tampered = token.substring(0, token.length() - 2) + (token.endsWith("AA") ? "BB" : "AA");
        assertThat(performResolve(hostA, tampered).getResponse().getStatus()).isEqualTo(401);

        // 10B4-06: Wrong-purpose signature (raw host signature) rejected
        long ts = testClock.instant().getEpochSecond();
        String hostSig = InternalHostSignatureVerifier.signHex(INTERNAL_HMAC_KEY_B64, "POST", RESOLVE_PATH, ts, hostA);
        assertThat(performResolve(hostA, hostSig).getResponse().getStatus()).isEqualTo(401);

        // 10B4-07: Cross-tenant replay rejected 403
        assertThat(performResolve(hostB, token).getResponse().getStatus()).isEqualTo(403);

        // Client X-Tenant-Id spoofing rejected 403
        String sig = InternalHostSignatureVerifier.signHex(INTERNAL_HMAC_KEY_B64, "POST", RESOLVE_PATH, ts, hostA);
        mockMvc.perform(post(RESOLVE_PATH)
                        .header("X-Tenant-Id", tenantA.toString())
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, hostA)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts))
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig)
                        .header(StorefrontPreviewService.HEADER_PREVIEW_TOKEN, token))
                .andExpect(status().isForbidden());

        // 10B4-16: Preview token cannot authorize merchant APIs
        mockMvc.perform(get("/api/v1/merchant/storefront/theme")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .header(StorefrontPreviewService.HEADER_PREVIEW_TOKEN, token)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());

        // 10B4-05: Expired token rejected 401
        String expiredToken = previewTokenService.sign(new PreviewTokenClaims(
                StorefrontPreviewTokenService.PURPOSE,
                UUID.randomUUID(),
                tenantA,
                hostA,
                PreviewTarget.THEME,
                UUID.fromString(themeRevisionId),
                1L,
                ThemeStatus.DRAFT,
                null,
                null,
                null,
                testClock.instant().minus(Duration.ofMinutes(20)).getEpochSecond(),
                testClock.instant().minus(Duration.ofMinutes(5)).getEpochSecond()));
        assertThat(performResolve(hostA, expiredToken).getResponse().getStatus())
                .isEqualTo(401);

        // 10B4-18: Updating the draft theme supersedes old preview token deterministically (409)
        mockMvc.perform(put(THEME_DRAFT_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(themePayload("Preview Brand A v2", "#0F4C5C")))
                .andExpect(status().isOk());
        MvcResult superseded = performResolve(hostA, token);
        assertThat(superseded.getResponse().getStatus()).isEqualTo(409);

        // Draft page lookup with wrong revision UUID rejected 409
        String badRevToken = previewTokenService.sign(new PreviewTokenClaims(
                StorefrontPreviewTokenService.PURPOSE,
                UUID.randomUUID(),
                tenantA,
                hostA,
                PreviewTarget.PAGE,
                UUID.fromString(themeRevisionId),
                2L,
                ThemeStatus.DRAFT,
                draftSlug,
                UUID.randomUUID(),
                com.commerceos.storefront.domain.PageStatus.DRAFT,
                testClock.instant().getEpochSecond(),
                testClock.instant().plus(Duration.ofMinutes(10)).getEpochSecond()));
        assertThat(performResolve(hostA, badRevToken).getResponse().getStatus()).isEqualTo(409);
    }

    private MvcResult performResolve(String host, String previewToken) throws Exception {
        long ts = testClock.instant().getEpochSecond();
        String sig = InternalHostSignatureVerifier.signHex(INTERNAL_HMAC_KEY_B64, "POST", RESOLVE_PATH, ts, host);
        return mockMvc.perform(post(RESOLVE_PATH)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, host)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts))
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig)
                        .header(StorefrontPreviewService.HEADER_PREVIEW_TOKEN, previewToken))
                .andReturn();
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
                    "footer": {"tagline": "Preview tagline", "showPolicyLinks": true}
                  }
                }
                """.formatted(brandName, accent);
    }

    private com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult provisionTenantResult(
            String slug, String displayName, String ownerEmail, boolean published) {
        var result = tenantProvisioningService.provisionTenant(new ProvisionTenantCommand(
                "prov-pv-" + slug, slug, displayName, "Asia/Kolkata", ownerEmail, displayName, "Brand tagline"));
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
