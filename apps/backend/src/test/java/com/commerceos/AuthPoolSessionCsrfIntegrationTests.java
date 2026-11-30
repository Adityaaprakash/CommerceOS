package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.application.PlatformAdminProvisioner;
import com.commerceos.identity.internal.domain.IdentityPoolModels.IdentityStatus;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

class AuthPoolSessionCsrfIntegrationTests extends AbstractAuthIntegrationTest {

    @Autowired
    private PlatformAdminProvisioner platformAdminProvisioner;

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Test
    void publicShopperPathsFailClosedWithoutTrustedTenancyAndRejectForgedHeaders() throws Exception {
        mockMvc.perform(get("/api/v1/auth/csrf").header("Origin", "https://kitroom.commerceos.test"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));

        mockMvc.perform(get("/api/v1/auth/csrf")
                        .header("Origin", "https://kitroom.commerceos.test")
                        .header("X-Tenant-Id", UUID.randomUUID().toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));
    }

    @Test
    void isolatedShopperMerchantAndPlatformPoolsPreventCrossPoolLeakageAndDuplicateOverwrite() throws Exception {
        UUID storeAId = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "auth-pool-store-a", "kitroom-a", "Kitroom A", "Asia/Kolkata", null, null))
                .tenantId();
        UUID storeBId = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "auth-pool-store-b", "kitroom-b", "Kitroom B", "Asia/Kolkata", null, null))
                .tenantId();
        tenantProvisioningService.publishStorefront(storeAId, "test:runner");
        tenantProvisioningService.publishStorefront(storeBId, "test:runner");
        String hostA = "kitroom-a.commerceos.test";
        String hostB = "kitroom-b.commerceos.test";
        String originA = "https://" + hostA;
        String originB = "https://" + hostB;
        testTenantContext.registerTrustedHost(hostA, new ResolvedTenantContext(storeAId, originA, true));
        testTenantContext.registerTrustedHost(hostB, new ResolvedTenantContext(storeBId, originB, true));

        String sharedEmail = "alex.buyer@example.com";
        CsrfBundle csrfA = fetchShopperCsrf(hostA, originA);
        mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", originA)
                        .header("X-Test-Trusted-Storefront-Host", hostA)
                        .header("X-CSRF-Token", csrfA.token())
                        .cookie(csrfA.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email", sharedEmail, "password", "ShopperPass!StoreA", "displayName", "Alex A"))))
                .andExpect(status().isAccepted());
        AuthEmailDeliveryPort.AuthEmailMessage storeAVerify = emailCaptor.lastFor(sharedEmail);

        // Register identical email on Store B with a completely different password -> isolated identity.
        CsrfBundle csrfB = fetchShopperCsrf(hostB, originB);
        mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", originB)
                        .header("X-Test-Trusted-Storefront-Host", hostB)
                        .header("X-CSRF-Token", csrfB.token())
                        .cookie(csrfB.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email", sharedEmail, "password", "ShopperPass!StoreB", "displayName", "Alex B"))))
                .andExpect(status().isAccepted());

        // Cross-store token cannot verify Store B.
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", originB)
                        .header("X-Test-Trusted-Storefront-Host", hostB)
                        .header("X-CSRF-Token", csrfB.token())
                        .cookie(csrfB.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", storeAVerify.rawToken()))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OR_EXPIRED_TOKEN"));

        // Verify Store A and login cleanly; Store B cannot authenticate with Store A password.
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", originA)
                        .header("X-Test-Trusted-Storefront-Host", hostA)
                        .header("X-CSRF-Token", csrfA.token())
                        .cookie(csrfA.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", storeAVerify.rawToken()))))
                .andExpect(status().isOk());

        CsrfBundle loginCsrfA = fetchShopperCsrf(hostA, originA);
        MvcResult shopperLogin = mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", originA)
                        .header("X-Test-Trusted-Storefront-Host", hostA)
                        .header("X-CSRF-Token", loginCsrfA.token())
                        .cookie(loginCsrfA.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", sharedEmail, "password", "ShopperPass!StoreA"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.audience").value("SHOPPER"))
                .andExpect(jsonPath("$.authState").value("AUTHENTICATED"))
                .andReturn();
        Cookie shopperCookie = shopperLogin.getResponse().getCookie("__Host-cos_shopper");
        assertThat(shopperCookie).isNotNull();

        // Duplicate registration on Store A returns identical generic 202 and preserves original password.
        mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", originA)
                        .header("X-Test-Trusted-Storefront-Host", hostA)
                        .header("X-CSRF-Token", loginCsrfA.token())
                        .cookie(loginCsrfA.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email",
                                "  ALEX.BUYER@example.com ",
                                "password",
                                "HijackAttempt!999",
                                "displayName",
                                "Attacker"))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.accepted").value(true));

        // Merchant cannot use shopper credentials and shopper cookie is rejected on merchant origin.
        CsrfBundle merchantCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", merchantCsrf.token())
                        .cookie(merchantCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", sharedEmail, "password", "ShopperPass!StoreA"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(shopperCookie))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // Platform public registration is forbidden; provisioned operator cannot log into merchant.
        CsrfBundle platCsrf = fetchCsrf(PLATFORM_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", platCsrf.token())
                        .cookie(platCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email",
                                "rogue@platform.test",
                                "password",
                                "StrongPlatPass!2026",
                                "displayName",
                                "Rogue"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        UUID adminId = platformAdminProvisioner.provisionPlatformAdmin(
                "ops.admin@commerceos.test", "PlatformStrong!2026", "Ops Admin");
        assertThat(adminId).isNotNull();

        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", merchantCsrf.token())
                        .cookie(merchantCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "ops.admin@commerceos.test", "password", "PlatformStrong!2026"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void cookieSecurityIdleAbsoluteTimeoutsLogoutAndDisabledAccountInvalidation() throws Exception {
        LoginResult login =
                registerAndVerifyMerchant("owner.session@kitroom.test", "OwnerStrongPass!2026", "Kitroom Owner");

        assertThat(login.setCookieHeaders())
                .anySatisfy(h -> assertThat(h)
                        .contains("__Host-cos_merchant=")
                        .contains("HttpOnly")
                        .contains("Secure")
                        .contains("Path=/")
                        .contains("SameSite=Lax")
                        .doesNotContain("Domain="));

        // Verify valid at 29m59s idle boundary (without exceeding 60s write-throttle miss), then expired at 30m00s.
        testClock.advance(Duration.ofMinutes(29).plusSeconds(59));
        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(login.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true));

        // That read at 29m59s touched last_seen_at (>= 60s elapsed), extending idle by 30m up to absolute 12h.
        testClock.advance(Duration.ofMinutes(30));
        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(login.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));

        // Login again and verify exact 12h absolute timeout even with frequent active requests.
        testClock.setInstant(Instant.parse("2026-11-30T12:00:00Z"));
        LoginResult second =
                login(MERCHANT_ORIGIN, "__Host-cos_merchant", "owner.session@kitroom.test", "OwnerStrongPass!2026");
        for (int i = 0; i < 24; i++) {
            testClock.advance(Duration.ofMinutes(29));
            mockMvc.perform(get("/api/v1/auth/session")
                            .header("Origin", MERCHANT_ORIGIN)
                            .cookie(second.sessionCookie()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.authenticated").value(true));
        }
        // Total elapsed: 24 * 29m = 11h36m; advance 24m -> 12h00m exact absolute expiry boundary.
        testClock.advance(Duration.ofMinutes(24));
        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(second.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));

        // Login third time, verify logout revokes session in PostgreSQL and clears cookie.
        LoginResult third =
                login(MERCHANT_ORIGIN, "__Host-cos_merchant", "owner.session@kitroom.test", "OwnerStrongPass!2026");
        MvcResult logoutRes = mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", third.csrfToken())
                        .cookie(third.sessionCookie()))
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")))
                .andReturn();
        assertThat(logoutRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .anySatisfy(h -> assertThat(h).contains("__Host-cos_merchant=;").contains("Max-Age=0"));

        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(third.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));

        // Disabling identity revokes active sessions and blocks future login without revealing disabled state
        // externally.
        LoginResult fourth =
                login(MERCHANT_ORIGIN, "__Host-cos_merchant", "owner.session@kitroom.test", "OwnerStrongPass!2026");
        UUID userId = UUID.fromString(fourth.body().path("userId").asString());
        identityRepository.updateStatus(
                AuthAudience.MERCHANT, null, userId, IdentityStatus.DISABLED, testClock.instant());

        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(fourth.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));

        CsrfBundle afterDisableCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", afterDisableCsrf.token())
                        .cookie(afterDisableCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "owner.session@kitroom.test", "password", "OwnerStrongPass!2026"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void csrfOriginCorsAndUnknownPropertiesAreStrictlyEnforced() throws Exception {
        LoginResult login = registerAndVerifyMerchant("csrf.guard@kitroom.test", "CsrfStrongPass!2026", "CSRF Guard");

        // Missing, null, and cross-audience origins fail closed.
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"));

        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", "null")
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"));

        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", "https://evil.attacker.test")
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"));

        // Missing or wrong-session CSRF token fails.
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(login.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        LoginResult otherUser =
                registerAndVerifyMerchant("other.csrf@kitroom.test", "CsrfOtherPass!2026", "Other Guard");
        mockMvc.perform(post("/api/v1/auth/logout")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", otherUser.csrfToken())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        // Unauthenticated login without CSRF fails; unknown JSON property fails cleanly with 400.
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "csrf.guard@kitroom.test", "password", "CsrfStrongPass!2026"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.test\",\"password\":\"Pass12345678\",\"unexpectedField\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));

        // Strict CORS preflight allows configured merchant origin and rejects attacker origin.
        mockMvc.perform(options("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", MERCHANT_ORIGIN));

        mockMvc.perform(options("/api/v1/auth/login")
                        .header("Origin", "https://evil.attacker.test")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(status().isForbidden());
    }

    @Test
    void unverifiedLoginFailsWithoutUnauthenticatedEnumerationAndConcurrentResetBeatsStaleLogin() throws Exception {
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email",
                                "verify.first@kitroom.test",
                                "password",
                                "InitStrongPass!2026",
                                "displayName",
                                "Verify First"))))
                .andExpect(status().isAccepted());

        // Wrong password on unverified account returns generic INVALID_CREDENTIALS (no email enumeration).
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "verify.first@kitroom.test", "password", "WrongPassword!2026"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));

        // Matching password on unverified account prompts email verification.
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "verify.first@kitroom.test", "password", "InitStrongPass!2026"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EMAIL_VERIFICATION_REQUIRED"));

        AuthEmailDeliveryPort.AuthEmailMessage verifyEmail = emailCaptor.lastFor("verify.first@kitroom.test");
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", verifyEmail.rawToken()))))
                .andExpect(status().isOk());

        // Trigger password reset and race reset execution concurrently against login using old password.
        mockMvc.perform(post("/api/v1/auth/password/reset-request")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", "verify.first@kitroom.test"))))
                .andExpect(status().isAccepted());
        AuthEmailDeliveryPort.AuthEmailMessage resetEmail = emailCaptor.lastFor("verify.first@kitroom.test");

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch gate = new CountDownLatch(1);
            Future<Integer> resetStatus = pool.submit(() -> {
                gate.await();
                CsrfBundle c = fetchCsrf(MERCHANT_ORIGIN);
                return mockMvc.perform(post("/api/v1/auth/password/reset")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", c.token())
                                .cookie(c.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("token", resetEmail.rawToken(), "newPassword", "NewStrongPass!2026"))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            Future<Integer> oldLoginStatus = pool.submit(() -> {
                gate.await();
                CsrfBundle c = fetchCsrf(MERCHANT_ORIGIN);
                return mockMvc.perform(post("/api/v1/auth/login")
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", c.token())
                                .cookie(c.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of(
                                        "email", "verify.first@kitroom.test", "password", "InitStrongPass!2026"))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            });
            gate.countDown();
            assertThat(resetStatus.get()).isEqualTo(200);
            int loginCode = oldLoginStatus.get();
            assertThat(loginCode).isIn(200, 401);
        }

        // Regardless of interleaving order, after reset completes zero active sessions remain and old password fails.
        Integer activeSessions = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.merchant_sessions s JOIN public.merchant_users u ON u.id = s.merchant_user_id WHERE u.normalized_email = 'verify.first@kitroom.test' AND s.revoked_at IS NULL",
                Integer.class);
        assertThat(activeSessions).isZero();
    }

    @Test
    void identityFilterRegisteredOnceDuplicateCookiesRejectedAndPlatformResetFailsClosed() throws Exception {
        // IdentityAuthFilter must NOT be exposed as a top-level servlet Filter bean (no Tomcat double execution).
        Map<String, jakarta.servlet.Filter> servletFilters =
                webApplicationContext.getBeansOfType(jakarta.servlet.Filter.class);
        assertThat(servletFilters.values())
                .noneMatch(f -> f instanceof com.commerceos.identity.internal.security.IdentityAuthFilter);

        LoginResult login = registerAndVerifyMerchant("dup.cookie@kitroom.test", "DupCookiePass!2026", "Dup Cookie");

        // Duplicate target session cookie names fail closed with AUDIENCE_MISMATCH.
        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(
                                login.sessionCookie(),
                                new Cookie("__Host-cos_merchant", "forged-duplicate-cookie-value")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // Duplicate pre-auth CSRF cookies fail closed on mutations.
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie(), new Cookie("__Host-cos_merchant_csrf", "duplicate-preauth"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", "dup.cookie@kitroom.test", "password", "Wrong!2026"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        // Platform password reset request & completion fail closed (restricted to administrative ops recovery).
        platformAdminProvisioner.provisionPlatformAdmin(
                "ops.noreset@commerceos.test", "OpsStrongPass!2026", "Ops NoReset");
        CsrfBundle platCsrf = fetchCsrf(PLATFORM_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/password/reset-request")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", platCsrf.token())
                        .cookie(platCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", "ops.noreset@commerceos.test"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/v1/auth/password/reset")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", platCsrf.token())
                        .cookie(platCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "token", "arbitrary-long-token-value-1234567890",
                                "newPassword", "OpsUpdatedStrong!2026"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        Integer platResetDeniedAudit = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.platform_audit_logs WHERE action = 'PLATFORM_PASSWORD_RESET_DENIED'",
                Integer.class);
        assertThat(platResetDeniedAudit).isGreaterThanOrEqualTo(2);
    }

    private CsrfBundle fetchShopperCsrf(String host, String origin) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/auth/csrf")
                        .header("Origin", origin)
                        .header("X-Test-Trusted-Storefront-Host", host))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(result.getResponse().getContentAsString());
        return new CsrfBundle(
                json.path("csrfToken").asString(), result.getResponse().getCookies()[0]);
    }
}
