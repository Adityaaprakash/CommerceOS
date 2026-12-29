package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.application.MerchantSignupIdentityService;
import com.commerceos.identity.internal.audit.IdentityAuditHelper;
import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort.AuthEmailMessage;
import com.commerceos.identity.internal.ratelimit.RedisAuthRateLimiter;
import com.commerceos.identity.internal.security.AudienceResolver;
import com.commerceos.identity.internal.security.PasswordService;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceSignupRequest;
import com.commerceos.tenancy.application.SelfServiceSignupService;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;

class SelfServiceSignupIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String SIGNUP_PATH = "/api/v1/platform/signup";
    private static final String STRONG_PASSWORD = "MerchantSignup#2026";
    private static final String OTHER_PASSWORD = "OtherMerchant#2026";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Autowired
    private PasswordService passwordService;

    @Autowired
    private RedisAuthRateLimiter rateLimiter;

    @Autowired
    private AudienceResolver audienceResolver;

    @Autowired
    private IdentityAuditHelper identityAuditHelper;

    @Autowired
    private AuthProperties authProperties;

    @Autowired
    private TenancyJdbcRepository tenancyJdbcRepository;

    @Autowired
    private TenancyProperties tenancyProperties;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void cleanupSignupTables() throws Exception {
        try (var conn = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                var stmt = conn.createStatement()) {
            stmt.execute("TRUNCATE TABLE public.merchant_signup_intents, public.platform_idempotency_records");
        }
    }

    @Test
    void validSignupCreatesUnverifiedMerchantAndPendingIntentWithoutReservingSubdomainOrCreatingTenant()
            throws Exception {
        String suffix = uniqueSuffix();
        String email = "owner-" + suffix + "@brand.test";
        String subdomain = "brand-" + suffix;
        String idemKey = "signup-key-" + suffix;
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);

        MvcResult res = mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", idemKey)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson("Priya Nair", email, STRONG_PASSWORD, "Nair Studio", subdomain, true)))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.status").value("VERIFICATION_PENDING"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("check your email")))
                .andReturn();

        String body = res.getResponse().getContentAsString();
        assertThat(body).doesNotContain(email).doesNotContain(STRONG_PASSWORD).doesNotContain(subdomain);
        assertThat(body).doesNotContain("merchantUserId").doesNotContain("tenantId");

        // Unverified merchant identity exists; zero platform/shopper identities, tenants, reservations, or memberships.
        assertThat(count("SELECT count(*) FROM public.merchant_users WHERE normalized_email = ?", email))
                .isEqualTo(1);
        assertThat(count(
                        "SELECT count(*) FROM public.merchant_users WHERE normalized_email = ? AND verified_at IS NULL AND mfa_enabled = false AND mfa_mandatory = false AND status = 'ACTIVE'",
                        email))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM public.platform_users WHERE normalized_email = ?", email))
                .isZero();
        assertThat(count("SELECT count(*) FROM public.tenants WHERE slug = ?", subdomain))
                .isZero();
        assertThat(count("SELECT count(*) FROM public.reserved_subdomains WHERE slug = ?", subdomain))
                .isZero();
        assertThat(count(
                        "SELECT count(*) FROM public.merchant_signup_intents WHERE normalized_subdomain = ? AND status = 'PENDING_VERIFICATION' AND provisioned_tenant_id IS NULL",
                        subdomain))
                .isEqualTo(1);

        // Verification token is stored hashed; raw token and plaintext password never appear in DB or audit logs.
        AuthEmailMessage emailMsg = emailCaptor.lastFor(email);
        String rawToken = emailMsg.rawToken();
        assertThat(rawToken).isNotBlank();
        assertThat(body).doesNotContain(rawToken);
        assertThat(
                        count(
                                "SELECT count(*) FROM public.platform_idempotency_records WHERE actor_scope = 'SELF_SERVICE_SIGNUP' AND response_state = 'ACCEPTED' AND resource_id IS NULL AND actor_user_id IS NULL"))
                .isEqualTo(1);
        String auditBlob = String.join(
                "\n",
                jdbcTemplate.queryForList(
                        "SELECT safe_diff::text FROM public.platform_audit_logs WHERE action IN ('MERCHANT_SIGNUP_REGISTERED','MERCHANT_SIGNUP_DUPLICATE')",
                        String.class));
        assertThat(auditBlob)
                .doesNotContain(rawToken)
                .doesNotContain(STRONG_PASSWORD)
                .doesNotContain(email);

        String idemHash = jdbcTemplate.queryForObject(
                "SELECT request_hash FROM public.platform_idempotency_records WHERE actor_scope = 'SELF_SERVICE_SIGNUP'",
                String.class);
        assertThat(idemHash)
                .doesNotContain(STRONG_PASSWORD)
                .doesNotContain(email)
                .hasSize(64);

        // Unverified login is blocked until single-use email verification completes.
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", STRONG_PASSWORD))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EMAIL_VERIFICATION_REQUIRED"));

        // Verify email via existing single-use endpoint; replay must fail.
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", rawToken))))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", rawToken))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OR_EXPIRED_TOKEN"));

        assertThat(count(
                        "SELECT count(*) FROM public.merchant_users WHERE normalized_email = ? AND verified_at IS NOT NULL",
                        email))
                .isEqualTo(1);
        // Verify merchant/platform pool separation: platform login fails for the signed-up merchant account.
        CsrfBundle platformLoginCsrf = fetchCsrf(PLATFORM_ORIGIN);
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", platformLoginCsrf.token())
                        .cookie(platformLoginCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", STRONG_PASSWORD))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void expiredVerificationTokenIsRejectedAndResendIssuesFreshSingleUseToken() throws Exception {
        String suffix = uniqueSuffix();
        String email = "expire-" + suffix + "@brand.test";
        String subdomain = "exp-" + suffix;
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);

        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "expire-key-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson("Dev Patel", email, STRONG_PASSWORD, "Patel Goods", subdomain, true)))
                .andExpect(status().isAccepted());

        String expiredToken = emailCaptor.lastFor(email).rawToken();
        testClock.advance(Duration.ofHours(25));

        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", expiredToken))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OR_EXPIRED_TOKEN"));

        mockMvc.perform(post("/api/v1/auth/verify-email/resend")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email))))
                .andExpect(status().isAccepted());

        String freshToken = emailCaptor.lastFor(email).rawToken();
        assertThat(freshToken).isNotEqualTo(expiredToken);

        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", freshToken))))
                .andExpect(status().isOk());
    }

    @Test
    void existingMerchantIdentityCannotBeMutatedOrEnumeratedViaSignup() throws Exception {
        String suffix = uniqueSuffix();
        String existingEmail = "existing-" + suffix + "@brand.test";
        registerAndVerifyMerchant(existingEmail, STRONG_PASSWORD, "Existing Owner");
        emailCaptor.clear();

        String originalHash = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM public.merchant_users WHERE normalized_email = ?",
                String.class,
                existingEmail);
        String originalDisplayName = jdbcTemplate.queryForObject(
                "SELECT display_name FROM public.merchant_users WHERE normalized_email = ?",
                String.class,
                existingEmail);

        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);
        MvcResult dupRes = mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "dup-key-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson(
                                "Attacker Override",
                                existingEmail,
                                OTHER_PASSWORD,
                                "Hijacked Store",
                                "hijack-" + suffix,
                                true)))
                .andExpect(status().isAccepted())
                .andReturn();

        MvcResult freshRes = mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "fresh-key-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson(
                                "Legit Owner",
                                "fresh-" + suffix + "@brand.test",
                                STRONG_PASSWORD,
                                "Legit Store",
                                "legit-" + suffix,
                                true)))
                .andExpect(status().isAccepted())
                .andReturn();

        assertThat(dupRes.getResponse().getContentAsString())
                .isEqualTo(freshRes.getResponse().getContentAsString());

        // Existing account credentials, display name, verification, and signup intents remain untouched.
        String afterHash = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM public.merchant_users WHERE normalized_email = ?",
                String.class,
                existingEmail);
        String afterDisplayName = jdbcTemplate.queryForObject(
                "SELECT display_name FROM public.merchant_users WHERE normalized_email = ?",
                String.class,
                existingEmail);
        assertThat(afterHash).isEqualTo(originalHash);
        assertThat(afterDisplayName).isEqualTo(originalDisplayName);
        assertThat(count(
                        "SELECT count(*) FROM public.merchant_signup_intents WHERE normalized_subdomain = ?",
                        "hijack-" + suffix))
                .isZero();
        assertThat(emailCaptor.all().stream()
                        .filter(m -> m.recipientEmail().equalsIgnoreCase(existingEmail))
                        .count())
                .isZero();

        // Attacker password cannot sign into existing account.
        mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", existingEmail, "password", OTHER_PASSWORD))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void signupIdempotencyReplaysIdenticalRequestAndRejectsConflictingPayloadIncludingPassword() throws Exception {
        String suffix = uniqueSuffix();
        String email = "idem-" + suffix + "@brand.test";
        String subdomain = "idem-" + suffix;
        String idemKey = "idem-key-" + suffix;
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);

        String validBody = signupJson("Meera Iyer", email, STRONG_PASSWORD, "Iyer Looms", subdomain, true);
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", idemKey)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isAccepted());

        int emailsAfterFirst = emailCaptor.all().size();

        // Replay with identical payload succeeds without creating duplicate identity/intent/email.
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", idemKey)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("VERIFICATION_PENDING"));

        assertThat(count("SELECT count(*) FROM public.merchant_users WHERE normalized_email = ?", email))
                .isEqualTo(1);
        assertThat(count(
                        "SELECT count(*) FROM public.merchant_signup_intents WHERE normalized_subdomain = ?",
                        subdomain))
                .isEqualTo(1);
        assertThat(emailCaptor.all()).hasSize(emailsAfterFirst);

        // Same key with changed password fails closed with 409 IDEMPOTENCY_CONFLICT.
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", idemKey)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson("Meera Iyer", email, OTHER_PASSWORD, "Iyer Looms", subdomain, true)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // Same key with changed subdomain also fails closed with 409 IDEMPOTENCY_CONFLICT.
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", idemKey)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson(
                                "Meera Iyer", email, STRONG_PASSWORD, "Iyer Looms", "other-" + suffix, true)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "role",
                "extraPermissions",
                "tenantId",
                "trialDays",
                "entitlements",
                "subscriptionState",
                "storefrontPublished",
                "verified",
                "mfaEnabled",
                "planCode"
            })
    void unknownPrivilegedFieldsAreRejected(String forbiddenField) throws Exception {
        String suffix = uniqueSuffix();
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ownerDisplayName", "Test Owner");
        payload.put("email", "priv-" + suffix + "@brand.test");
        payload.put("password", STRONG_PASSWORD);
        payload.put("storeDisplayName", "Test Store");
        payload.put("subdomain", "priv-" + suffix);
        payload.put("termsAccepted", true);
        payload.put(forbiddenField, "OVERRIDE");

        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "priv-key-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    @Test
    void subdomainReservedAndExistingTenantCollisionsAndValidationAreEnforced() throws Exception {
        String suffix = uniqueSuffix();
        String existingSlug = "taken-" + suffix;
        tenantProvisioningService.provisionTenant(new ProvisionTenantCommand(
                "prov-taken-" + suffix, existingSlug, "Taken Store", "Asia/Kolkata", null, null));

        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);

        // Platform reserved slug rejected with 409 CONFLICT.
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "res-key-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson(
                                "Owner", "res-" + suffix + "@brand.test", STRONG_PASSWORD, "Store", "admin", true)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        // Existing active tenant slug rejected with 409 CONFLICT.
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "taken-key-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson(
                                "Owner",
                                "taken-" + suffix + "@brand.test",
                                STRONG_PASSWORD,
                                "Store",
                                existingSlug,
                                true)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        // Invalid password (<12 chars for merchant), invalid email, missing terms, and missing Idempotency-Key -> 422.
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "weak-pw-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson(
                                "Owner", "wk-" + suffix + "@brand.test", "Short#1", "Store", "wk-" + suffix, true)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "no-terms-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson(
                                "Owner",
                                "nt-" + suffix + "@brand.test",
                                STRONG_PASSWORD,
                                "Store",
                                "nt-" + suffix,
                                false)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson(
                                "Owner",
                                "nokey-" + suffix + "@brand.test",
                                STRONG_PASSWORD,
                                "Store",
                                "nk-" + suffix,
                                true)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "bademail-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson("Owner", "not-an-email", STRONG_PASSWORD, "Store", "be-" + suffix, true)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void audienceOriginCsrfAndRateLimitsProtectSignupWhileKeepingPlatformEndpointsLocked() throws Exception {
        String suffix = uniqueSuffix();
        String body = signupJson(
                "Security Check", "sec-" + suffix + "@brand.test", STRONG_PASSWORD, "Sec Store", "sec-" + suffix, true);

        // Missing Origin -> 403 ORIGIN_REJECTED.
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Idempotency-Key", "sec-1-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORIGIN_REJECTED"));

        // PLATFORM origin rejected with 403 AUDIENCE_MISMATCH.
        CsrfBundle platformCsrf = fetchCsrf(PLATFORM_ORIGIN);
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", platformCsrf.token())
                        .header("Idempotency-Key", "sec-2-" + suffix)
                        .cookie(platformCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // SHOPPER origin rejected with 403 AUDIENCE_MISMATCH.
        UUID shopperTenantId = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "prov-shop-" + suffix, "shop-" + suffix, "Shop Store", "Asia/Kolkata", null, null))
                .tenantId();
        tenantProvisioningService.publishStorefront(shopperTenantId, "platform:test");
        String shopperHost = "shop-" + suffix + ".commerceos.test";
        testTenantContext.registerTrustedHost(
                shopperHost, new ResolvedTenantContext(shopperTenantId, "https://" + shopperHost, true));
        MvcResult shopperCsrfRes = mockMvc.perform(get("/api/v1/auth/csrf")
                        .header("Origin", "https://" + shopperHost)
                        .header("X-Test-Trusted-Storefront-Host", shopperHost))
                .andExpect(status().isOk())
                .andReturn();
        String shopperCsrfToken = jsonMapper
                .readTree(shopperCsrfRes.getResponse().getContentAsString())
                .path("csrfToken")
                .asString();
        jakarta.servlet.http.Cookie shopperCsrfCookie =
                shopperCsrfRes.getResponse().getCookies()[0];
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", "https://" + shopperHost)
                        .header("X-Test-Trusted-Storefront-Host", shopperHost)
                        .header("X-CSRF-Token", shopperCsrfToken)
                        .header("Idempotency-Key", "sec-3-" + suffix)
                        .cookie(shopperCsrfCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // Missing CSRF token on merchant origin -> 403 CSRF_INVALID.
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("Idempotency-Key", "sec-4-" + suffix)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        // Non-POST method on /api/v1/platform/signup remains rejected fail-closed; platform ops routes remain blocked.
        mockMvc.perform(get(SIGNUP_PATH).header("Origin", MERCHANT_ORIGIN)).andExpect(status().is4xxClientError());
        mockMvc.perform(get("/api/v1/platform/support-grants").header("Origin", MERCHANT_ORIGIN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // Account rate limit trips on 6th signup attempt for same email (loginMaxPerAccount = 5).
        CsrfBundle merchantCsrf = fetchCsrf(MERCHANT_ORIGIN);
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post(SIGNUP_PATH)
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", merchantCsrf.token())
                            .header("Idempotency-Key", "rl-key-" + suffix + "-" + i)
                            .cookie(merchantCsrf.cookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(signupJson(
                                    "Rate Test",
                                    "rl-" + suffix + "@brand.test",
                                    STRONG_PASSWORD,
                                    "Rate Store",
                                    "rl-" + suffix + "-" + i,
                                    true)))
                    .andExpect(status().isAccepted());
        }
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", merchantCsrf.token())
                        .header("Idempotency-Key", "rl-key-" + suffix + "-6")
                        .cookie(merchantCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signupJson(
                                "Rate Test",
                                "rl-" + suffix + "@brand.test",
                                STRONG_PASSWORD,
                                "Rate Store",
                                "rl-" + suffix + "-6",
                                true)))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }

    @Test
    void unavailableEmailProviderFailsClosedBeforeWritingAnySignupRows() {
        String suffix = uniqueSuffix();
        String email = "noemail-" + suffix + "@brand.test";
        String subdomain = "noemail-" + suffix;

        AuthEmailDeliveryPort unavailableEmail = new AuthEmailDeliveryPort() {
            @Override
            public void assertDeliveryReady() {
                throw CommerceOsException.of(
                        ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Transactional email provider is unavailable.");
            }

            @Override
            public boolean dispatchAuthEmail(AuthEmailMessage message) {
                throw new AssertionError("dispatch must never be called when preflight fails");
            }
        };
        MerchantSignupIdentityService failingIdentity = new MerchantSignupIdentityService(
                identityRepository,
                passwordService,
                rateLimiter,
                unavailableEmail,
                audienceResolver,
                identityAuditHelper,
                authProperties);
        SelfServiceSignupService failingService = new SelfServiceSignupService(
                failingIdentity,
                tenancyJdbcRepository,
                tenantProvisioningService,
                tenancyProperties,
                testClock,
                transactionManager);

        SelfServiceSignupRequest req =
                new SelfServiceSignupRequest("No Email", email, STRONG_PASSWORD, "Blocked Store", subdomain, true);
        MockHttpServletRequest httpReq = new MockHttpServletRequest("POST", SIGNUP_PATH);
        httpReq.setRemoteAddr("198.51.100.77");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> failingService.submitSignup(req, "fail-closed-" + suffix, httpReq))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE);

        assertThat(count("SELECT count(*) FROM public.merchant_users WHERE normalized_email = ?", email))
                .isZero();
        assertThat(count(
                        "SELECT count(*) FROM public.merchant_signup_intents WHERE normalized_subdomain = ?",
                        subdomain))
                .isZero();
        assertThat(count("SELECT count(*) FROM public.platform_idempotency_records"))
                .isZero();
    }

    private String signupJson(
            String ownerDisplayName,
            String email,
            String password,
            String storeDisplayName,
            String subdomain,
            boolean termsAccepted) {
        return jsonMapper.writeValueAsString(Map.of(
                "ownerDisplayName", ownerDisplayName,
                "email", email,
                "password", password,
                "storeDisplayName", storeDisplayName,
                "subdomain", subdomain,
                "termsAccepted", termsAccepted));
    }

    private int count(String sql, Object... args) {
        Integer result = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return result == null ? 0 : result;
    }

    private static String uniqueSuffix() {
        return "s" + SEQ.incrementAndGet() + "x" + (System.nanoTime() & 0xFFFF);
    }
}
