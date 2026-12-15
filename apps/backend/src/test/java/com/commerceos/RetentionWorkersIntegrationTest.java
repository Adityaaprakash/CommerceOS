package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.PlatformSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.orders.application.IdempotencyRetentionService;
import com.commerceos.orders.application.OrderIdempotencyPort;
import com.commerceos.platformops.internal.retention.RetentionCoordinator;
import com.commerceos.platformops.internal.retention.RetentionCoordinator.RetentionCycleOutcome;
import com.commerceos.platformops.internal.retention.RetentionProperties;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    RetentionWorkersIntegrationTest.MetricsConfig.class
})
class RetentionWorkersIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7d4B8m4v";
    private static final String MIGRATION_PW = "TestMigPw_7d4R3q7t";
    private static final String RUNTIME_PW = "TestAppPw_7d4J6z2y";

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
        registry.add("commerceos.shipping.master-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.shipping.fake-adapter-enabled", () -> "true");
        registry.add("commerceos.notifications.sender.from-address", () -> "noreply@platform.commerceos.in");
        registry.add("commerceos.notifications.sender.verified", () -> "true");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private RetentionCoordinator retentionCoordinator;

    @Autowired
    private RetentionProperties retentionProperties;

    @Autowired
    private IdempotencyRetentionService idempotencyRetentionService;

    @Autowired
    private OrderIdempotencyPort orderIdempotencyPort;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private MeterRegistry meterRegistry;

    @BeforeEach
    void resetAll() throws Exception {
        suite.resetTransientHarnessState(Instant.parse("2026-12-15T12:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void sessionRetentionCleansExpiredPreservesActiveRefreshableAndRotationFamiliesConcurrently() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("ret.shopper@commerceos.test");
        PlatformSessionFixture ops =
                suite.provisionPlatformOperator("ret.ops@commerceos.test", "OpsRet!2026Strong", "Ops Ret");
        Instant now = suite.clock().instant();
        Instant cutoff = now.minus(retentionProperties.sessionRetention());
        UUID tenantA = s.kitroom().tenantId();

        // Merchant sessions: active, recent revoked tombstone (<30d), expired (>30d), and old revoked sharing active
        // family.
        UUID merchFamily = UUID.randomUUID();
        UUID mActive = insertMerchantSession(
                s.kitroomOwner().userId(), merchFamily, null, now.plusSeconds(600), now.plusSeconds(3600), now);
        UUID mRecentRev = insertMerchantSession(
                s.kitroomOwner().userId(),
                UUID.randomUUID(),
                now.minus(Duration.ofDays(29)),
                now.minus(Duration.ofDays(29)),
                now.minus(Duration.ofDays(29)),
                now.minus(Duration.ofDays(29)));
        UUID mOldSameFamily = insertMerchantSession(
                s.kitroomOwner().userId(),
                merchFamily,
                cutoff.minusSeconds(10),
                cutoff.minusSeconds(10),
                cutoff.minusSeconds(10),
                cutoff.minusSeconds(10));
        UUID mEligible = insertMerchantSession(
                s.kitroomOwner().userId(),
                UUID.randomUUID(),
                null,
                cutoff.minusSeconds(1),
                cutoff.minusSeconds(1),
                cutoff.minusSeconds(1));
        UUID mBoundaryExact =
                insertMerchantSession(s.kitroomOwner().userId(), UUID.randomUUID(), null, cutoff, cutoff, cutoff);

        // Platform sessions + merchant verification tokens.
        UUID pActive = insertPlatformSession(
                ops.userId(), UUID.randomUUID(), null, now.plusSeconds(300), now.plusSeconds(3600), now);
        UUID pEligibleRev = insertPlatformSession(
                ops.userId(),
                UUID.randomUUID(),
                cutoff.minusSeconds(5),
                cutoff.minusSeconds(5),
                cutoff.minusSeconds(5),
                cutoff.minusSeconds(5));
        UUID tokFresh = insertMerchantVerifToken(
                s.kitroomOwner().userId(), now.minus(Duration.ofDays(10)), now.minus(Duration.ofDays(9)), null);
        UUID tokExpiredOld = insertMerchantVerifToken(
                s.kitroomOwner().userId(), cutoff.minusSeconds(60), cutoff.minusSeconds(5), null);

        // Shopper sessions & tokens in Tenant A.
        ShopperSessionFixture shopper = s.kitroomShopper();
        UUID shFamily = UUID.randomUUID();
        UUID shActive = insertShopperSession(
                tenantA, shopper.userId(), shFamily, null, now.plusSeconds(600), now.plusSeconds(7200), now);
        UUID shOldFamilySibling = insertShopperSession(
                tenantA,
                shopper.userId(),
                shFamily,
                cutoff.minusSeconds(30),
                cutoff.minusSeconds(30),
                cutoff.minusSeconds(30),
                cutoff.minusSeconds(30));
        UUID shEligible = insertShopperSession(
                tenantA,
                shopper.userId(),
                UUID.randomUUID(),
                cutoff.minusSeconds(2),
                cutoff.minusSeconds(2),
                cutoff.minusSeconds(2),
                cutoff.minusSeconds(2));
        UUID shTokenOld = insertShopperVerifToken(
                tenantA, shopper.userId(), cutoff.minusSeconds(60), cutoff.minusSeconds(2), cutoff.minusSeconds(2));

        RetentionCycleOutcome outcome = retentionCoordinator.runBoundedCycle();
        assertThat(outcome.executed()).isTrue();
        assertThat(rowExistsGlobal("merchant_sessions", mActive)).isTrue();
        assertThat(rowExistsGlobal("merchant_sessions", mRecentRev)).isTrue();
        assertThat(rowExistsGlobal("merchant_sessions", mOldSameFamily)).isTrue();
        assertThat(rowExistsGlobal("merchant_sessions", mBoundaryExact)).isTrue();
        assertThat(rowExistsGlobal("merchant_sessions", mEligible)).isFalse();
        assertThat(rowExistsGlobal("platform_sessions", pActive)).isTrue();
        assertThat(rowExistsGlobal("platform_sessions", pEligibleRev)).isFalse();
        assertThat(rowExistsGlobal("merchant_verification_tokens", tokFresh)).isTrue();
        assertThat(rowExistsGlobal("merchant_verification_tokens", tokExpiredOld))
                .isFalse();
        assertThat(rowExistsTenant(tenantA, "shopper_sessions", shActive)).isTrue();
        assertThat(rowExistsTenant(tenantA, "shopper_sessions", shOldFamilySibling))
                .isTrue();
        assertThat(rowExistsTenant(tenantA, "shopper_sessions", shEligible)).isFalse();
        assertThat(rowExistsTenant(tenantA, "shopper_verification_tokens", shTokenOld))
                .isFalse();

        // Concurrent refresh (touch/rotate) vs concurrent worker retention sweeps stay safe on PostgreSQL.
        UUID raceExpired1 = insertMerchantSession(
                s.kitroomOwner().userId(),
                UUID.randomUUID(),
                null,
                cutoff.minusSeconds(2),
                cutoff.minusSeconds(2),
                cutoff.minusSeconds(2));
        UUID raceExpired2 = insertShopperSession(
                tenantA,
                shopper.userId(),
                UUID.randomUUID(),
                null,
                cutoff.minusSeconds(2),
                cutoff.minusSeconds(2),
                cutoff.minusSeconds(2));
        List<Callable<Integer>> tasks = List.of(
                () -> {
                    suite.mockMvc()
                            .perform(post("/api/v1/auth/logout")
                                    .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                                    .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                                    .cookie(s.kitroomOwner().sessionCookie()))
                            .andExpect(status().isNoContent());
                    return 1;
                },
                () -> retentionCoordinator.runForTenant(tenantA).sessionsPurged(),
                () -> retentionCoordinator.runBoundedCycle().sessionsPurged());
        suite.runConcurrently(tasks, Duration.ofSeconds(15));
        assertThat(rowExistsGlobal("merchant_sessions", raceExpired1)).isFalse();
        assertThat(rowExistsTenant(tenantA, "shopper_sessions", raceExpired2)).isFalse();
        assertThat(rowExistsGlobal("merchant_sessions", mActive)).isTrue();
    }

    @Test
    void idempotencyRetentionEnforcesSevenDayBoundaryProtectsUnresolvedOperationsAndPreservesDurableDedupe()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("idemp.ret@commerceos.test");
        UUID tenantA = s.kitroom().tenantId();

        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        UUID connId = configurePaymentConnection(tenantA, owner, "acc_ret_pay_1", "synthetic-webhook-sec-1")
                .id();
        Instant now = suite.clock().instant();
        Instant cutoff = now.minus(retentionProperties.idempotencyRetention());
        UUID ordConfirmed = seedOrder(tenantA, "ORD-2026-90001", "CONFIRMED");
        UUID ordPending = seedOrder(tenantA, "ORD-2026-90002", "PENDING_PAYMENT");
        UUID ordForAttempt = seedOrder(tenantA, "ORD-2026-90008", "CONFIRMED");
        UUID ordForRefund = seedOrder(tenantA, "ORD-2026-90009", "CONFIRMED");
        UUID attAmbiguous = seedPaymentAttempt(tenantA, ordForAttempt, "INITIATING", "TIMEOUT_AMBIGUOUS");
        UUID refundSubmitted = seedRefund(tenantA, ordForRefund, connId, "SUBMITTED", "PROVIDER_PENDING");

        // Exact 7d boundary checks + active IN_PROGRESS + unresolved operation protections.
        UUID idJustBefore = insertIdempotencyRecord(
                tenantA, "CHECKOUT", ordConfirmed, "COMPLETED", cutoff.plusSeconds(1), cutoff.plusSeconds(1));
        UUID idExactBoundary = insertIdempotencyRecord(tenantA, "CHECKOUT", ordConfirmed, "COMPLETED", cutoff, cutoff);
        UUID idJustAfter = insertIdempotencyRecord(
                tenantA, "CHECKOUT", ordConfirmed, "COMPLETED", cutoff.minusSeconds(1), cutoff.minusSeconds(1));
        UUID idInProgressOld = insertIdempotencyRecord(
                tenantA, "CHECKOUT", null, "IN_PROGRESS", cutoff.minusSeconds(3600), cutoff.minusSeconds(3600));
        UUID idPendingOrder = insertIdempotencyRecord(
                tenantA, "CHECKOUT", ordPending, "COMPLETED", cutoff.minusSeconds(3600), cutoff.minusSeconds(3600));
        UUID idAmbigAttempt = insertIdempotencyRecord(
                tenantA,
                "INITIATE_PAYMENT",
                attAmbiguous,
                "COMPLETED",
                cutoff.minusSeconds(3600),
                cutoff.minusSeconds(3600));
        UUID idOpenRefund = insertIdempotencyRecord(
                tenantA, "REFUND", refundSubmitted, "COMPLETED", cutoff.minusSeconds(3600), cutoff.minusSeconds(3600));

        // Platform idempotency records: completed old vs IN_PROGRESS old.
        UUID platOld = insertPlatformIdempotency(tenantA, "COMPLETED", cutoff.minusSeconds(10));
        UUID platInProgress = insertPlatformIdempotency(tenantA, "IN_PROGRESS", cutoff.minusSeconds(10));

        RetentionCycleOutcome outcome = retentionCoordinator.runBoundedCycle();
        assertThat(outcome.executed()).isTrue();
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idJustBefore))
                .isTrue();
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idExactBoundary))
                .isTrue();
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idJustAfter)).isFalse();
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idInProgressOld))
                .isTrue();
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idPendingOrder))
                .isTrue();
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idAmbigAttempt))
                .isTrue();
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idOpenRefund))
                .isTrue();
        assertThat(rowExistsGlobal("platform_idempotency_records", platOld)).isFalse();
        assertThat(rowExistsGlobal("platform_idempotency_records", platInProgress))
                .isTrue();

        // Batch-size bounding & concurrent purge + new request race remain consistent.
        UUID b1 = insertIdempotencyRecord(
                tenantA, "CHECKOUT", ordConfirmed, "COMPLETED", cutoff.minusSeconds(100), cutoff.minusSeconds(100));
        UUID b2 = insertIdempotencyRecord(
                tenantA, "CHECKOUT", ordConfirmed, "COMPLETED", cutoff.minusSeconds(90), cutoff.minusSeconds(90));
        UUID b3 = insertIdempotencyRecord(
                tenantA, "CHECKOUT", ordConfirmed, "COMPLETED", cutoff.minusSeconds(80), cutoff.minusSeconds(80));
        int boundedDeleted = idempotencyRetentionService.purgeExpiredForTenant(
                tenantA, now, retentionProperties.idempotencyRetention(), 2);
        assertThat(boundedDeleted).isEqualTo(2);

        List<Callable<Integer>> concurrentPurges = List.of(
                () -> idempotencyRetentionService.purgeExpiredForTenant(
                        tenantA, now, retentionProperties.idempotencyRetention(), 10),
                () -> idempotencyRetentionService.purgeExpiredForTenant(
                        tenantA, now, retentionProperties.idempotencyRetention(), 10),
                () -> {
                    tenantTxExecutor.executeInNewTenantTransaction(tenantA, () -> {
                        var rec = orderIdempotencyPort.beginOrReplay(
                                tenantA,
                                "m:concurrent",
                                "CHECKOUT",
                                repeatHex('a'),
                                repeatHex('b'),
                                now,
                                Duration.ofDays(1));
                        orderIdempotencyPort.markCompleted(tenantA, rec.recordId(), ordConfirmed, now);
                        return null;
                    });
                    return 0;
                });
        List<Integer> results = suite.runConcurrently(concurrentPurges, Duration.ofSeconds(15));
        assertThat(results.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
        assertThat(rowExistsTenant(tenantA, "idempotency_records", b1)).isFalse();
        assertThat(rowExistsTenant(tenantA, "idempotency_records", b2)).isFalse();
        assertThat(rowExistsTenant(tenantA, "idempotency_records", b3)).isFalse();

        // Durable business deduplication survives purge: duplicate payment capture funding still rejected.
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(tenantA, () -> {
                    insertPaymentFundingTx(tenantA, ordConfirmed, connId, "pay_1");
                    insertPaymentFundingTx(tenantA, ordConfirmed, connId, "pay_2");
                    return null;
                }))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void webhookRedactionEnforcesThirtyDayBoundaryProtectsUnresolvedStateAndPreservesDeduplication() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("wh.ret@commerceos.test");
        UUID tenantA = s.kitroom().tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        String paySecret = "wh-pay-ret-" + UUID.randomUUID();
        String shipSecret = "wh-ship-ret-" + UUID.randomUUID();
        ConnectionRef payConn = configurePaymentConnection(tenantA, owner, "acc_ret_wh", paySecret);
        ConnectionRef shipConn = configureShippingConnection(tenantA, owner, shipSecret);

        Instant now = suite.clock().instant();
        Instant cutoff = now.minus(retentionProperties.webhookRedactionRetention());

        // 1. Ingest real signed Razorpay webhook for settled entity -> age >30d -> redacted while preserving hash.
        byte[] payBody = payloadJson("payment.captured", "acc_ret_wh", "order_ret_done", "pay_ret_done");
        UUID payWhEligible = ingestRazorpay(payConn.ref(), "evt_ret_eligible", paySecret, payBody);
        markPaymentWebhookState(tenantA, payWhEligible, "PROCESSED", false, cutoff.minusSeconds(5));

        byte[] payBodyExact = payloadJson("payment.captured", "acc_ret_wh", "order_ret_exact", "pay_ret_exact");
        UUID payWhExact = ingestRazorpay(payConn.ref(), "evt_ret_exact", paySecret, payBodyExact);
        markPaymentWebhookState(tenantA, payWhExact, "PROCESSED", false, cutoff);

        byte[] payBodyUnresolved = payloadJson("payment.captured", "acc_ret_wh", "order_ret_open", "pay_ret_open");
        UUID payWhOpen = ingestRazorpay(payConn.ref(), "evt_ret_open", paySecret, payBodyUnresolved);
        markPaymentWebhookState(tenantA, payWhOpen, "PROCESSED", false, cutoff.minusSeconds(120));
        UUID openOrd = seedOrder(tenantA, "ORD-2026-90003", "CONFIRMED");
        seedPaymentAttemptWithIds(tenantA, openOrd, payConn.id(), "order_ret_open", "pay_ret_open", "PENDING", "NONE");

        byte[] payBodyFail = payloadJson("payment.captured", "acc_ret_wh", "order_ret_fail", "pay_ret_fail");
        UUID payWhFailed = ingestRazorpay(payConn.ref(), "evt_ret_fail", paySecret, payBodyFail);
        markPaymentWebhookState(tenantA, payWhFailed, "FAILED", false, cutoff.minusSeconds(120));

        // 2. Shipping webhooks: terminal DELIVERED shipment -> redacted; active SHIPPED -> preserved.
        UUID termOrd = seedOrder(tenantA, "ORD-2026-90004", "CONFIRMED");
        UUID actOrd = seedOrder(tenantA, "ORD-2026-90005", "CONFIRMED");
        seedShipment(tenantA, termOrd, shipConn.id(), "sr_ship_term", "AWB-TERM", "DELIVERED");
        seedShipment(tenantA, actOrd, shipConn.id(), "sr_ship_act", "AWB-ACT", "SHIPPED");

        byte[] shipTermBody = jsonMapper.writeValueAsBytes(Map.of(
                "awb",
                "AWB-TERM",
                "shipment_id",
                "sr_ship_term",
                "current_status_id",
                7,
                "current_status",
                "Delivered"));
        UUID shipWhEligible = ingestShiprocket(shipConn.ref(), "sh-evt-term", shipSecret, shipTermBody);
        markShippingWebhookState(tenantA, shipWhEligible, "PROCESSED", false, cutoff.minusSeconds(5));

        byte[] shipActBody = jsonMapper.writeValueAsBytes(Map.of(
                "awb",
                "AWB-ACT",
                "shipment_id",
                "sr_ship_act",
                "current_status_id",
                18,
                "current_status",
                "In Transit"));
        UUID shipWhActive = ingestShiprocket(shipConn.ref(), "sh-evt-act", shipSecret, shipActBody);
        markShippingWebhookState(tenantA, shipWhActive, "PROCESSED", false, cutoff.minusSeconds(120));

        String originalPayHash = readWebhookHash(tenantA, "webhook_events", payWhEligible);
        String originalShipHash = readWebhookHash(tenantA, "shipping_webhook_events", shipWhEligible);

        RetentionCycleOutcome outcome = retentionCoordinator.runBoundedCycle();
        assertThat(outcome.paymentWebhooksRedacted()).isEqualTo(1);
        assertThat(outcome.shippingWebhooksRedacted()).isEqualTo(1);
        assertThat(isWebhookRedacted(tenantA, "webhook_events", payWhEligible)).isTrue();
        assertThat(readWebhookHash(tenantA, "webhook_events", payWhEligible)).isEqualTo(originalPayHash);
        assertThat(isWebhookRedacted(tenantA, "webhook_events", payWhExact)).isFalse();
        assertThat(isWebhookRedacted(tenantA, "webhook_events", payWhOpen)).isFalse();
        assertThat(isWebhookRedacted(tenantA, "webhook_events", payWhFailed)).isFalse();
        assertThat(isWebhookRedacted(tenantA, "shipping_webhook_events", shipWhEligible))
                .isTrue();
        assertThat(readWebhookHash(tenantA, "shipping_webhook_events", shipWhEligible))
                .isEqualTo(originalShipHash);
        assertThat(isWebhookRedacted(tenantA, "shipping_webhook_events", shipWhActive))
                .isFalse();

        // Repeated run is idempotent.
        RetentionCycleOutcome repeat = retentionCoordinator.runBoundedCycle();
        assertThat(repeat.paymentWebhooksRedacted()).isZero();
        assertThat(repeat.shippingWebhooksRedacted()).isZero();

        // Post-redaction duplicate webhook returns duplicate=true; modified body still triggers 409
        // IDEMPOTENCY_CONFLICT!
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + payConn.ref())
                        .header("X-Razorpay-Event-Id", "evt_ret_eligible")
                        .header("X-Razorpay-Signature", hmacHex(paySecret, payBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));

        byte[] conflictingPayBody = payloadJson("payment.captured", "acc_ret_wh", "order_ret_done", "pay_ret_TAMPERED");
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + payConn.ref())
                        .header("X-Razorpay-Event-Id", "evt_ret_eligible")
                        .header("X-Razorpay-Signature", hmacHex(paySecret, conflictingPayBody))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(conflictingPayBody))
                .andExpect(status().isConflict());

        suite.mockMvc()
                .perform(post("/api/v1/webhooks/shipping/" + shipConn.ref())
                        .header("X-Shiprocket-Event-Id", "sh-evt-term")
                        .header("x-api-key", shipSecret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(shipTermBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));
    }

    @Test
    void retentionSecurityEnforcesTenantIsolationRollbackRuntimeRestrictionsAndObservability() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("sec.ret@commerceos.test");
        UUID tenantA = s.kitroom().tenantId();
        UUID tenantB = s.loomcraft().tenantId();
        Instant now = suite.clock().instant();
        Instant old = now.minus(Duration.ofDays(40));

        UUID ordA = seedOrder(tenantA, "ORD-2026-90006", "CONFIRMED");
        UUID ordB = seedOrder(tenantB, "ORD-2026-90007", "CONFIRMED");
        UUID idempA = insertIdempotencyRecord(tenantA, "CHECKOUT", ordA, "COMPLETED", old, old);
        UUID idempB = insertIdempotencyRecord(tenantB, "CHECKOUT", ordB, "COMPLETED", old, old);

        // Tenant A purge function fails closed under mismatched Tenant B context and without tenant context.
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(
                        tenantB,
                        () -> jdbcClient
                                .sql(
                                        "SELECT public.purge_expired_tenant_idempotency_records(:tid, CAST(:now AS timestamptz), CAST(:cutoff AS timestamptz), 10)")
                                .param("tid", tenantA)
                                .param("now", utc(now))
                                .param("cutoff", utc(old.plusSeconds(100)))
                                .query(Integer.class)
                                .single()))
                .isInstanceOf(RuntimeException.class);
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idempA)).isTrue();
        assertThat(rowExistsTenant(tenantB, "idempotency_records", idempB)).isTrue();

        // Direct app_runtime DELETE on session/idempotency/webhook tables is denied.
        try (Connection appConn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_runtime", RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            for (String table :
                    List.of("merchant_sessions", "shopper_sessions", "idempotency_records", "webhook_events")) {
                assertThatThrownBy(() -> {
                            try (var st = appConn.createStatement()) {
                                st.executeUpdate("DELETE FROM public." + table);
                            }
                        })
                        .isInstanceOf(SQLException.class);
                appConn.rollback();
            }
        }

        // Transaction rollback atomicity & connection-pool TenantContext cleanup.
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(tenantA, () -> {
                    jdbcClient
                            .sql(
                                    "SELECT public.purge_expired_tenant_idempotency_records(:tid, CAST(:now AS timestamptz), CAST(:cutoff AS timestamptz), 10)")
                            .param("tid", tenantA)
                            .param("now", utc(now))
                            .param("cutoff", utc(now.minus(Duration.ofDays(7))))
                            .query(Integer.class)
                            .single();
                    throw new IllegalStateException("Simulated rollback");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idempA)).isTrue();
        assertThat(TenantContextHolder.currentTenantId()).isEmpty();

        // Executing for Tenant A leaves Tenant B untouched and emits non-PII metrics.
        RetentionCycleOutcome onlyA = retentionCoordinator.runForTenant(tenantA);
        assertThat(onlyA.idempotencyPurged()).isEqualTo(1);
        assertThat(rowExistsTenant(tenantA, "idempotency_records", idempA)).isFalse();
        assertThat(rowExistsTenant(tenantB, "idempotency_records", idempB)).isTrue();
        assertThat(TenantContextHolder.currentTenantId()).isEmpty();
        assertThat(meterRegistry
                        .get("commerceos.retention.idempotency.purged")
                        .counter()
                        .count())
                .isGreaterThanOrEqualTo(1.0);
    }

    private UUID insertMerchantSession(
            UUID userId, UUID family, Instant revokedAt, Instant expiresAt, Instant absExp, Instant lastSeen) {
        UUID id = UUID.randomUUID();
        execGlobalSql(
                """
                INSERT INTO public.merchant_sessions (
                    id, merchant_user_id, token_hash, csrf_token_hash, auth_state,
                    last_seen_at, expires_at, absolute_expires_at, revoked_at,
                    revocation_reason, rotation_family, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'AUTHENTICATED', ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id,
                userId,
                randHex(),
                randHex(),
                utc(lastSeen),
                utc(expiresAt),
                utc(absExp),
                utc(revokedAt),
                revokedAt == null ? null : "LOGOUT",
                family,
                utc(lastSeen),
                utc(lastSeen));
        return id;
    }

    private UUID insertPlatformSession(
            UUID userId, UUID family, Instant revokedAt, Instant expiresAt, Instant absExp, Instant lastSeen) {
        UUID id = UUID.randomUUID();
        execGlobalSql(
                """
                INSERT INTO public.platform_sessions (
                    id, platform_user_id, token_hash, csrf_token_hash, auth_state,
                    last_seen_at, expires_at, absolute_expires_at, revoked_at,
                    revocation_reason, rotation_family, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'AUTHENTICATED', ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id,
                userId,
                randHex(),
                randHex(),
                utc(lastSeen),
                utc(expiresAt),
                utc(absExp),
                utc(revokedAt),
                revokedAt == null ? null : "LOGOUT",
                family,
                utc(lastSeen),
                utc(lastSeen));
        return id;
    }

    private UUID insertMerchantVerifToken(UUID userId, Instant createdAt, Instant expiresAt, Instant consumedAt) {
        UUID id = UUID.randomUUID();
        execGlobalSql("""
                INSERT INTO public.merchant_verification_tokens (
                    id, merchant_user_id, purpose, token_hash, expires_at, consumed_at, created_at
                ) VALUES (?, ?, 'VERIFY_EMAIL', ?, ?, ?, ?)
                """, id, userId, randHex(), utc(expiresAt), utc(consumedAt), utc(createdAt));
        return id;
    }

    private UUID insertShopperSession(
            UUID tenantId,
            UUID userId,
            UUID family,
            Instant revokedAt,
            Instant expiresAt,
            Instant absExp,
            Instant lastSeen) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.shopper_sessions (
                        id, tenant_id, shopper_identity_id, token_hash, csrf_token_hash, auth_state,
                        last_seen_at, expires_at, absolute_expires_at, revoked_at,
                        revocation_reason, rotation_family, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :uid, :th, :ch, 'AUTHENTICATED',
                        :ls, :ex, :ax, :rv, :rr, :fam, :ls, :ls
                    )
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("uid", userId)
                    .param("th", randHex())
                    .param("ch", randHex())
                    .param("ls", utc(lastSeen))
                    .param("ex", utc(expiresAt))
                    .param("ax", utc(absExp))
                    .param("rv", utc(revokedAt))
                    .param("rr", revokedAt == null ? null : "LOGOUT")
                    .param("fam", family)
                    .update();
            return null;
        });
        return id;
    }

    private UUID insertShopperVerifToken(
            UUID tenantId, UUID userId, Instant createdAt, Instant expiresAt, Instant consumedAt) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.shopper_verification_tokens (
                        id, tenant_id, shopper_identity_id, normalized_email, purpose,
                        token_hash, expires_at, consumed_at, created_at
                    ) VALUES (:id, :tid, :uid, 'sh@example.com', 'VERIFY_EMAIL', :th, :ex, :con, :cr)
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("uid", userId)
                    .param("th", randHex())
                    .param("ex", utc(expiresAt))
                    .param("con", utc(consumedAt))
                    .param("cr", utc(createdAt))
                    .update();
            return null;
        });
        return id;
    }

    private UUID insertIdempotencyRecord(
            UUID tenantId, String op, UUID resourceId, String state, Instant createdAt, Instant updatedAt) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.idempotency_records (
                        id, tenant_id, actor_scope, operation, key_hash, request_hash,
                        resource_id, response_state, expires_at, created_at, updated_at
                    ) VALUES (
                        :id, :tid, 'shopper:1', :op, :kh, :rh, :resId, :state, :exp, :cr, :up
                    )
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("op", op)
                    .param("kh", randHex())
                    .param("rh", randHex())
                    .param("resId", resourceId)
                    .param("state", state)
                    .param("exp", utc(createdAt.plus(Duration.ofHours(24))))
                    .param("cr", utc(createdAt))
                    .param("up", utc(updatedAt))
                    .update();
            return null;
        });
        return id;
    }

    private UUID insertPlatformIdempotency(UUID resourceId, String state, Instant createdAt) throws SQLException {
        UUID id = UUID.randomUUID();
        execGlobalSql(
                """
                INSERT INTO public.platform_idempotency_records (
                    id, actor_scope, operation, key_hash, request_hash, resource_id,
                    response_state, expires_at, created_at
                ) VALUES (?, 'platform:1', 'PROVISION_TENANT', ?, ?, ?, ?, ?, ?)
                """,
                id,
                randHex(),
                randHex(),
                resourceId,
                state,
                utc(createdAt.plus(Duration.ofHours(24))),
                utc(createdAt));
        return id;
    }

    private UUID seedOrder(UUID tenantId, String num, String status) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.orders (
                        id, tenant_id, display_number, payment_method, contact_snapshot, address_snapshot,
                        policy_snapshot, currency, subtotal_paise, discount_paise, shipping_paise,
                        shipping_discount_paise, cod_fee_paise, taxable_paise, cgst_paise, sgst_paise,
                        utgst_paise, igst_paise, tax_paise, grand_total_paise, status, version, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :num, 'PREPAID', '{"email":"s@example.com"}'::jsonb, '{"postalCode":"560001"}'::jsonb,
                        '{}'::jsonb, 'INR', 10000, 0, 0, 0, 0, 10000, 0, 0, 0, 0, 0, 10000, :status, 1, now(), now()
                    )
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("num", num)
                    .param("status", status)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedPaymentAttempt(UUID tenantId, UUID orderId, String state, String uncertainty) {
        UUID connId = suite.executeInTrustedTenantTx(
                        tenantId,
                        () -> jdbcClient
                                .sql("SELECT id FROM public.payment_connections WHERE tenant_id = :t LIMIT 1")
                                .param("t", tenantId)
                                .query(UUID.class)
                                .optional())
                .orElseGet(() -> {
                    try {
                        return configurePaymentConnection(
                                        tenantId,
                                        suite.stepUpMerchant(suite.registerAndVerifyMerchant(
                                                "p." + UUID.randomUUID() + "@kitroom.in", "Merch!2026Strong", "M")),
                                        "acc_seed_"
                                                + UUID.randomUUID().toString().substring(0, 6),
                                        "synthetic-sec-" + UUID.randomUUID())
                                .id();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
        return seedPaymentAttemptWithIds(
                tenantId,
                orderId,
                connId,
                "ord_att_" + UUID.randomUUID(),
                "pay_att_" + UUID.randomUUID(),
                state,
                uncertainty);
    }

    private UUID seedPaymentAttemptWithIds(
            UUID tenantId,
            UUID orderId,
            UUID connId,
            String provOrder,
            String provPay,
            String state,
            String uncertainty) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.payment_attempts (
                        id, tenant_id, order_id, connection_id, connection_ref, credential_version, provider, mode,
                        expected_external_account_id, attempt_number, local_operation_key, request_hash,
                        provider_order_id, provider_payment_id, state, outcome_uncertainty, lease_owner, lease_until,
                        expected_amount_paise, expires_at, version, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :oid, :cid,
                        (SELECT connection_ref FROM public.payment_connections WHERE id = :cid),
                        1, 'RAZORPAY', 'TEST', 'acc_ret', 1, :opKey, :rh,
                        :po, :pp, :state, :unc,
                        CASE WHEN :state = 'INITIATING' THEN 'lease-ret-1' ELSE NULL END,
                        CASE WHEN :state = 'INITIATING' THEN now() + interval '5 minutes' ELSE NULL END,
                        10000, now() + interval '1 hour', 1, now(), now()
                    )
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("cid", connId)
                    .param("opKey", "op_" + id.toString().substring(0, 12))
                    .param("rh", randHex())
                    .param("po", provOrder)
                    .param("pp", provPay)
                    .param("state", state)
                    .param("unc", uncertainty)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedRefund(UUID tenantId, UUID orderId, UUID connId, String status, String stage) {
        UUID id = UUID.randomUUID();
        UUID txId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.payment_transactions (
                        id, tenant_id, order_id, connection_id, expected_external_account_id, mode, provider,
                        provider_order_id, provider_payment_id, type, amount_paise, provider_state,
                        signature_verified, authoritative_source, commercial_status, occurred_at, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :oid, :cid, 'acc_ret_pay_1', 'TEST', 'RAZORPAY', :po, :pp,
                        'CAPTURE', 10000, 'captured', true, 'WEBHOOK', 'CONFIRMED_ORDER', now(), now(), now()
                    )
                    """)
                    .param("id", txId)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("cid", connId)
                    .param("po", "ord_rf_" + id.toString().substring(0, 8))
                    .param("pp", "pay_rf_" + id.toString().substring(0, 8))
                    .update();
            jdbcClient
                    .sql("""
                    INSERT INTO public.refunds (
                        id, tenant_id, order_id, payment_transaction_id, refund_channel, operation_key,
                        amount_paise, status, execution_stage, outcome_uncertainty, reason_code, reason,
                        initiated_by, version, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :oid, :ptx, 'GATEWAY', :opKey, 5000, :status, :stage, 'NONE',
                        'CUSTOMER_REQUEST', 'Retention guard check', 'm-1', 1, now(), now()
                    )
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("ptx", txId)
                    .param("opKey", "rf_" + id)
                    .param("status", status)
                    .param("stage", stage)
                    .update();
            return null;
        });
        return id;
    }

    private void insertPaymentFundingTx(UUID tenantId, UUID orderId, UUID connId, String provPayId) {
        jdbcClient
                .sql("""
                INSERT INTO public.payment_transactions (
                    id, tenant_id, order_id, connection_id, expected_external_account_id, mode, provider,
                    provider_order_id, provider_payment_id, type, amount_paise, provider_state,
                    signature_verified, authoritative_source, commercial_status, occurred_at, created_at, updated_at
                ) VALUES (
                    :id, :tid, :oid, :cid, 'acc_ret_pay_1', 'TEST', 'RAZORPAY', 'ord_x', :pp,
                    'CAPTURE', 10000, 'captured', true, 'WEBHOOK', 'CONFIRMED_ORDER', now(), now(), now()
                )
                """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("oid", orderId)
                .param("cid", connId)
                .param("pp", provPayId)
                .update();
    }

    private void seedShipment(
            UUID tenantId, UUID orderId, UUID shipConnId, String provShipId, String awb, String state) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            UUID originLocId = jdbcClient
                    .sql("SELECT id FROM public.stock_locations WHERE tenant_id = :t ORDER BY created_at LIMIT 1")
                    .param("t", tenantId)
                    .query(UUID.class)
                    .optional()
                    .orElseGet(() -> {
                        UUID locId = UUID.randomUUID();
                        jdbcClient
                                .sql("""
                                INSERT INTO public.stock_locations (
                                    id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                                    country_code, active, version, created_at, updated_at
                                ) VALUES (
                                    :id, :tid, 'wh-ret', 'Retention WH', '1 MG Road', 'Bengaluru', 'KA', '560001',
                                    'IN', true, 1, now(), now()
                                )
                                """)
                                .param("id", locId)
                                .param("tid", tenantId)
                                .update();
                        return locId;
                    });
            jdbcClient
                    .sql("""
                    INSERT INTO public.shipments (
                        id, tenant_id, order_id, origin_location_id, shipping_connection_id, provider,
                        provider_shipment_id, carrier, tracking_number, state, operation_key, address_snapshot,
                        charge_paise, created_by, packed_by, packed_at, dispatched_by, shipped_at,
                        delivered_by, delivered_at, version, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :oid, :loc, :cid, 'SHIPROCKET', :ps, 'Shiprocket', :awb, :st, :op,
                        '{"postalCode":"560001"}'::jsonb, 0, 'm-1', 'm-1', now(), 'm-1', now(),
                        CASE WHEN :st = 'DELIVERED' THEN 'm-1' ELSE NULL END,
                        CASE WHEN :st = 'DELIVERED' THEN now() ELSE NULL END,
                        1, now(), now()
                    )
                    """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("loc", originLocId)
                    .param("cid", shipConnId)
                    .param("ps", provShipId)
                    .param("awb", awb)
                    .param("st", state)
                    .param("op", "sh-" + UUID.randomUUID())
                    .update();
            return null;
        });
    }

    private ConnectionRef configurePaymentConnection(
            UUID tenantId, MerchantSessionFixture owner, String accountId, String webhookSecret) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(merchantPut(owner, tenantId, "/api/v1/merchant/integrations/payments")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "provider",
                                "RAZORPAY",
                                "mode",
                                "TEST",
                                "externalAccountId",
                                accountId,
                                "keyId",
                                "rzp_test_"
                                        + UUID.randomUUID()
                                                .toString()
                                                .replace("-", "")
                                                .substring(0, 12),
                                "keySecret",
                                "synthetic-sec-" + UUID.randomUUID(),
                                "webhookSecret",
                                webhookSecret))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return new ConnectionRef(
                UUID.fromString(json.path("id").asString()),
                json.path("connectionRef").asString());
    }

    private ConnectionRef configureShippingConnection(UUID tenantId, MerchantSessionFixture owner, String webhookSecret)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(merchantPut(owner, tenantId, "/api/v1/merchant/integrations/shipping")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "provider", "SHIPROCKET",
                                "mode", "TEST",
                                "externalAccountId", "sr_acct_ret",
                                "pickupLocationName", "Bengaluru Main",
                                "apiEmail", "ret@kitroom.in",
                                "apiPassword", "synthetic-sr-" + UUID.randomUUID(),
                                "webhookSecret", webhookSecret))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return new ConnectionRef(
                UUID.fromString(json.path("id").asString()),
                json.path("connectionRef").asString());
    }

    private MockHttpServletRequestBuilder merchantPut(MerchantSessionFixture owner, UUID tenantId, String path) {
        return put(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-CSRF-Token", owner.csrfToken())
                .cookie(owner.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON);
    }

    private UUID ingestRazorpay(String connRef, String evtId, String secret, byte[] body) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connRef)
                        .header("X-Razorpay-Event-Id", evtId)
                        .header("X-Razorpay-Signature", hmacHex(secret, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("webhookEventId")
                .asString());
    }

    private UUID ingestShiprocket(String connRef, String evtId, String secret, byte[] body) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/webhooks/shipping/" + connRef)
                        .header("X-Shiprocket-Event-Id", evtId)
                        .header("x-api-key", secret)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("webhookEventId")
                .asString());
    }

    private void markPaymentWebhookState(UUID tenantId, UUID id, String status, boolean conflict, Instant ts) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.webhook_events SET status = :st, conflict_detected = :cf, received_at = :ts, processed_at = :ts, created_at = :ts, updated_at = :ts WHERE tenant_id = :t AND id = :id")
                    .param("st", status)
                    .param("cf", conflict)
                    .param("ts", utc(ts))
                    .param("t", tenantId)
                    .param("id", id)
                    .update();
            return null;
        });
    }

    private void markShippingWebhookState(UUID tenantId, UUID id, String status, boolean conflict, Instant ts) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_webhook_events SET status = :st, conflict_detected = :cf, received_at = :ts, processed_at = :ts, created_at = :ts, updated_at = :ts WHERE tenant_id = :t AND id = :id")
                    .param("st", status)
                    .param("cf", conflict)
                    .param("ts", utc(ts))
                    .param("t", tenantId)
                    .param("id", id)
                    .update();
            return null;
        });
    }

    private String readWebhookHash(UUID tenantId, String table, UUID id) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT payload_hash FROM public." + table + " WHERE tenant_id = :t AND id = :id")
                        .param("t", tenantId)
                        .param("id", id)
                        .query(String.class)
                        .single());
    }

    private boolean isWebhookRedacted(UUID tenantId, String table, UUID id) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> Boolean.TRUE.equals(jdbcClient
                        .sql("SELECT payload_redacted_at IS NOT NULL AND encrypted_payload IS NULL FROM public." + table
                                + " WHERE tenant_id = :t AND id = :id")
                        .param("t", tenantId)
                        .param("id", id)
                        .query(Boolean.class)
                        .single()));
    }

    private boolean rowExistsTenant(UUID tenantId, String table, UUID id) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                                .sql("SELECT count(*) FROM public." + table + " WHERE tenant_id = :t AND id = :id")
                                .param("t", tenantId)
                                .param("id", id)
                                .query(Integer.class)
                                .single()
                        > 0);
    }

    private boolean rowExistsGlobal(String table, UUID id) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM public." + table + " WHERE id = ?")) {
            ps.setObject(1, id);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1) > 0;
            }
        }
    }

    private void execGlobalSql(String sql, Object... args) {
        try (Connection c = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] payloadJson(String evtType, String acct, String orderId, String payId) throws Exception {
        return jsonMapper.writeValueAsBytes(Map.of(
                "event",
                evtType,
                "account_id",
                acct,
                "created_at",
                1765120000L,
                "payload",
                Map.of(
                        "payment",
                        Map.of(
                                "entity",
                                Map.of(
                                        "id",
                                        payId,
                                        "order_id",
                                        orderId,
                                        "amount",
                                        10000,
                                        "currency",
                                        "INR",
                                        "status",
                                        "captured",
                                        "captured",
                                        true)))));
    }

    private static String hmacHex(String secret, byte[] raw) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(raw));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static String randHex() {
        return UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
    }

    private static String repeatHex(char ch) {
        return String.valueOf(ch).repeat(64);
    }

    private record ConnectionRef(UUID id, String ref) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class MetricsConfig {

        @Bean
        @Primary
        SimpleMeterRegistry retentionMeterRegistry() {
            return new SimpleMeterRegistry();
        }
    }
}
