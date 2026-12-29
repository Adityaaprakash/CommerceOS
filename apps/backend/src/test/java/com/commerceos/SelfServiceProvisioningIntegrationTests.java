package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort.AuthEmailMessage;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.SelfServiceSignupService;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import com.commerceos.tenancy.internal.security.TenantHostResolver;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

class SelfServiceProvisioningIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String SIGNUP_PATH = "/api/v1/platform/signup";
    private static final String PROVISION_PATH = "/api/v1/platform/signup/provision";
    private static final String PASSWORD = "OwnerProvision#2026";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Autowired
    private SelfServiceSignupService selfServiceSignupService;

    @Autowired
    private TenantHostResolver tenantHostResolver;

    @BeforeEach
    void cleanupProvisionTables() throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                var stmt = conn.createStatement()) {
            stmt.execute("TRUNCATE TABLE public.merchant_signup_intents, public.platform_idempotency_records");
        }
    }

    @Test
    void goldenJourneyAVerifiedMerchantProvisionsWorkspaceAtomicallyWithoutDemoDataOrPublication() throws Exception {
        String suffix = uniqueSuffix();
        String email = "ga-" + suffix + "@brand.test";
        String subdomain = "ga-" + suffix;
        String storeName = "Kala Studio " + suffix;
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);

        // Step 1: submit signup (does not reserve subdomain yet).
        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "ga-signup-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "ownerDisplayName", "Ananya Rao",
                                "email", email,
                                "password", PASSWORD,
                                "storeDisplayName", storeName,
                                "subdomain", subdomain,
                                "termsAccepted", true))))
                .andExpect(status().isAccepted());

        // Attempting to provision before email verification fails closed.
        mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "ga-prov-unverified-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EMAIL_VERIFICATION_REQUIRED"));

        // Step 2: verify email using single-use token from controlled test captor.
        AuthEmailMessage msg = emailCaptor.lastFor(email);
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", msg.rawToken()))))
                .andExpect(status().isOk());

        // Step 3: provision using pending signup intent + verified email/password (omitting subdomain/storeName).
        String provKey = "ga-prov-" + suffix;
        MvcResult provRes = mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", provKey)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(jsonPath("$.slug").value(subdomain))
                .andExpect(jsonPath("$.primaryHost").value(subdomain + ".commerceos.test"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.storefrontPublished").value(false))
                .andExpect(jsonPath("$.ownerRole").value("OWNER"))
                .andExpect(jsonPath("$.mfaEnrollmentRequired").value(true))
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andReturn();

        JsonNode provJson = jsonMapper.readTree(provRes.getResponse().getContentAsString());
        UUID tenantId = UUID.fromString(provJson.path("tenantId").asString());
        assertThat(provRes.getResponse().getContentAsString()).doesNotContain(PASSWORD);

        // Verify exact atomic resource graph and zero fictional commerce data.
        assertAtomicProvisionGraph(tenantId, subdomain, provKey, email);
        assertUnpublishedStorefrontNeutral(subdomain);

        // Replaying the exact same Idempotency-Key (even omitting subdomain/storeName) returns 200
        // idempotentReplay=true.
        mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", provKey)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(tenantId.toString()))
                .andExpect(jsonPath("$.idempotentReplay").value(true));

        // Login after provisioning enforces MFA_ENROLL_REQUIRED because the user now holds OWNER membership.
        LoginResult login = login(MERCHANT_ORIGIN, "__Host-cos_merchant", email, PASSWORD);
        assertThat(login.body().path("authState").asString()).isEqualTo("MFA_ENROLL_REQUIRED");
        assertThat(login.body().path("mfaEnabled").asBoolean()).isFalse();

        // Workspace endpoints require completed MFA enrollment first.
        mockMvc.perform(get("/api/v1/merchant/settings")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_ENROLL_REQUIRED"));

        assertMfaArchiveAndOwnerInvariants(login, tenantId, subdomain, email, suffix);
    }

    private void assertMfaArchiveAndOwnerInvariants(
            LoginResult login, UUID tenantId, String subdomain, String email, String suffix) throws Exception {
        LoginResult mfaLogin = enrollMfa(login);
        var activeSessionCookie = mfaLogin.sessionCookie();
        String activeCsrf = mfaLogin.csrfToken();

        mockMvc.perform(get("/api/v1/auth/workspaces")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(activeSessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaces[0].tenantId").value(tenantId.toString()))
                .andExpect(jsonPath("$.workspaces[0].systemRole").value("OWNER"));

        mockMvc.perform(get("/api/v1/merchant/settings")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(activeSessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(tenantId.toString()));

        // Password-only provisioning MUST be rejected once MFA is enabled.
        CsrfBundle freshCsrf = fetchCsrf(MERCHANT_ORIGIN);
        mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", freshCsrf.token())
                        .header("Idempotency-Key", "ga-pw-bypass-" + suffix)
                        .cookie(freshCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email",
                                email,
                                "password",
                                PASSWORD,
                                "subdomain",
                                "ga2-" + suffix,
                                "storeDisplayName",
                                "Second Store",
                                "termsAccepted",
                                true))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_VERIFICATION_REQUIRED"));

        // Permanent subdomain cannot be reclaimed even after archiving the tenant.
        tenantProvisioningService.updateTenantStatus(tenantId, TenantStatus.ARCHIVED, "platform:test");
        mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", activeCsrf)
                        .header("Idempotency-Key", "ga-reclaim-" + suffix)
                        .cookie(activeSessionCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "subdomain",
                                subdomain,
                                "storeDisplayName",
                                "Reclaimed Attempt",
                                "termsAccepted",
                                true))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        // Initial owner invariant: assigning a second initial owner fails with 409 CONFLICT.
        assertThatThrownBy(() -> tenantProvisioningService.assignInitialOwner(
                        tenantId,
                        UUID.fromString(login.body().path("userId").asString()),
                        com.commerceos.shared.audit.ActorType.SYSTEM,
                        "test"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);
        assertThat(activeCsrf).isNotBlank();
        mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", freshCsrf.token())
                        .cookie(freshCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void goldenJourneyBConcurrentIdenticalAndSubdomainRaceDeterminism() throws Exception {
        String suffix = uniqueSuffix();
        String emailA = "race-a-" + suffix + "@brand.test";
        String emailB = "race-b-" + suffix + "@brand.test";
        LoginResult loginA = registerAndVerifyMerchant(emailA, PASSWORD, "Race Owner A");
        LoginResult loginB = registerAndVerifyMerchant(emailB, PASSWORD, "Race Owner B");

        // Race A: concurrent identical provisioning requests with the exact same Idempotency-Key.
        String sharedKey = "race-a-key-" + suffix;
        String raceASlug = "racea-" + suffix;
        String raceABody = jsonMapper.writeValueAsString(
                Map.of("subdomain", raceASlug, "storeDisplayName", "Race A Store", "termsAccepted", true));
        List<Integer> raceAStatuses = runConcurrently(
                2,
                () -> mockMvc.perform(post(PROVISION_PATH)
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", loginA.csrfToken())
                                .header("Idempotency-Key", sharedKey)
                                .cookie(loginA.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(raceABody))
                        .andReturn()
                        .getResponse()
                        .getStatus());
        assertThat(raceAStatuses).containsExactlyInAnyOrder(201, 200);

        // Gaining OWNER membership dynamically downgrades loginA's pre-MFA session to MFA_ENROLL_REQUIRED.
        mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", loginA.csrfToken())
                        .header("Idempotency-Key", sharedKey)
                        .cookie(loginA.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "subdomain",
                                "racea-other-" + suffix,
                                "storeDisplayName",
                                "Different",
                                "termsAccepted",
                                true))))
                .andExpect(status().isForbidden());

        // Enroll MFA on both accounts so conflict, Race D, and Race B execute with full MFA-backed OWNER sessions.
        LoginResult mfaA = login(MERCHANT_ORIGIN, "__Host-cos_merchant", emailA, PASSWORD);
        LoginResult activeA = enrollMfa(mfaA);
        LoginResult activeB = enrollMfa(loginB);

        // Same key with changed payload by Merchant A -> 409 IDEMPOTENCY_CONFLICT.
        mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", activeA.csrfToken())
                        .header("Idempotency-Key", sharedKey)
                        .cookie(activeA.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "subdomain",
                                "racea-other-" + suffix,
                                "storeDisplayName",
                                "Different",
                                "termsAccepted",
                                true))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // Race D: Merchant B replaying Merchant A's Idempotency-Key -> 403 FORBIDDEN with zero disclosure.
        MvcResult crossKeyRes = mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", activeB.csrfToken())
                        .header("Idempotency-Key", sharedKey)
                        .cookie(activeB.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "subdomain",
                                "raceb-unrelated-" + suffix,
                                "storeDisplayName",
                                "Merchant B Store",
                                "termsAccepted",
                                true))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andReturn();
        assertThat(crossKeyRes.getResponse().getContentAsString())
                .doesNotContain(raceASlug)
                .doesNotContain("Race A Store");

        // Race B: two independent merchants competing concurrently for the same subdomain.
        String contestedSlug = "contest-" + suffix;
        String contestedKeyA = "contest-a-" + suffix;
        String contestedKeyB = "contest-b-" + suffix;
        String contestedBody = jsonMapper.writeValueAsString(
                Map.of("subdomain", contestedSlug, "storeDisplayName", "Contested Store", "termsAccepted", true));
        List<Integer> raceBStatuses = runConcurrently(2, () -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            LoginResult actor = first ? activeA : activeB;
            String key = first ? contestedKeyA : contestedKeyB;
            return mockMvc.perform(post(PROVISION_PATH)
                            .header("Origin", MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", actor.csrfToken())
                            .header("Idempotency-Key", key)
                            .cookie(actor.sessionCookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(contestedBody))
                    .andReturn()
                    .getResponse()
                    .getStatus();
        });
        assertThat(raceBStatuses).containsExactlyInAnyOrder(201, 409);

        try (Connection mig = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            assertThat(queryInt(mig, "SELECT count(*) FROM public.tenants WHERE slug = ?", raceASlug))
                    .isEqualTo(1);
            assertThat(queryInt(mig, "SELECT count(*) FROM public.tenants WHERE slug = ?", contestedSlug))
                    .isEqualTo(1);
            assertThat(queryInt(mig, "SELECT count(*) FROM public.reserved_subdomains WHERE slug = ?", contestedSlug))
                    .isEqualTo(1);
            // Winner idempotency record exists; loser rolled back cleanly.
            assertThat(queryInt(
                            mig,
                            "SELECT count(*) FROM public.platform_idempotency_records WHERE actor_scope = 'SELF_SERVICE_PROVISION' AND key_hash IN (?, ?)",
                            sha256(contestedKeyA),
                            sha256(contestedKeyB)))
                    .isEqualTo(1);
        }
    }

    @Test
    void goldenJourneyCMidTransactionRollbackCleansAllResourcesAndAllowsSafeRetryAndCrossTenantDenial()
            throws Exception {
        String suffix = uniqueSuffix();
        String emailA = "rb-a-" + suffix + "@brand.test";
        String emailB = "rb-b-" + suffix + "@brand.test";
        LoginResult ownerA = registerAndVerifyMerchant(emailA, PASSWORD, "Rollback Owner A");
        LoginResult ownerB = registerAndVerifyMerchant(emailB, PASSWORD, "Other Owner B");
        UUID ownerAId = UUID.fromString(ownerA.body().path("userId").asString());

        String slug = "rb-" + suffix;
        String provKey = "rb-key-" + suffix;
        String keyHash = sha256(provKey);
        String requestHash = sha256("req-" + suffix);
        ProvisionTenantCommand cmd =
                new ProvisionTenantCommand("ss:" + keyHash, slug, "Rollback Store", "Asia/Kolkata", emailA, null);

        // Race C: forced failure at the end of the provisioning transaction rolls back every row.
        assertThatThrownBy(() -> tenantProvisioningService.provisionSelfServiceTenant(
                        cmd, ownerAId, keyHash, requestHash, tenantId -> {
                            throw new IllegalStateException("SIMULATED_MID_TX_FAILURE");
                        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SIMULATED_MID_TX_FAILURE");

        try (Connection mig = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            assertThat(queryInt(mig, "SELECT count(*) FROM public.tenants WHERE slug = ?", slug))
                    .isZero();
            assertThat(queryInt(mig, "SELECT count(*) FROM public.reserved_subdomains WHERE slug = ?", slug))
                    .isZero();
            assertThat(queryInt(
                            mig,
                            "SELECT count(*) FROM public.tenant_domains WHERE normalized_host = ?",
                            slug + ".commerceos.test"))
                    .isZero();
            assertThat(queryInt(
                            mig,
                            "SELECT count(*) FROM public.platform_idempotency_records WHERE actor_scope = 'SELF_SERVICE_PROVISION' AND key_hash = ?",
                            keyHash))
                    .isZero();
        }

        // Safe retry with the exact same Idempotency-Key succeeds atomically.
        var retried = tenantProvisioningService.provisionSelfServiceTenant(
                cmd, ownerAId, keyHash, requestHash, tenantId -> {});
        assertThat(retried.idempotentReplay()).isFalse();
        assertThat(retried.storefrontPublished()).isFalse();

        // Cross-tenant security: Owner B cannot discover or access Owner A's workspace.
        mockMvc.perform(get("/api/v1/auth/workspaces")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(ownerB.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaces").isEmpty());

        mockMvc.perform(get("/api/v1/merchant/settings")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", retried.tenantId().toString())
                        .cookie(ownerB.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));

        // MFA_CHALLENGE session actor is strictly rejected from provisioning.
        AuthenticatedActor challengeActor = new AuthenticatedActor(
                ownerAId, AuthAudience.MERCHANT, AuthSessionState.MFA_CHALLENGE, null, UUID.randomUUID(), null, true);
        assertThatThrownBy(() -> selfServiceSignupService.provisionWorkspace(
                        challengeActor,
                        new com.commerceos.tenancy.application.SelfServiceSignupDtos.SelfServiceProvisionRequest(
                                null, null, "chal-" + suffix, "Chal Store", "Asia/Kolkata", true),
                        "chal-key-" + suffix,
                        new org.springframework.mock.web.MockHttpServletRequest()))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.MFA_VERIFICATION_REQUIRED);

        // Reject unknown privileged fields on /provision with 400 MALFORMED_REQUEST (using ownerB's active session).
        Map<String, Object> badPayload = new LinkedHashMap<>();
        badPayload.put("subdomain", "privp-" + suffix);
        badPayload.put("storeDisplayName", "Priv Store");
        badPayload.put("termsAccepted", true);
        badPayload.put("storefrontPublished", true);
        mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", ownerB.csrfToken())
                        .header("Idempotency-Key", "privp-key-" + suffix)
                        .cookie(ownerB.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(badPayload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    }

    private List<Integer> runConcurrently(int threads, CheckedIntSupplier task) throws Exception {
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService indexedPool = Executors.newFixedThreadPool(threads);
        AtomicInteger idx = new AtomicInteger();
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int workerNum = i;
            futures.add(indexedPool.submit(() -> {
                String orig = Thread.currentThread().getName();
                Thread.currentThread().setName("race-" + workerNum);
                try {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    idx.incrementAndGet();
                    return task.getAsInt();
                } finally {
                    Thread.currentThread().setName(orig);
                }
            }));
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        List<Integer> results = new ArrayList<>();
        for (Future<Integer> future : futures) {
            results.add(future.get(30, TimeUnit.SECONDS));
        }
        indexedPool.shutdownNow();
        return results;
    }

    @FunctionalInterface
    private interface CheckedIntSupplier {
        int getAsInt() throws Exception;
    }

    private void assertAtomicProvisionGraph(UUID tenantId, String subdomain, String provKey, String email)
            throws Exception {
        try (Connection mig = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            assertThat(queryInt(
                            mig,
                            "SELECT count(*) FROM public.tenants WHERE id = ? AND slug = ? AND status = 'ACTIVE' AND storefront_published = false",
                            tenantId,
                            subdomain))
                    .isEqualTo(1);
            assertThat(queryString(mig, "SELECT provision_key FROM public.tenants WHERE id = ?", tenantId))
                    .startsWith("ss:")
                    .doesNotContain(provKey);
            assertThat(queryInt(
                            mig,
                            "SELECT count(*) FROM public.reserved_subdomains WHERE slug = ? AND original_tenant_id = ? AND reserved_reason = 'TENANT_ACTIVE'",
                            subdomain,
                            tenantId))
                    .isEqualTo(1);
            assertThat(queryInt(
                            mig,
                            "SELECT count(*) FROM public.tenant_domains WHERE tenant_id = ? AND normalized_host = ? AND domain_type = 'SUBDOMAIN' AND status = 'VERIFIED' AND tls_status = 'PENDING' AND primary_flag = true",
                            tenantId,
                            subdomain + ".commerceos.test"))
                    .isEqualTo(1);
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.tenant_settings WHERE tenant_id = ? AND gst_registration_type = 'UNREGISTERED' AND support_email = ?",
                            tenantId,
                            email))
                    .isEqualTo(1);
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.onboarding_states WHERE tenant_id = ? AND test_checkout_verified_at IS NULL AND live_payment_verified_at IS NULL AND published_at IS NULL",
                            tenantId))
                    .isEqualTo(1);
            assertThat(queryTenantInt(
                            mig, tenantId, "SELECT count(*) FROM public.themes WHERE tenant_id = ?", tenantId))
                    .isEqualTo(1);
            assertThat(queryTenantInt(mig, tenantId, "SELECT count(*) FROM public.pages WHERE tenant_id = ?", tenantId))
                    .isGreaterThanOrEqualTo(1);
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.memberships WHERE tenant_id = ? AND system_role = 'OWNER' AND status = 'ACTIVE' AND cardinality(extra_permissions) = 0",
                            tenantId))
                    .isEqualTo(1);
            assertThat(queryInt(
                            mig,
                            "SELECT count(*) FROM public.merchant_signup_intents WHERE normalized_subdomain = ? AND status = 'COMPLETED' AND provisioned_tenant_id = ?",
                            subdomain,
                            tenantId))
                    .isEqualTo(1);
            assertThat(queryTenantInt(
                            mig, tenantId, "SELECT count(*) FROM public.products WHERE tenant_id = ?", tenantId))
                    .isZero();
            assertThat(queryTenantInt(
                            mig, tenantId, "SELECT count(*) FROM public.orders WHERE tenant_id = ?", tenantId))
                    .isZero();
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.payment_transactions WHERE tenant_id = ?",
                            tenantId))
                    .isZero();
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.stock_reservations WHERE tenant_id = ?",
                            tenantId))
                    .isZero();
        }
    }

    private void assertUnpublishedStorefrontNeutral(String subdomain) throws Exception {
        long ts = testClock.instant().getEpochSecond();
        String host = subdomain + ".commerceos.test";
        String sig = InternalHostSignatureVerifier.signHex(
                INTERNAL_HMAC_KEY_B64, "GET", "/api/v1/storefront/config", ts, host);
        var unpublishedReq =
                new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/storefront/config");
        unpublishedReq.addHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, host);
        unpublishedReq.addHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts));
        unpublishedReq.addHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig);
        assertThatThrownBy(() -> tenantHostResolver.resolveTrustedStorefrontTenant(unpublishedReq))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED);
        mockMvc.perform(get("/api/v1/storefront/config")
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, host)
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts))
                        .header(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));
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
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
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

    private static int queryTenantInt(Connection conn, UUID tenantId, String sql, Object... args) throws Exception {
        boolean prevAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
            setTenant.setString(1, tenantId.toString());
            setTenant.execute();
            return queryInt(conn, sql, args);
        } finally {
            conn.rollback();
            conn.setAutoCommit(prevAutoCommit);
        }
    }

    private static int queryInt(Connection conn, String sql, Object... args) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static String queryString(Connection conn, String sql, Object... args) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static byte[] decodeBase32(String encoded) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0;
        int bitsLeft = 0;
        for (int i = 0; i < encoded.length(); i++) {
            int val = alphabet.indexOf(Character.toUpperCase(encoded.charAt(i)));
            if (val < 0) {
                continue;
            }
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                bitsLeft -= 8;
                out.write((buffer >> bitsLeft) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    private static String sha256(String value) {
        return com.commerceos.identity.internal.security.TokenDigest.sha256Hex(value);
    }

    private static String uniqueSuffix() {
        return "p" + SEQ.incrementAndGet() + "x" + (System.nanoTime() & 0xFFFF);
    }
}
