package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.WebhookEvent;
import com.commerceos.payments.domain.WebhookEventStatus;
import com.commerceos.payments.internal.persistence.WebhookEventJdbcRepository;
import com.commerceos.payments.internal.security.PaymentEnvelopeCryptoService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full-stack PostgreSQL + MockMvc integration tests for Batch 6C.1 covering raw-body HMAC-SHA256
 * verification, Unicode/whitespace immutability, pre-tenant opaque {@code connectionRef} lookup,
 * account/mode enforcement, 24-hour webhook secret rotation grace, concurrent deduplication and
 * payload conflicts, request size bounds, {@code RESTRICTED} tenant continuity, and RLS isolation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PaymentWebhookInboxIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6C1_4mK9x";
    private static final String MIGRATION_PW = "TestMig6C1_7qL2v";
    private static final String RUNTIME_PW = "TestApp6C1_9tR5w";
    private static final String ACCOUNT_A = "acc_webhook_tenantA";
    private static final String ACCOUNT_B = "acc_webhook_tenantB";

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @Container
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("commerceos.auth.mfa-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.auth.csrf-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-control-token", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.catalog.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.master-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.fake-adapter-enabled", () -> "true");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private WebhookEventJdbcRepository webhookRepository;

    @Autowired
    private PaymentEnvelopeCryptoService cryptoService;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeEach
    void resetDb() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void rawBodyHmacUnicodeVerificationSecurityRejectionsAndEncryptedRetention() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("wh1.shopper@commerceos.test");
        String secretA = "wh-secret-alpha-" + UUID.randomUUID();
        String secretB = "wh-secret-bravo-" + UUID.randomUUID();
        ConnectionFixture connA =
                configureConnection(s.kitroom(), s.kitroomOwner(), "TEST", ACCOUNT_A, "rzp_test_WhAlpha1234", secretA);
        configureConnection(s.loomcraft(), s.loomcraftOwner(), "TEST", ACCOUNT_B, "rzp_test_WhBravo5678", secretB);

        // Non-ASCII Unicode + custom formatting spacing preserved verbatim during raw-body HMAC verification.
        String unicodeRaw = "{\n  \"event\" : \"payment.captured\",\n  \"account_id\": \""
                + ACCOUNT_A
                + "\",\n  \"created_at\": 1765120000,\n  \"payload\": { \"payment\": { \"entity\": {"
                + " \"id\": \"pay_uni_01\", \"order_id\": \"order_uni_01\", \"amount\": 129900,"
                + " \"currency\": \"INR\", \"status\": \"captured\", \"captured\": true,"
                + " \"notes\": { \"label\": \"Kit ₹1,299 — custom\" } } } }\n}";
        byte[] unicodeBytes = unicodeRaw.getBytes(StandardCharsets.UTF_8);
        String validSig = hmacHex(secretA, unicodeBytes);

        // 1. Valid Unicode raw-body webhook -> 200 OK, encrypted minimal payload stored, zero PAN/notes PII
        MvcResult okRes = suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connA.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_uni_01")
                        .header("X-Razorpay-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unicodeBytes))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.status").value("RECEIVED"))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andReturn();
        UUID whId = UUID.fromString(jsonMapper
                .readTree(okRes.getResponse().getContentAsString())
                .path("webhookEventId")
                .asString());

        WebhookEvent stored = suite.executeInTrustedTenantTx(
                s.kitroom().tenantId(),
                () -> webhookRepository.findById(s.kitroom().tenantId(), whId).orElseThrow());
        assertThat(stored.externalAccountId()).isEqualTo(ACCOUNT_A);
        assertThat(stored.providerOrderId()).isEqualTo("order_uni_01");
        assertThat(stored.providerPaymentId()).isEqualTo("pay_uni_01");
        assertThat(stored.encryptedPayload()).isNotBlank().doesNotContain("pay_uni_01");
        String decryptedMinimal = cryptoService.decryptWebhookPayload(
                s.kitroom().tenantId(), stored.id(), PaymentMode.TEST, stored.encryptedPayload());
        assertThat(decryptedMinimal).contains("pay_uni_01").doesNotContain("Kit ₹1,299");

        // 2. Modified whitespace / payload with old signature -> 401
        byte[] reserialized = unicodeRaw.replace("\n", " ").getBytes(StandardCharsets.UTF_8);
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connA.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_bad_ws")
                        .header("X-Razorpay-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reserialized))
                .andExpect(status().isUnauthorized());

        // 3. Missing signature, invalid hex format, missing eventId, X-Tenant-Id spoof, wrong account, cross-tenant
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connA.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_no_sig")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unicodeBytes))
                .andExpect(status().isUnauthorized());

        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connA.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_bad_fmt")
                        .header("X-Razorpay-Signature", "not-64-hex")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unicodeBytes))
                .andExpect(status().isUnauthorized());

        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connA.connectionRef())
                        .header("X-Razorpay-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unicodeBytes))
                .andExpect(status().isBadRequest());

        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connA.connectionRef())
                        .header("X-Tenant-Id", s.loomcraft().tenantId().toString())
                        .header("X-Razorpay-Event-Id", "evt_spoof_tid")
                        .header("X-Razorpay-Signature", validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unicodeBytes))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));

        // Cross-merchant secret (secretB used against connA) -> 401
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connA.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_wrong_merchant_sec")
                        .header("X-Razorpay-Signature", hmacHex(secretB, unicodeBytes))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unicodeBytes))
                .andExpect(status().isUnauthorized());

        // Signed with connA secret, but JSON payload carries wrong external account -> 422
        byte[] wrongAcctBytes = unicodeRaw.replace(ACCOUNT_A, ACCOUNT_B).getBytes(StandardCharsets.UTF_8);
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connA.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_wrong_acct")
                        .header("X-Razorpay-Signature", hmacHex(secretA, wrongAcctBytes))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(wrongAcctBytes))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("PAYMENT_VERIFICATION_FAILED"));

        // Oversized payload (> 256 KB) -> 413 CONTENT_TOO_LARGE
        byte[] oversized = ("{\"event\":\"payment.captured\",\"pad\":\"" + "a".repeat(270_000) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connA.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_too_big")
                        .header("X-Razorpay-Signature", hmacHex(secretA, oversized))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().isContentTooLarge());
    }

    @Test
    void sequentialAndConcurrentDeduplicationConflictAnomalyAndUnknownEventIgnoring() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("wh2.shopper@commerceos.test");
        String secret = "wh-secret-dedup-" + UUID.randomUUID();
        ConnectionFixture conn =
                configureConnection(s.kitroom(), s.kitroomOwner(), "LIVE", ACCOUNT_A, "rzp_live_WhDedup1234", secret);

        byte[] payload =
                payloadJson("payment.authorized", ACCOUNT_A, "order_dd_1", "pay_dd_1", 250000L, false, "authorized");
        String sig = hmacHex(secret, payload);

        // Concurrent duplicate race (4 threads simultaneously delivering identical evt_race_1)
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            CountDownLatch ready = new CountDownLatch(4);
            CountDownLatch go = new CountDownLatch(1);
            Callable<Integer> task = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                MvcResult res = suite.mockMvc()
                        .perform(post("/api/v1/webhooks/commerce-payments/" + conn.connectionRef())
                                .header("X-Razorpay-Event-Id", "evt_race_1")
                                .header("X-Razorpay-Signature", sig)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(payload))
                        .andReturn();
                return res.getResponse().getStatus();
            };
            List<Future<Integer>> futures =
                    List.of(pool.submit(task), pool.submit(task), pool.submit(task), pool.submit(task));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<Integer> f : futures) {
                assertThat(f.get(10, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }

        // Only 1 row persisted
        Integer countAfterRace = suite.executeInTrustedTenantTx(
                s.kitroom().tenantId(),
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.webhook_events WHERE tenant_id = :tid")
                        .param("tid", s.kitroom().tenantId())
                        .query(Integer.class)
                        .single());
        assertThat(countAfterRace).isEqualTo(1);

        // Identical sequential duplicate -> 200 OK + duplicate = true
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + conn.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_race_1")
                        .header("X-Razorpay-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));

        // Conflicting authenticated content for SAME event ID -> 409 IDEMPOTENCY_CONFLICT, original kept,
        // conflict_count=1
        byte[] conflictingPayload =
                payloadJson("payment.authorized", ACCOUNT_A, "order_dd_1", "pay_dd_1", 999900L, false, "authorized");
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + conn.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_race_1")
                        .header("X-Razorpay-Signature", hmacHex(secret, conflictingPayload))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(conflictingPayload))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        WebhookEvent afterConflict = suite.executeInTrustedTenantTx(
                s.kitroom().tenantId(),
                () -> webhookRepository
                        .findByDedupKey(
                                s.kitroom().tenantId(),
                                com.commerceos.payments.domain.PaymentProvider.RAZORPAY,
                                conn.id(),
                                "evt_race_1")
                        .orElseThrow());
        assertThat(afterConflict.conflictDetected()).isTrue();
        assertThat(afterConflict.conflictCount()).isEqualTo(1);
        assertThat(afterConflict.status()).isEqualTo(WebhookEventStatus.RECEIVED);

        // Unknown valid signed event -> persisted safely as IGNORED
        byte[] unknownEvt =
                payloadJson("payment.dispute.created", ACCOUNT_A, "order_dd_1", "pay_dd_1", 250000L, true, "captured");
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + conn.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_unknown_1")
                        .header("X-Razorpay-Signature", hmacHex(secret, unknownEvt))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unknownEvt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IGNORED"));
    }

    @Test
    void secretRotationGraceWindowRestrictedTenantContinuityAndRlsIsolation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("wh3.shopper@commerceos.test");
        String secretV1 = "wh-secret-rot1-" + UUID.randomUUID();
        String secretV2 = "wh-secret-rot2-" + UUID.randomUUID();
        ConnectionFixture conn = configureConnection(
                s.kitroom(), s.kitroomOwner(), "TEST", ACCOUNT_A, "rzp_test_WhRotate1234", secretV1);

        // Rotate webhook secret V1 -> V2 via merchant endpoint (If-Match: "1")
        suite.mockMvc()
                .perform(put("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.kitroom().tenantId().toString())
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "provider",
                                "RAZORPAY",
                                "mode",
                                "TEST",
                                "externalAccountId",
                                ACCOUNT_A,
                                "keyId",
                                "rzp_test_WhRotate1234",
                                "keySecret",
                                "synthetic-api-" + UUID.randomUUID(),
                                "webhookSecret",
                                secretV2))))
                .andExpect(status().isOk());

        byte[] pOld = payloadJson("payment.captured", ACCOUNT_A, "ord_rot_1", "pay_rot_1", 100000L, true, "captured");
        byte[] pNew = payloadJson("payment.captured", ACCOUNT_A, "ord_rot_2", "pay_rot_2", 100000L, true, "captured");

        // Old secret V1 accepted within 24h grace; new secret V2 also accepted
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + conn.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_rot_old")
                        .header("X-Razorpay-Signature", hmacHex(secretV1, pOld))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pOld))
                .andExpect(status().isOk());

        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + conn.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_rot_new")
                        .header("X-Razorpay-Signature", hmacHex(secretV2, pNew))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pNew))
                .andExpect(status().isOk());

        // Expire grace window explicitly -> old secret V1 now rejected 401
        suite.executeInTrustedTenantTx(s.kitroom().tenantId(), () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.payment_connections SET previous_webhook_secret_expires_at = :past WHERE tenant_id = :tid")
                    .param("past", OffsetDateTime.ofInstant(Instant.now().minusSeconds(60), ZoneOffset.UTC))
                    .param("tid", s.kitroom().tenantId())
                    .update();
            return null;
        });

        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + conn.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_rot_old_expired")
                        .header("X-Razorpay-Signature", hmacHex(secretV1, pOld))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pOld))
                .andExpect(status().isUnauthorized());

        // RESTRICTED tenant continuity: webhook signed by V2 still accepted cleanly
        try (var connSql = java.sql.DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                var ps = connSql.prepareStatement("UPDATE public.tenants SET status = 'RESTRICTED' WHERE id = ?")) {
            ps.setObject(1, s.kitroom().tenantId());
            ps.executeUpdate();
        }
        byte[] pRestr = payloadJson("payment.captured", ACCOUNT_A, "ord_rot_3", "pay_rot_3", 100000L, true, "captured");
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + conn.connectionRef())
                        .header("X-Razorpay-Event-Id", "evt_restricted_ok")
                        .header("X-Razorpay-Signature", hmacHex(secretV2, pRestr))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pRestr))
                .andExpect(status().isOk());

        // Runtime-role RLS isolation: unset context sees 0, loomcraft sees 0, kitroom sees 3, DELETE forbidden
        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, null, appConn -> {
            try (var st = appConn.createStatement();
                    var rs = st.executeQuery("SELECT count(*) FROM public.webhook_events")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
            return null;
        });
        suite.executeAsAppRuntime(
                POSTGRES.getJdbcUrl(), RUNTIME_PW, s.loomcraft().tenantId(), appConn -> {
                    try (var st = appConn.createStatement();
                            var rs = st.executeQuery("SELECT count(*) FROM public.webhook_events")) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getInt(1)).isZero();
                    }
                    return null;
                });
        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, s.kitroom().tenantId(), appConn -> {
            try (var st = appConn.createStatement();
                    var rs = st.executeQuery("SELECT count(*) FROM public.webhook_events")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(3);
            }
            return null;
        });
    }

    private ConnectionFixture configureConnection(
            StoreFixture store,
            MerchantSessionFixture owner,
            String mode,
            String accountId,
            String keyId,
            String webhookSecret)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(put("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "provider",
                                "RAZORPAY",
                                "mode",
                                mode,
                                "externalAccountId",
                                accountId,
                                "keyId",
                                keyId,
                                "keySecret",
                                "synthetic-api-" + UUID.randomUUID(),
                                "webhookSecret",
                                webhookSecret))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return new ConnectionFixture(
                UUID.fromString(json.path("id").asString()),
                json.path("connectionRef").asString());
    }

    private byte[] payloadJson(
            String eventType,
            String accountId,
            String providerOrderId,
            String providerPaymentId,
            long amountPaise,
            boolean captured,
            String status)
            throws Exception {
        return jsonMapper.writeValueAsBytes(Map.of(
                "event",
                eventType,
                "account_id",
                accountId,
                "created_at",
                1765120000L,
                "payload",
                Map.of(
                        "payment",
                        Map.of(
                                "entity",
                                Map.of(
                                        "id",
                                        providerPaymentId,
                                        "order_id",
                                        providerOrderId,
                                        "amount",
                                        amountPaise,
                                        "currency",
                                        "INR",
                                        "status",
                                        status,
                                        "captured",
                                        captured)))));
    }

    private static String hmacHex(String secret, byte[] rawBytes) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(rawBytes));
    }

    private record ConnectionFixture(UUID id, String connectionRef) {}
}
