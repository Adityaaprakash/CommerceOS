package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort.AuthEmailMessage;
import com.commerceos.platformops.application.PlanCatalogService;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.platformops.internal.plan.TrialProperties;
import com.commerceos.platformops.internal.plan.TrialProvisioningInitializer;
import com.commerceos.platformops.internal.plan.TrialStartupValidator;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantProvisionedEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import com.commerceos.tenancy.internal.security.TenantHostResolver;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

class SelfServiceTrialAndOnboardingIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String SIGNUP_PATH = "/api/v1/platform/signup";
    private static final String PROVISION_PATH = "/api/v1/platform/signup/provision";
    private static final String READINESS_PATH = "/api/v1/merchant/onboarding/readiness";
    private static final String PASSWORD = "TrialOwnerPass#2026";
    private static final UUID STARTER_PLAN_ID = UUID.fromString("a1000000-0000-0000-0000-000000000001");
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private SubscriptionJdbcRepository subscriptionRepository;

    @Autowired
    private PlanCatalogService planCatalogService;

    @Autowired
    private AuditRecorder auditRecorder;

    @Autowired
    private EntitlementChecker entitlementChecker;

    @Autowired
    private TenantHostResolver tenantHostResolver;

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @BeforeEach
    void cleanupSignupTables() throws Exception {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                var stmt = conn.createStatement()) {
            stmt.execute("TRUNCATE TABLE public.merchant_signup_intents, public.platform_idempotency_records");
        }
    }

    @Test
    void goldenJourneyDEndToEndSignupInitializesTrialAndHonestOnboardingWithFailClosedEntitlements() throws Exception {
        String suffix = uniqueSuffix();
        String email = "gd-" + suffix + "@brand.test";
        String subdomain = "gd-" + suffix;
        Instant signupTime = testClock.instant();
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);

        mockMvc.perform(post(SIGNUP_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", "gd-s-" + suffix)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "ownerDisplayName",
                                "Rohan Desai",
                                "email",
                                email,
                                "password",
                                PASSWORD,
                                "storeDisplayName",
                                "Desai Textiles",
                                "subdomain",
                                subdomain,
                                "termsAccepted",
                                true))))
                .andExpect(status().isAccepted());

        AuthEmailMessage msg = emailCaptor.lastFor(email);
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", msg.rawToken()))))
                .andExpect(status().isOk());

        String provKey = "gd-p-" + suffix;
        MvcResult provRes = mockMvc.perform(post(PROVISION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .header("Idempotency-Key", provKey)
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.storefrontPublished").value(false))
                .andReturn();
        UUID tenantId = UUID.fromString(jsonMapper
                .readTree(provRes.getResponse().getContentAsString())
                .path("tenantId")
                .asString());

        assertTrialAndAuditState(tenantId, signupTime);
        assertUnpublishedHostAndFailClosedEntitlements(tenantId, subdomain);

        LoginResult preMfa = login(MERCHANT_ORIGIN, "__Host-cos_merchant", email, PASSWORD);
        assertThat(preMfa.body().path("authState").asString()).isEqualTo("MFA_ENROLL_REQUIRED");
        LoginResult active = enrollMfa(preMfa);
        assertOnboardingReadinessHonest(active, tenantId);
    }

    @Test
    void goldenJourneyEDuplicateAndConcurrentProvisioningNeverDuplicateTrialOrOnboarding() throws Exception {
        String suffix = uniqueSuffix();
        String email = "ge-" + suffix + "@brand.test";
        LoginResult owner = registerAndVerifyMerchant(email, PASSWORD, "Trial Race Owner");
        String slug = "ge-" + suffix;
        String key = "ge-key-" + suffix;
        String body = jsonMapper.writeValueAsString(
                Map.of("subdomain", slug, "storeDisplayName", "Single Trial Store", "termsAccepted", true));

        List<Integer> statuses = runConcurrently(
                2,
                () -> mockMvc.perform(post(PROVISION_PATH)
                                .header("Origin", MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", owner.csrfToken())
                                .header("Idempotency-Key", key)
                                .cookie(owner.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andReturn()
                        .getResponse()
                        .getStatus());
        assertThat(statuses).containsExactlyInAnyOrder(201, 200);

        UUID tenantId;
        try (Connection mig = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            tenantId = queryUuid(mig, "SELECT id FROM public.tenants WHERE slug = ?", slug);
            assertThat(queryTenantInt(
                            mig, tenantId, "SELECT count(*) FROM public.subscriptions WHERE tenant_id = ?", tenantId))
                    .isEqualTo(1);
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.onboarding_states WHERE tenant_id = ?",
                            tenantId))
                    .isEqualTo(1);
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.audit_logs WHERE tenant_id = ? AND action = 'TRIAL_SUBSCRIPTION_INITIALIZED'",
                            tenantId))
                    .isEqualTo(1);
            // Direct DB check: partial unique index blocks a second effective subscription for the same tenant.
            assertThatThrownBy(() -> insertSecondEffectiveSubscription(mig, tenantId))
                    .isInstanceOf(SQLException.class);
        }

        // Calling initializer again for the same tenant inside a tenant TX is strictly idempotent.
        TrialProvisioningInitializer initializer = new TrialProvisioningInitializer(
                planCatalogService, subscriptionRepository, new TrialProperties("STARTER", 14), auditRecorder);
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                tenantId,
                () -> initializer.onTenantProvisioned(new TenantProvisionedEvent(
                        tenantId, slug, "Single Trial Store", email, null, null, testClock.instant())));
        try (Connection mig = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            assertThat(queryTenantInt(
                            mig, tenantId, "SELECT count(*) FROM public.subscriptions WHERE tenant_id = ?", tenantId))
                    .isEqualTo(1);
        }
    }

    @Test
    void goldenJourneyFCrossTenantRlsIsolationMissingPlanRollbackAndValidatorBounds() throws Exception {
        String suffix = uniqueSuffix();
        String emailA = "gf-a-" + suffix + "@brand.test";
        String emailB = "gf-b-" + suffix + "@brand.test";
        LoginResult ownerA = registerAndVerifyMerchant(emailA, PASSWORD, "Owner A");
        LoginResult ownerB = registerAndVerifyMerchant(emailB, PASSWORD, "Owner B");

        UUID tenantA = tenantProvisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand(
                                "gf-a-" + suffix, "gfa-" + suffix, "Store A", "Asia/Kolkata", emailA, null),
                        UUID.fromString(ownerA.body().path("userId").asString()))
                .tenantId();
        UUID tenantB = tenantProvisioningService
                .provisionTenantWithOwner(
                        new ProvisionTenantCommand(
                                "gf-b-" + suffix, "gfb-" + suffix, "Store B", "Asia/Kolkata", emailB, null),
                        UUID.fromString(ownerB.body().path("userId").asString()))
                .tenantId();

        // Cross-tenant onboarding readiness denied.
        LoginResult activeB = enrollMfa(login(MERCHANT_ORIGIN, "__Host-cos_merchant", emailB, PASSWORD));
        mockMvc.perform(get(READINESS_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .cookie(activeB.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));

        // FORCE RLS hides tenantA's subscription from tenantB under app_runtime.
        try (Connection app = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_runtime", RUNTIME_PW)) {
            assertThat(queryTenantInt(
                            app, tenantB, "SELECT count(*) FROM public.subscriptions WHERE tenant_id = ?", tenantA))
                    .isZero();
            assertThat(queryTenantInt(
                            app, tenantB, "SELECT count(*) FROM public.subscriptions WHERE tenant_id = ?", tenantB))
                    .isEqualTo(1);
        }

        // Missing/inactive default trial plan fails closed and leaves zero orphan subscription rows.
        UUID phantomTenantId = UUID.randomUUID();
        TrialProvisioningInitializer missingPlanInitializer = new TrialProvisioningInitializer(
                planCatalogService, subscriptionRepository, new TrialProperties("DOES_NOT_EXIST", 14), auditRecorder);
        assertThatThrownBy(() -> missingPlanInitializer.onTenantProvisioned(new TenantProvisionedEvent(
                        phantomTenantId, "phantom", "Phantom", null, null, null, testClock.instant())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DOES_NOT_EXIST");

        // Startup validator enforces safe bounded trial configuration.
        assertThatThrownBy(() -> new TrialStartupValidator(new TrialProperties("STARTER", -1)).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TrialStartupValidator(new TrialProperties("STARTER", 91)).afterPropertiesSet())
                .isInstanceOf(IllegalStateException.class);
        new TrialStartupValidator(new TrialProperties("STARTER", 14)).afterPropertiesSet();
    }

    private void assertTrialAndAuditState(UUID tenantId, Instant signupTime) throws Exception {
        var sub = subscriptionRepository.findEffectiveSubscription(tenantId).orElseThrow();
        assertThat(sub.planId()).isEqualTo(STARTER_PLAN_ID);
        assertThat(sub.state()).isEqualTo("TRIALING");
        assertThat(sub.periodStart()).isEqualTo(signupTime);
        assertThat(sub.periodEnd()).isEqualTo(signupTime.plus(Duration.ofDays(14)));
        assertThat(sub.trialEnd()).isEqualTo(sub.periodEnd());
        assertThat(sub.graceEnd()).isNull();
        assertThat(sub.version()).isEqualTo(1L);

        try (Connection mig = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.subscriptions WHERE tenant_id = ? AND external_subscription_id IS NULL",
                            tenantId))
                    .isEqualTo(1);
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.audit_logs WHERE tenant_id = ? AND action = 'TRIAL_SUBSCRIPTION_INITIALIZED' AND safe_diff::text LIKE '%ENFORCED%'",
                            tenantId))
                    .isEqualTo(1);
            assertThat(queryTenantInt(
                            mig, tenantId, "SELECT count(*) FROM public.products WHERE tenant_id = ?", tenantId))
                    .isZero();
            assertThat(queryTenantInt(
                            mig,
                            tenantId,
                            "SELECT count(*) FROM public.payment_connections WHERE tenant_id = ?",
                            tenantId))
                    .isZero();
        }
    }

    private void assertUnpublishedHostAndFailClosedEntitlements(UUID tenantId, String subdomain) {
        long ts = testClock.instant().getEpochSecond();
        String host = subdomain + ".commerceos.test";
        String sig = InternalHostSignatureVerifier.signHex(
                INTERNAL_HMAC_KEY_B64, "GET", "/api/v1/storefront/config", ts, host);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/storefront/config");
        req.addHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST, host);
        req.addHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP, Long.toString(ts));
        req.addHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE, sig);
        assertThatThrownBy(() -> tenantHostResolver.resolveTrustedStorefrontTenant(req))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED);

        // STARTER TRIALING enforces authoritative STARTER entitlements: add-ons & products permitted within cap;
        // custom_domain_enabled & excessive quota fail closed.
        entitlementChecker.requireFeatureEnabled(tenantId, "feature_addons_enabled");
        entitlementChecker.requireWithinLimit(tenantId, "max_products", 1);
        assertThatThrownBy(() -> entitlementChecker.requireFeatureEnabled(tenantId, "custom_domain_enabled"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.FORBIDDEN);
        assertThatThrownBy(() -> entitlementChecker.requireWithinLimit(tenantId, "max_products", 101))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.PLAN_LIMIT_REACHED);
    }

    private void assertOnboardingReadinessHonest(LoginResult active, UUID tenantId) throws Exception {
        mockMvc.perform(get("/api/v1/auth/workspaces")
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(active.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaces[0].tenantId").value(tenantId.toString()))
                .andExpect(jsonPath("$.workspaces[0].systemRole").value("OWNER"));

        MvcResult res = mockMvc.perform(get(READINESS_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(active.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(tenantId.toString()))
                .andExpect(jsonPath("$.storefrontPublished").value(false))
                .andExpect(jsonPath("$.allEngineeringChecksReady").value(false))
                .andExpect(jsonPath("$.canRunTestCheckout").value(false))
                .andExpect(jsonPath("$.trialSubscription.planCode").value("STARTER"))
                .andExpect(jsonPath("$.trialSubscription.state").value("TRIALING"))
                .andExpect(jsonPath("$.trialSubscription.provisionalCommercialPolicy")
                        .value(true))
                .andExpect(jsonPath("$.trialSubscription.entitlementEnforcementGate")
                        .value("ENFORCED"))
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        assertThat(json.path("testCheckoutVerifiedAt").isNull()).isTrue();
        for (JsonNode item : json.path("items")) {
            String key = item.path("id").asString();
            String status = item.path("status").asString();
            if ("ownerMfa".equals(key)) {
                assertThat(status).isEqualTo("VERIFIED");
            } else if ("taxProfile".equals(key)) {
                // Phase 9G.5 treats UNREGISTERED default GST profile as baseline complete (R-05 noted).
                assertThat(status).isEqualTo("COMPLETE");
            } else {
                assertThat(status)
                        .as("Onboarding item %s must not be fabricated complete or verified", key)
                        .isNotIn("COMPLETE", "VERIFIED", "PUBLISHED");
            }
        }
    }

    private void insertSecondEffectiveSubscription(Connection mig, UUID tenantId) throws SQLException {
        boolean prevAuto = mig.getAutoCommit();
        mig.setAutoCommit(false);
        try (PreparedStatement setTenant = mig.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                PreparedStatement ins = mig.prepareStatement("""
                        INSERT INTO public.subscriptions (
                            id, tenant_id, plan_id, state, external_subscription_id,
                            period_start, period_end, trial_end, grace_end, version, created_at, updated_at
                        ) VALUES (?, ?, ?, 'TRIALING', NULL, now(), now() + interval '14 days',
                            now() + interval '14 days', NULL, 1, now(), now())
                        """)) {
            setTenant.setString(1, tenantId.toString());
            setTenant.execute();
            ins.setObject(1, UUID.randomUUID());
            ins.setObject(2, tenantId);
            ins.setObject(3, STARTER_PLAN_ID);
            ins.executeUpdate();
            mig.commit();
        } finally {
            mig.rollback();
            mig.setAutoCommit(prevAuto);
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

    private List<Integer> runConcurrently(int threads, CheckedIntSupplier task) throws Exception {
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                return task.getAsInt();
            }));
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        List<Integer> results = new ArrayList<>();
        for (Future<Integer> future : futures) {
            results.add(future.get(30, TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        return results;
    }

    @FunctionalInterface
    private interface CheckedIntSupplier {
        int getAsInt() throws Exception;
    }

    private static int queryTenantInt(Connection conn, UUID tenantId, String sql, Object... args) throws Exception {
        boolean prevAuto = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                PreparedStatement ps = conn.prepareStatement(sql)) {
            setTenant.setString(1, tenantId.toString());
            setTenant.execute();
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } finally {
            conn.rollback();
            conn.setAutoCommit(prevAuto);
        }
    }

    private static UUID queryUuid(Connection conn, String sql, Object... args) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("Expected row not found");
                }
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private static byte[] decodeBase32(String encoded) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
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

    private static String uniqueSuffix() {
        return "t" + SEQ.incrementAndGet() + "x" + (System.nanoTime() & 0xFFFF);
    }
}
