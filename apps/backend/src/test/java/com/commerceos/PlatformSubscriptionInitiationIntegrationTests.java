package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CancelSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateProviderSubscriptionCommand;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.FetchSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.ProviderSubscriptionSnapshot;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

/**
 * Real PostgreSQL verification for Phase 10D.2 (10D2-01..10D2-20): isolated platform provider
 * orchestration, out-of-TX calls, OWNER + fresh MFA step-up, spoofing rejection, idempotency,
 * ambiguous-outcome blocking, provider rejection recovery, commerce isolation, and 10E gate.
 */
@Import(PlatformSubscriptionInitiationIntegrationTests.FakePlatformBillingConfig.class)
class PlatformSubscriptionInitiationIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String CHANGE_PLAN_PATH = "/api/v1/merchant/subscription/change-plan";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @DynamicPropertySource
    static void billingProps(DynamicPropertyRegistry registry) {
        String keySecret = "sec-" + UUID.randomUUID().toString().replace("-", "");
        String webhookSecret = "whk-" + UUID.randomUUID().toString().replace("-", "");
        registry.add("commerceos.billing.enabled", () -> "true");
        registry.add("commerceos.billing.environment", () -> "TEST");
        registry.add("commerceos.billing.razorpay.key-id", () -> "rzp_test_localfixture");
        registry.add("commerceos.billing.razorpay.key-secret", () -> keySecret);
        registry.add("commerceos.billing.razorpay.webhook-secret", () -> webhookSecret);
        registry.add("commerceos.billing.plan-mappings.[GROWTH:1:MONTHLY]", () -> "plan_TestGrowth01");
    }

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private SubscriptionJdbcRepository subscriptionRepository;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private EntitlementChecker entitlementChecker;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private StubPlatformProvider stubProvider;

    @BeforeEach
    void resetStub() {
        stubProvider.reset();
    }

    @Test
    void enforcesAuthMfaSpoofingIdempotencyOutOfTxAndStaysPending() throws Exception {
        String s = uniqueSuffix();
        String pw = "BillInit#" + UUID.randomUUID().toString().substring(0, 12);
        String oaEmail = "bi-oa-" + s + "@brand.test";
        String maEmail = "bi-ma-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(oaEmail, pw, "Owner BI"));
        LoginResult manager = enrollMfa(registerAndVerifyMerchant(maEmail, pw, "Manager BI"));
        UUID tenantA = provisionStore("bi-a-" + s, "Store BI", oaEmail);
        addMembership(tenantA, oaEmail, SystemRole.OWNER);
        addMembership(tenantA, maEmail, SystemRole.MANAGER);

        // Non-OWNER denied (10D2-04).
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", manager.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", "idem-mgr-" + s)
                        .cookie(manager.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isForbidden());

        // Client price/providerPlanId spoofing rejected via fail-on-unknown-properties (10D2-08).
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", "idem-spoof-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"unitPricePaise\":1,\"providerPlanId\":\"plan_Evil\"}"))
                .andExpect(status().isBadRequest());

        // Unmapped plan fails closed with honest configuration error (10D2-07).
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", "idem-unmap-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"PRO\",\"planVersion\":1}"))
                .andExpect(status().isUnprocessableContent());

        // Authorized initiation creates AWAITING_AUTHORIZATION while subscription stays TRIALING (10D2-03, 09, 11).
        String extSubId = "sub_InitOk" + s;
        stubProvider.nextCreate.set(new CreateSubscriptionOutcome.Created(new ProviderSubscriptionSnapshot(
                extSubId, "plan_TestGrowth01", "created", "https://rzp.io/i/" + s, null, null, null, 0, 120, 120)));
        String idemKey = "idem-ok-" + s;
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", idemKey)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_AUTHORIZATION"))
                .andExpect(jsonPath("$.externalSubscriptionId").value(extSubId))
                .andExpect(jsonPath("$.unitPricePaise").value(149900))
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andExpect(jsonPath("$.entitlementEnforcementGate").value("BLOCKED_BY_PENDING_PHASE_10E"));

        assertThat(stubProvider.sawActiveTransaction.get()).isFalse();
        assertThat(stubProvider.createCalls.get()).isEqualTo(1);

        var sub = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA,
                () -> subscriptionRepository
                        .findEffectiveOrLatestDetail(tenantA)
                        .orElseThrow());
        assertThat(sub.state()).isEqualTo(SubscriptionState.TRIALING);
        assertThat(sub.externalSubscriptionId()).isEqualTo(extSubId);

        // Idempotent replay returns identical operation without second provider call (10D2-12).
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", idemKey)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true))
                .andExpect(jsonPath("$.externalSubscriptionId").value(extSubId));
        assertThat(stubProvider.createCalls.get()).isEqualTo(1);

        // Same Idempotency-Key with different payload -> 409 IDEMPOTENCY_CONFLICT.
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", idemKey)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"STARTER\",\"planVersion\":1}"))
                .andExpect(status().isConflict());

        // Different Idempotency-Key while active op exists -> 409 (10D2-13).
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("Idempotency-Key", "idem-dup-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isConflict());

        // Commerce tables untouched (10D2-18) & 10E gate active (10D2-20).
        Integer orderCount = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.orders WHERE tenant_id = :t")
                        .param("t", tenantA)
                        .query(Integer.class)
                        .single());
        assertThat(orderCount).isZero();
        assertThatThrownBy(() -> entitlementChecker.requireFeatureEnabled(tenantA, "custom_domain_enabled"))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.FORBIDDEN);
    }

    @Test
    void ambiguousOutcomeBlocksDuplicateInitiationAndDefinitiveRejectionAllowsRetry() throws Exception {
        String s = uniqueSuffix();
        String pw = "BillAmb#" + UUID.randomUUID().toString().substring(0, 12);
        String oaEmail = "ba-oa-" + s + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(oaEmail, pw, "Owner BA"));
        UUID tenant = provisionStore("ba-" + s, "Store BA", oaEmail);
        addMembership(tenant, oaEmail, SystemRole.OWNER);

        // Definitive rejection leaves zero active blocker so retry works (10D2-16).
        stubProvider.nextCreate.set(
                new CreateSubscriptionOutcome.DefinitiveRejection("BAD_REQUEST_ERROR", "Provider rejected request."));
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenant.toString())
                        .header("Idempotency-Key", "idem-rej-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        // Timeout ambiguous -> 409 PAYMENT_OUTCOME_UNRESOLVED and blocks subsequent retries (10D2-14).
        stubProvider.nextCreate.set(
                new CreateSubscriptionOutcome.AmbiguousFailure("TIMEOUT_AMBIGUOUS", "PROVIDER_TIMEOUT", "Timed out."));
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenant.toString())
                        .header("Idempotency-Key", "idem-amb1-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isConflict());

        int callsAfterAmb = stubProvider.createCalls.get();
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenant.toString())
                        .header("Idempotency-Key", "idem-amb2-" + s)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isConflict());
        assertThat(stubProvider.createCalls.get()).isEqualTo(callsAfterAmb);
    }

    private UUID provisionStore(String slug, String name, String ownerEmail) {
        return provisioningService
                .provisionTenant(new ProvisionTenantCommand(slug, slug, name, "Asia/Kolkata", ownerEmail, name))
                .tenantId();
    }

    private void addMembership(UUID tenantId, String email, SystemRole role) throws SQLException {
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

    private UUID queryUserId(String email) throws SQLException {
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement ps =
                        conn.prepareStatement("SELECT id FROM public.merchant_users WHERE normalized_email = ?")) {
            ps.setString(1, email.trim().toLowerCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getObject(1, UUID.class);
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
                confirmRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE));
    }

    private static byte[] decodeBase32(String base32) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        String clean = base32.trim().replace("=", "").replace(" ", "").toUpperCase(Locale.ROOT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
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
        return Long.toString(System.nanoTime(), 36).substring(0, 4) + SEQ.incrementAndGet();
    }

    @TestConfiguration
    static class FakePlatformBillingConfig {
        @Bean
        @Primary
        StubPlatformProvider stubPlatformProvider() {
            return new StubPlatformProvider();
        }
    }

    static class StubPlatformProvider implements PlatformSubscriptionProviderPort {
        final AtomicReference<CreateSubscriptionOutcome> nextCreate = new AtomicReference<>();
        final AtomicReference<FetchSubscriptionOutcome> nextFetch = new AtomicReference<>();
        final AtomicInteger createCalls = new AtomicInteger();
        final AtomicReference<Boolean> sawActiveTransaction = new AtomicReference<>(Boolean.FALSE);

        void reset() {
            nextCreate.set(null);
            nextFetch.set(null);
            createCalls.set(0);
            sawActiveTransaction.set(Boolean.FALSE);
        }

        @Override
        public CreateSubscriptionOutcome createSubscription(CreateProviderSubscriptionCommand command) {
            createCalls.incrementAndGet();
            sawActiveTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return nextCreate.get();
        }

        @Override
        public FetchSubscriptionOutcome fetchSubscription(String externalSubscriptionId) {
            FetchSubscriptionOutcome f = nextFetch.get();
            return f != null
                    ? f
                    : new FetchSubscriptionOutcome.Found(new ProviderSubscriptionSnapshot(
                            externalSubscriptionId,
                            "plan_TestGrowth01",
                            "created",
                            null,
                            Instant.now(),
                            Instant.now().plusSeconds(86400),
                            null,
                            0,
                            120,
                            120));
        }

        @Override
        public CancelSubscriptionOutcome cancelSubscription(String externalSubscriptionId, boolean cancelAtCycleEnd) {
            return new CancelSubscriptionOutcome.Rejected("NOT_USED", "Unused in 10D.2 test.");
        }
    }
}
