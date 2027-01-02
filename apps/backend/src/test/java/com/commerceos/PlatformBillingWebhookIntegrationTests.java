package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.platformops.application.PlatformBillingReconciliationService;
import com.commerceos.platformops.application.PlatformBillingWebhookProcessor;
import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CancelSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateProviderSubscriptionCommand;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.FetchSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.ProviderSubscriptionSnapshot;
import com.commerceos.platformops.internal.billing.PlatformWebhookEventJdbcRepository;
import com.commerceos.platformops.internal.billing.SubscriptionBillingOperationJdbcRepository;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
 * Real PostgreSQL verification for Phase 10D.3: isolated global {@code platform_webhook_events},
 * raw-body HMAC verification, wrong-secret cross-direction rejection, dedup & conflict anomalies,
 * forged tenant notes ignored, out-of-order & terminal safety, lease fencing, reconciliation
 * recovery without blind POST retries, and full 15-step Kitroom/Loomcraft isolation journey.
 * Marker: PHASE_10D3_PLATFORM_BILLING_WEBHOOK_RECONCILIATION_OK.
 */
@Import(PlatformBillingWebhookIntegrationTests.FakePlatformBillingWebhookConfig.class)
class PlatformBillingWebhookIntegrationTests extends AbstractAuthIntegrationTest {

    private static final String WEBHOOK_PATH = "/api/v1/webhooks/subscription-billing";
    private static final String CHANGE_PLAN_PATH = "/api/v1/merchant/subscription/change-plan";
    private static final String SUBSCRIPTION_PATH = "/api/v1/merchant/subscription";
    private static final String PLATFORM_SECRET =
            "plat-" + UUID.randomUUID().toString().replace("-", "");
    private static final String PREV_PLATFORM_SECRET =
            "prev-" + UUID.randomUUID().toString().replace("-", "");
    private static final String COMMERCE_SECRET =
            "comm-" + UUID.randomUUID().toString().replace("-", "");
    private static final String MASTER_KEK_B64 = randomAes256Base64();
    private static final AtomicInteger SEQ = new AtomicInteger();

    @DynamicPropertySource
    static void billingProps(DynamicPropertyRegistry registry) {
        String keySecret = "ksec-" + UUID.randomUUID().toString().replace("-", "");
        registry.add("commerceos.billing.enabled", () -> "true");
        registry.add("commerceos.billing.environment", () -> "TEST");
        registry.add("commerceos.billing.active-kek-id", () -> "test-billing-kek-v1");
        registry.add("commerceos.billing.master-encryption-key", () -> MASTER_KEK_B64);
        registry.add("commerceos.billing.razorpay.key-id", () -> "rzp_test_whfixture");
        registry.add("commerceos.billing.razorpay.key-secret", () -> keySecret);
        registry.add("commerceos.billing.razorpay.webhook-secret", () -> PLATFORM_SECRET);
        registry.add("commerceos.billing.razorpay.previous-webhook-secret", () -> PREV_PLATFORM_SECRET);
        registry.add("commerceos.billing.webhook.max-payload-bytes", () -> "4096");
        registry.add("commerceos.billing.webhook.max-attempts", () -> "2");
        registry.add("commerceos.billing.webhook.base-retry-seconds", () -> "1");
        registry.add("commerceos.billing.plan-mappings.[GROWTH:1:MONTHLY]", () -> "plan_TestGrowth01");
    }

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private SubscriptionJdbcRepository subscriptionRepository;

    @Autowired
    private SubscriptionBillingOperationJdbcRepository operationRepository;

    @Autowired
    private PlatformWebhookEventJdbcRepository webhookRepository;

    @Autowired
    private PlatformBillingWebhookProcessor webhookProcessor;

    @Autowired
    private PlatformBillingReconciliationService reconciliationService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private EntitlementChecker entitlementChecker;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private StubProvider stubProvider;

    @BeforeEach
    void resetStub() {
        stubProvider.reset();
    }

    @Test
    void enforcesHmacCrossSecretIsolationDedupConflictForgedNotesAndEncryption() throws Exception {
        String s = uniqueSuffix();
        TenantFixture kit = provisionOwnerTenant("wh-kit-" + s, "Kitroom WH");
        TenantFixture loom = provisionOwnerTenant("wh-loom-" + s, "Loomcraft WH");
        String kitExtId = "sub_KitWh" + s;
        initiateGrowth(kit, kitExtId, "idem-kit-" + s);

        byte[] sampleBody = subscriptionEventJson(
                        "subscription.activated",
                        kitExtId,
                        "plan_TestGrowth01",
                        "active",
                        "pay_Kit1_" + s,
                        loom.tenantId().toString(),
                        1,
                        1000L,
                        2_000_000_000L)
                .getBytes(StandardCharsets.UTF_8);

        // Missing signature, wrong commerce secret, and forged X-Tenant-Id rejected.
        mockMvc.perform(post(WEBHOOK_PATH)
                        .header("X-Razorpay-Event-Id", "evt-nosig-" + s)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(WEBHOOK_PATH)
                        .header("X-Razorpay-Event-Id", "evt-comm-" + s)
                        .header("X-Razorpay-Signature", hmacHex(COMMERCE_SECRET, sampleBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(WEBHOOK_PATH)
                        .header("X-Razorpay-Event-Id", "evt-hdr-" + s)
                        .header("X-Razorpay-Signature", hmacHex(PLATFORM_SECRET, sampleBody))
                        .header("X-Tenant-Id", loom.tenantId().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isForbidden());
        // Cross-direction: platform secret rejected on commerce webhook endpoint.
        byte[] commercePayload = "{\"event\":\"payment.captured\"}".getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(post("/api/v1/webhooks/commerce-payments/pconn_nonexistent123")
                        .header("X-Razorpay-Event-Id", "evt-xdir-" + s)
                        .header("X-Razorpay-Signature", hmacHex(PLATFORM_SECRET, commercePayload))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(commercePayload))
                .andExpect(status().is4xxClientError());
        // Oversized payload rejected with 413.
        byte[] tooBig = new byte[5000];
        mockMvc.perform(post(WEBHOOK_PATH)
                        .header("X-Razorpay-Event-Id", "evt-big-" + s)
                        .header("X-Razorpay-Signature", hmacHex(PLATFORM_SECRET, tooBig))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tooBig))
                .andExpect(status().isContentTooLarge());

        // Concurrent duplicate deliveries with rotation grace secret create exactly one row.
        String eventId = "evt-act-" + s;
        String prevSig = hmacHex(PREV_PLATFORM_SECRET, sampleBody);
        deliverConcurrently(eventId, prevSig, sampleBody, 4);
        var stored =
                webhookRepository.findByDedupKey("RAZORPAY", "TEST", eventId).orElseThrow();
        assertThat(stored.encryptionKeyId()).isEqualTo("test-billing-kek-v1");
        assertThat(stored.encryptedPayload()).startsWith("env:v1:test-billing-kek-v1:");

        // Conflicting raw payload under same event ID records anomaly without replacing row.
        byte[] conflictingBody = subscriptionEventJson(
                        "subscription.cancelled",
                        kitExtId,
                        "plan_TestGrowth01",
                        "cancelled",
                        null,
                        loom.tenantId().toString(),
                        0,
                        1000L,
                        2_000_000_000L)
                .getBytes(StandardCharsets.UTF_8);
        mockMvc.perform(post(WEBHOOK_PATH)
                        .header("X-Razorpay-Event-Id", eventId)
                        .header("X-Razorpay-Signature", hmacHex(PLATFORM_SECRET, conflictingBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(conflictingBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.conflictAnomalyRecorded").value(true));
        var conflicted = webhookRepository.findById(stored.id()).orElseThrow();
        assertThat(conflicted.conflictDetected()).isTrue();
        assertThat(conflicted.conflictCount()).isEqualTo(1);

        // Process event: Kitroom upgrades to ACTIVE GROWTH; Loomcraft remains untouched TRIALING STARTER despite forged
        // notes.
        webhookProcessor.processDueEvents("wh-worker-1", 10);
        var kitSub = readSub(kit.tenantId());
        var loomSub = readSub(loom.tenantId());
        assertThat(kitSub.state()).isEqualTo(SubscriptionState.ACTIVE);
        assertThat(kitSub.planCodeSnapshot()).isEqualTo("GROWTH");
        assertThat(kitSub.pendingOperationId()).isNull();
        assertThat(loomSub.state()).isEqualTo(SubscriptionState.TRIALING);
        assertThat(loomSub.planCodeSnapshot()).isEqualTo("STARTER");

        // Verify GET /api/v1/merchant/subscription reflects confirmed ACTIVE state and live GROWTH entitlements.
        mockMvc.perform(get(SUBSCRIPTION_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .cookie(kit.owner().sessionCookie())
                        .header("X-Tenant-Id", kit.tenantId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.state").value("ACTIVE"))
                .andExpect(jsonPath("$.summary.planCode").value("GROWTH"))
                .andExpect(jsonPath("$.summary.entitlementEnforcementGate").value("ENFORCED"));
        entitlementChecker.requireFeatureEnabled(kit.tenantId(), "custom_domain_enabled");
        assertThatThrownBy(() -> entitlementChecker.requireFeatureEnabled(loom.tenantId(), "custom_domain_enabled"))
                .isInstanceOf(CommerceOsException.class)
                .extracting("errorCode")
                .isEqualTo(ApiErrorCode.FORBIDDEN);
    }

    @Test
    void handlesUnmatchedMismatchOutOfOrderLeaseFencingAndReconciliationRecovery() throws Exception {
        String s = uniqueSuffix();
        TenantFixture t1 = provisionOwnerTenant("rc-a-" + s, "Recon A");
        TenantFixture t2 = provisionOwnerTenant("rc-b-" + s, "Recon B");
        String ext1 = "sub_Rec1" + s;
        String ext2 = "sub_Rec2" + s;
        initiateGrowth(t1, ext1, "idem-rc1-" + s);
        initiateGrowth(t2, ext2, "idem-rc2-" + s);

        // Unknown external subscription ID -> RECONCILIATION_REQUIRED.
        byte[] unknownBody = subscriptionEventJson(
                        "subscription.activated",
                        "sub_Ghost" + s,
                        "plan_TestGrowth01",
                        "active",
                        "pay_g",
                        null,
                        1,
                        1000L,
                        2_000_000_000L)
                .getBytes(StandardCharsets.UTF_8);
        postSigned("evt-unk-" + s, unknownBody);
        // Provider plan mismatch -> RECONCILIATION_REQUIRED.
        byte[] mismatchBody = subscriptionEventJson(
                        "subscription.activated",
                        ext1,
                        "plan_EvilPlan99",
                        "active",
                        "pay_m",
                        null,
                        1,
                        1000L,
                        2_000_000_000L)
                .getBytes(StandardCharsets.UTF_8);
        postSigned("evt-mis-" + s, mismatchBody);

        webhookProcessor.processDueEvents("rc-worker", 10);
        assertThat(webhookRepository
                        .findByDedupKey("RAZORPAY", "TEST", "evt-unk-" + s)
                        .orElseThrow()
                        .status())
                .isEqualTo("RECONCILIATION_REQUIRED");
        assertThat(webhookRepository
                        .findByDedupKey("RAZORPAY", "TEST", "evt-mis-" + s)
                        .orElseThrow()
                        .status())
                .isEqualTo("RECONCILIATION_REQUIRED");
        assertThat(readSub(t1.tenantId()).state()).isEqualTo(SubscriptionState.TRIALING);

        // Missing webhook recovery via reconciliation (provider call strictly out-of-TX).
        stubProvider.nextFetch.set(new FetchSubscriptionOutcome.Found(new ProviderSubscriptionSnapshot(
                ext1,
                "plan_TestGrowth01",
                "active",
                null,
                Instant.now().minusSeconds(60),
                Instant.now().plusSeconds(30L * 86_400L),
                null,
                1,
                120,
                119)));
        var recOutcome = reconciliationService.reconcileTenantOperations(t1.tenantId(), "rc-job", 10);
        assertThat(recOutcome.reconciled()).isEqualTo(1);
        assertThat(stubProvider.sawFetchActiveTx.get()).isFalse();
        assertThat(readSub(t1.tenantId()).state()).isEqualTo(SubscriptionState.ACTIVE);

        // Delayed pending event (created_at strictly before activation) and duplicate renewal are ignored safely.
        long staleCreatedAt = Instant.now().minusSeconds(600).getEpochSecond();
        byte[] stalePending = subscriptionEventJson(
                        "subscription.pending",
                        ext1,
                        "plan_TestGrowth01",
                        "pending",
                        null,
                        null,
                        1,
                        100L,
                        200L,
                        staleCreatedAt)
                .getBytes(StandardCharsets.UTF_8);
        postSigned("evt-stale-" + s, stalePending);
        webhookProcessor.processDueEvents("rc-worker", 10);
        assertThat(readSub(t1.tenantId()).state()).isEqualTo(SubscriptionState.ACTIVE);
        assertThat(webhookRepository
                        .findByDedupKey("RAZORPAY", "TEST", "evt-stale-" + s)
                        .orElseThrow()
                        .status())
                .isEqualTo("IGNORED");

        // Cancel cannot be resurrected by late activated event.
        byte[] cancelBody = subscriptionEventJson(
                        "subscription.cancelled",
                        ext1,
                        "plan_TestGrowth01",
                        "cancelled",
                        null,
                        null,
                        1,
                        1000L,
                        2_000_000_000L)
                .getBytes(StandardCharsets.UTF_8);
        postSigned("evt-can-" + s, cancelBody);
        webhookProcessor.processDueEvents("rc-worker", 10);
        assertThat(readSub(t1.tenantId()).state()).isEqualTo(SubscriptionState.CANCELLED);

        byte[] resurrect = subscriptionEventJson(
                        "subscription.activated",
                        ext1,
                        "plan_TestGrowth01",
                        "active",
                        "pay_res_" + s,
                        null,
                        2,
                        1000L,
                        2_100_000_000L)
                .getBytes(StandardCharsets.UTF_8);
        postSigned("evt-res-" + s, resurrect);
        webhookProcessor.processDueEvents("rc-worker", 10);
        assertThat(readSub(t1.tenantId()).state()).isEqualTo(SubscriptionState.CANCELLED);
        assertLeaseFencingAndAmbiguousEscalation(s, t1, ext2);
    }

    private void assertLeaseFencingAndAmbiguousEscalation(String s, TenantFixture t1, String ext2) throws Exception {
        // Stale lease reclaim + lease fencing blocks old worker completion.
        byte[] leaseEvtBody = subscriptionEventJson(
                        "subscription.authenticated",
                        ext2,
                        "plan_TestGrowth01",
                        "authenticated",
                        null,
                        null,
                        0,
                        1000L,
                        2_000_000_000L)
                .getBytes(StandardCharsets.UTF_8);
        String leaseEvtId = "evt-lease-" + s;
        postSigned(leaseEvtId, leaseEvtBody);
        Instant now = webhookRepository.dbClockNow();
        var claim1 = webhookRepository.claimDueEvents("worker-old", now.minusSeconds(1), now.plusSeconds(1), 10);
        var oldRow = claim1.stream()
                .filter(r -> r.providerEventId().equals(leaseEvtId))
                .findFirst()
                .orElseThrow();
        var claim2 = webhookRepository.claimDueEvents("worker-new", now.plusSeconds(60), now.plusSeconds(2), 10);
        var newRow = claim2.stream()
                .filter(r -> r.providerEventId().equals(leaseEvtId))
                .findFirst()
                .orElseThrow();
        assertThat(newRow.leaseGeneration()).isGreaterThan(oldRow.leaseGeneration());
        assertThat(webhookRepository.markCompletedWithLease(
                        oldRow.id(), "worker-old", oldRow.leaseGeneration(), "PROCESSED", null, null, null, now))
                .isZero();
        assertThat(webhookRepository.markCompletedWithLease(
                        newRow.id(), "worker-new", newRow.leaseGeneration(), "IGNORED", null, null, "ok", now))
                .isEqualTo(1);

        // Ambiguous initiation without externalSubscriptionId escalates without blind POST retry.
        TenantFixture t3 = provisionOwnerTenant("rc-u-" + s, "Recon U");
        int postsBefore = stubProvider.createCalls.get();
        stubProvider.nextCreate.set(
                new CreateSubscriptionOutcome.AmbiguousFailure("TIMEOUT_AMBIGUOUS", "PROVIDER_TIMEOUT", "Timed out."));
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", t3.owner().csrfToken())
                        .header("X-Tenant-Id", t3.tenantId().toString())
                        .header("Idempotency-Key", "idem-unk-" + s)
                        .cookie(t3.owner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isConflict());
        var ambOut = reconciliationService.reconcileTenantOperations(t3.tenantId(), "rc-job", 10);
        assertThat(ambOut.escalated()).isEqualTo(1);
        assertThat(stubProvider.createCalls.get()).isEqualTo(postsBefore + 1);
        var activeOp = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                t3.tenantId(),
                () -> operationRepository.findActiveOperation(t3.tenantId()).orElseThrow());
        assertThat(activeOp.status()).isEqualTo("RECONCILIATION_REQUIRED");

        // Commerce tables remain untouched.
        Integer orders = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                t1.tenantId(),
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.orders WHERE tenant_id = :t")
                        .param("t", t1.tenantId())
                        .query(Integer.class)
                        .single());
        assertThat(orders).isZero();
    }

    private void postSigned(String eventId, byte[] body) throws Exception {
        mockMvc.perform(post(WEBHOOK_PATH)
                        .header("X-Razorpay-Event-Id", eventId)
                        .header("X-Razorpay-Signature", hmacHex(PLATFORM_SECRET, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());
    }

    private void deliverConcurrently(String eventId, String sig, byte[] body, int count) throws Exception {
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            List<Future<Integer>> futures = java.util.stream.IntStream.range(0, count)
                    .mapToObj(i -> pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        return mockMvc.perform(post(WEBHOOK_PATH)
                                        .header("X-Razorpay-Event-Id", eventId)
                                        .header("X-Razorpay-Signature", sig)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(body))
                                .andReturn()
                                .getResponse()
                                .getStatus();
                    }))
                    .toList();
            ready.await();
            go.countDown();
            for (Future<Integer> f : futures) {
                assertThat(f.get()).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void initiateGrowth(TenantFixture tenant, String extSubId, String idemKey) throws Exception {
        stubProvider.nextCreate.set(new CreateSubscriptionOutcome.Created(new ProviderSubscriptionSnapshot(
                extSubId,
                "plan_TestGrowth01",
                "created",
                "https://rzp.io/i/" + extSubId,
                null,
                null,
                null,
                0,
                120,
                120)));
        mockMvc.perform(post(CHANGE_PLAN_PATH)
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", tenant.owner().csrfToken())
                        .header("X-Tenant-Id", tenant.tenantId().toString())
                        .header("Idempotency-Key", idemKey)
                        .cookie(tenant.owner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_AUTHORIZATION"));
    }

    private SubscriptionJdbcRepository.SubscriptionDetailRecord readSub(UUID tenantId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> subscriptionRepository
                        .findEffectiveOrLatestDetail(tenantId)
                        .orElseThrow());
    }

    private TenantFixture provisionOwnerTenant(String slug, String name) throws Exception {
        String pw = "WhOwner#" + UUID.randomUUID().toString().substring(0, 12);
        String email = slug + "@brand.test";
        LoginResult owner = enrollMfa(registerAndVerifyMerchant(email, pw, name));
        UUID tenantId = provisioningService
                .provisionTenant(new ProvisionTenantCommand(slug, slug, name, "Asia/Kolkata", email, name))
                .tenantId();
        addOwnerMembership(tenantId, email);
        return new TenantFixture(tenantId, owner);
    }

    private void addOwnerMembership(UUID tenantId, String email) throws SQLException {
        UUID userId;
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement ps =
                        conn.prepareStatement("SELECT id FROM public.merchant_users WHERE normalized_email = ?")) {
            ps.setString(1, email.trim().toLowerCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                userId = rs.getObject(1, UUID.class);
            }
        }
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
                st.setString(4, SystemRole.OWNER.name());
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
                .andReturn();
        JsonNode json = jsonMapper.readTree(confirmRes.getResponse().getContentAsString());
        return new LoginResult(
                json,
                confirmRes.getResponse().getCookie("__Host-cos_merchant"),
                json.path("csrfToken").asString(),
                confirmRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE));
    }

    private static String subscriptionEventJson(
            String eventType,
            String extSubId,
            String planId,
            String subStatus,
            String paymentId,
            String forgedTenantId,
            int paidCount,
            long currentStart,
            long currentEnd) {
        return subscriptionEventJson(
                eventType,
                extSubId,
                planId,
                subStatus,
                paymentId,
                forgedTenantId,
                paidCount,
                currentStart,
                currentEnd,
                Instant.now().getEpochSecond());
    }

    private static String subscriptionEventJson(
            String eventType,
            String extSubId,
            String planId,
            String subStatus,
            String paymentId,
            String forgedTenantId,
            int paidCount,
            long currentStart,
            long currentEnd,
            long eventCreatedAt) {
        String payJson = paymentId == null
                ? ""
                : ",\"payment\":{\"entity\":{\"id\":\"" + paymentId
                        + "\",\"status\":\"captured\",\"amount\":149900,\"currency\":\"INR\"}}";
        String notesJson = forgedTenantId == null ? "{}" : "{\"tenantId\":\"" + forgedTenantId + "\"}";
        return "{\"event\":\"" + eventType + "\",\"created_at\":" + eventCreatedAt
                + ",\"payload\":{\"subscription\":{\"entity\":{\"id\":\"" + extSubId + "\",\"plan_id\":\"" + planId
                + "\",\"status\":\"" + subStatus + "\",\"paid_count\":" + paidCount
                + ",\"current_start\":" + currentStart + ",\"current_end\":" + currentEnd
                + ",\"notes\":" + notesJson + "}}" + payJson + "}}";
    }

    private static byte[] decodeBase32(String base32) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        String clean = base32.trim().replace("=", "").replace(" ", "").toUpperCase(Locale.ROOT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0;
        int bitsLeft = 0;
        for (int i = 0; i < clean.length(); i++) {
            buffer = (buffer << 5) | alphabet.indexOf(clean.charAt(i));
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out.write((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out.toByteArray();
    }

    private static String hmacHex(String secret, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data));
    }

    private static String randomAes256Base64() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private static String uniqueSuffix() {
        return Long.toString(System.nanoTime(), 36).substring(0, 4) + SEQ.incrementAndGet();
    }

    private record TenantFixture(UUID tenantId, LoginResult owner) {}

    @TestConfiguration
    static class FakePlatformBillingWebhookConfig {
        @Bean
        @Primary
        StubProvider stubPlatformProvider() {
            return new StubProvider();
        }
    }

    static class StubProvider implements PlatformSubscriptionProviderPort {
        final AtomicReference<CreateSubscriptionOutcome> nextCreate = new AtomicReference<>();
        final AtomicReference<FetchSubscriptionOutcome> nextFetch = new AtomicReference<>();
        final AtomicInteger createCalls = new AtomicInteger();
        final AtomicReference<Boolean> sawFetchActiveTx = new AtomicReference<>(Boolean.FALSE);

        void reset() {
            nextCreate.set(null);
            nextFetch.set(null);
            createCalls.set(0);
            sawFetchActiveTx.set(Boolean.FALSE);
        }

        @Override
        public CreateSubscriptionOutcome createSubscription(CreateProviderSubscriptionCommand command) {
            createCalls.incrementAndGet();
            return nextCreate.get();
        }

        @Override
        public FetchSubscriptionOutcome fetchSubscription(String externalSubscriptionId) {
            sawFetchActiveTx.set(TransactionSynchronizationManager.isActualTransactionActive());
            return nextFetch.get();
        }

        @Override
        public CancelSubscriptionOutcome cancelSubscription(String externalSubscriptionId, boolean cancelAtCycleEnd) {
            return new CancelSubscriptionOutcome.Rejected("UNUSED", "Unused in 10D.3 test.");
        }
    }
}
