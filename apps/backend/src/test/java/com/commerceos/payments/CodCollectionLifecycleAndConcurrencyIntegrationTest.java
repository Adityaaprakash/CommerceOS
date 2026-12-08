package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.CommerceOsApplication;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.CodCollectionPort;
import com.commerceos.payments.application.CodCollectionPort.CodCollectionDetail;
import com.commerceos.payments.application.CodCollectionPort.CodCollectionPage;
import com.commerceos.payments.application.CodCollectionPort.CreateDueCodCollectionCommand;
import com.commerceos.payments.application.CodCollectionPort.FailCodCollectionCommand;
import com.commerceos.payments.application.CodCollectionPort.ReconcileCodCollectionCommand;
import com.commerceos.payments.application.CodCollectionPort.RecordCodCollectedCommand;
import com.commerceos.payments.application.CodCollectionPort.ReturnCodCollectionCommand;
import com.commerceos.payments.domain.CodCollectionSource;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PostgreSQL + Redis integration, concurrency, and tenant-isolation suite for Batch 6D.2
 * covering the authoritative COD financial ledger, lifecycle transitions, idempotency, lock races,
 * audit/outbox invariants, RLS runtime enforcement, and 6D.3 endpoint boundary isolation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CodCollectionLifecycleAndConcurrencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6D2_3mK8x";
    private static final String MIGRATION_PW = "TestMig6D2_6qL1v";
    private static final String RUNTIME_PW = "TestApp6D2_8tR4w";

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
        registry.add("commerceos.checkout.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.guest-token-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.master-encryption-key", IsolationTestSupport::randomSecretBase64);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private CodCollectionPort codCollectionPort;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @BeforeEach
    void resetDb() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void fullCollectionAndReconciliationLifecycleIdempotencyAndPagination() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cod.ledger@commerceos.test");
        UUID tenantId = scenario.kitroom().tenantId();
        UUID orderId1 = seedOrder(tenantId, "ORD-2026-10001", OrderPaymentMethod.COD, OrderStatus.CONFIRMED, 11_550L);
        UUID orderId2 = seedOrder(tenantId, "ORD-2026-10002", OrderPaymentMethod.COD, OrderStatus.CONFIRMED, 22_000L);
        UUID orderId3 = seedOrder(tenantId, "ORD-2026-10003", OrderPaymentMethod.COD, OrderStatus.CONFIRMED, 33_000L);

        codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                tenantId, orderId1, 11_550L, "INR", ActorType.SYSTEM, "checkout:1", "corr-due-1"));
        codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                tenantId, orderId2, 22_000L, "INR", ActorType.SYSTEM, "checkout:2", "corr-due-2"));
        codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                tenantId, orderId3, 33_000L, "INR", ActorType.SYSTEM, "checkout:3", "corr-due-3"));

        Instant tCollect = Instant.parse("2026-12-08T10:15:00Z");
        CodCollectionDetail collected = codCollectionPort.recordCollected(new RecordCodCollectedCommand(
                tenantId,
                orderId1,
                11_550L,
                CodCollectionSource.COURIER,
                "POD-SR-88123",
                tCollect,
                ActorType.MERCHANT_USER,
                "staff:" + scenario.kitroomOwner().userId(),
                "corr-collect-1"));
        assertThat(collected.status()).isEqualTo(CodCollectionStatus.COLLECTED);
        assertThat(collected.collectedAmountPaise()).isEqualTo(11_550L);
        assertThat(collected.collectionSource()).isEqualTo(CodCollectionSource.COURIER);
        assertThat(collected.collectionEvidence()).isEqualTo("POD-SR-88123");
        assertThat(collected.version()).isEqualTo(2L);
        assertThat(collected.idempotentReplay()).isFalse();

        // Idempotent replay produces single audit & outbox entry without version change.
        CodCollectionDetail replayCollect = codCollectionPort.recordCollected(new RecordCodCollectedCommand(
                tenantId,
                orderId1,
                11_550L,
                CodCollectionSource.COURIER,
                "POD-SR-88123",
                tCollect,
                ActorType.MERCHANT_USER,
                "staff:" + scenario.kitroomOwner().userId(),
                "corr-collect-1-replay"));
        assertThat(replayCollect.idempotentReplay()).isTrue();
        assertThat(replayCollect.version()).isEqualTo(2L);

        // Conflicting evidence rejects cleanly.
        assertThatThrownBy(() -> codCollectionPort.recordCollected(new RecordCodCollectedCommand(
                        tenantId,
                        orderId1,
                        11_550L,
                        CodCollectionSource.MERCHANT,
                        "POD-DIFFERENT",
                        tCollect,
                        ActorType.MERCHANT_USER,
                        "staff:" + scenario.kitroomOwner().userId(),
                        "corr-collect-conflict")))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.IDEMPOTENCY_CONFLICT));

        Instant tReconcile = Instant.parse("2026-12-08T16:30:00Z");
        CodCollectionDetail reconciled = codCollectionPort.reconcile(new ReconcileCodCollectionCommand(
                tenantId,
                orderId1,
                "UTR-HDFC-99001122",
                tReconcile,
                ActorType.MERCHANT_USER,
                "staff:" + scenario.kitroomOwner().userId(),
                "corr-reconcile-1"));
        assertThat(reconciled.status()).isEqualTo(CodCollectionStatus.RECONCILED);
        assertThat(reconciled.remittanceRef()).isEqualTo("UTR-HDFC-99001122");
        assertThat(reconciled.version()).isEqualTo(3L);
        assertThat(reconciled.idempotentReplay()).isFalse();

        CodCollectionDetail replayReconcile = codCollectionPort.reconcile(new ReconcileCodCollectionCommand(
                tenantId,
                orderId1,
                "UTR-HDFC-99001122",
                tReconcile,
                ActorType.MERCHANT_USER,
                "staff:" + scenario.kitroomOwner().userId(),
                "corr-reconcile-1-replay"));
        assertThat(replayReconcile.idempotentReplay()).isTrue();
        assertThat(replayReconcile.version()).isEqualTo(3L);

        // Verify audit & outbox rows emitted once per logical transition for orderId1.
        suite.executeInTrustedTenantTx(tenantId, () -> {
            Integer auditCount = jdbcClient
                    .sql("SELECT count(*) FROM public.audit_logs WHERE tenant_id = :tid AND resource = :res")
                    .param("tid", tenantId)
                    .param("res", "cod_collection:" + collected.id())
                    .query(Integer.class)
                    .single();
            Integer outboxCount = jdbcClient
                    .sql("SELECT count(*) FROM public.outbox_events WHERE tenant_id = :tid AND aggregate_id = :agg")
                    .param("tid", tenantId)
                    .param("agg", collected.id().toString())
                    .query(Integer.class)
                    .single();
            assertThat(auditCount).isEqualTo(3);
            assertThat(outboxCount).isEqualTo(3);
            return null;
        });

        verifyFailedReturnedAndPagination(tenantId, orderId1, orderId2, orderId3, tCollect);
    }

    private void verifyFailedReturnedAndPagination(
            UUID tenantId, UUID orderId1, UUID orderId2, UUID orderId3, Instant tCollect) {
        // Order 2 -> FAILED; Order 3 -> COLLECTED -> RETURNED (preserving collected fields).
        CodCollectionDetail failed = codCollectionPort.markFailed(new FailCodCollectionCommand(
                tenantId,
                orderId2,
                "Door closed after 3 carrier attempts",
                ActorType.MERCHANT_USER,
                "staff:ops",
                "corr-fail"));
        assertThat(failed.status()).isEqualTo(CodCollectionStatus.FAILED);

        CodCollectionDetail c3 = codCollectionPort.recordCollected(new RecordCodCollectedCommand(
                tenantId,
                orderId3,
                33_000L,
                CodCollectionSource.MANUAL_DELIVERY,
                "CASH-RCP-3",
                tCollect,
                ActorType.MERCHANT_USER,
                "staff:mgr",
                "corr-c3"));
        CodCollectionDetail r3 = codCollectionPort.markReturned(new ReturnCodCollectionCommand(
                tenantId,
                orderId3,
                "Customer returned undamaged package",
                ActorType.MERCHANT_USER,
                "staff:ops",
                "corr-ret-3"));
        assertThat(r3.status()).isEqualTo(CodCollectionStatus.RETURNED);
        assertThat(r3.collectedAmountPaise()).isEqualTo(33_000L);
        assertThat(r3.collectionEvidence()).isEqualTo("CASH-RCP-3");

        // Keyset pagination across all 3 rows (page size 2 -> page size 2) + lookup by id & orderId.
        CodCollectionPage page1 = codCollectionPort.listByTenant(tenantId, null, null, null, 2);
        assertThat(page1.items()).hasSize(2);
        assertThat(page1.hasMore()).isTrue();
        CodCollectionPage page2 =
                codCollectionPort.listByTenant(tenantId, null, page1.nextCursorCreatedAt(), page1.nextCursorId(), 2);
        assertThat(page2.items()).hasSize(1);
        assertThat(page2.hasMore()).isFalse();
        assertThat(codCollectionPort.findDetailById(tenantId, c3.id()))
                .get()
                .extracting(CodCollectionDetail::status)
                .isEqualTo(CodCollectionStatus.RETURNED);
        assertThat(codCollectionPort.findDetailByOrderId(tenantId, orderId1))
                .get()
                .extracting(CodCollectionDetail::status)
                .isEqualTo(CodCollectionStatus.RECONCILED);
    }

    @Test
    void enforcesOrderPaymentMethodAndOrderStatusInvariants() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cod.guards@commerceos.test");
        UUID tenantId = scenario.kitroom().tenantId();

        UUID prepaidOrderId =
                seedOrder(tenantId, "ORD-2026-20001", OrderPaymentMethod.PREPAID, OrderStatus.CONFIRMED, 10_000L);
        UUID cancelledCodOrderId =
                seedOrder(tenantId, "ORD-2026-20002", OrderPaymentMethod.COD, OrderStatus.CANCELLED, 10_000L);
        UUID liveCodOrderId =
                seedOrder(tenantId, "ORD-2026-20003", OrderPaymentMethod.COD, OrderStatus.CONFIRMED, 15_000L);

        assertThatThrownBy(() -> codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                        tenantId, prepaidOrderId, 10_000L, "INR", ActorType.SYSTEM, "sys", "c1")))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));

        assertThatThrownBy(() -> codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                        tenantId, cancelledCodOrderId, 10_000L, "INR", ActorType.SYSTEM, "sys", "c2")))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));

        // Transition order 3 after DUE is created -> CANCELLED blocks collection, permits RETURNED.
        codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                tenantId, liveCodOrderId, 15_000L, "INR", ActorType.SYSTEM, "sys", "c3"));
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.orders SET status = 'CANCELLED', version = version + 1 WHERE id = :oid")
                    .param("oid", liveCodOrderId)
                    .update();
            return null;
        });

        assertThatThrownBy(() -> codCollectionPort.recordCollected(new RecordCodCollectedCommand(
                        tenantId,
                        liveCodOrderId,
                        15_000L,
                        CodCollectionSource.MERCHANT,
                        "EVID-X",
                        null,
                        ActorType.MERCHANT_USER,
                        "staff:1",
                        "c4")))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));

        CodCollectionDetail returnedCancelled = codCollectionPort.markReturned(new ReturnCodCollectionCommand(
                tenantId,
                liveCodOrderId,
                "Order cancelled prior to collection",
                ActorType.MERCHANT_USER,
                "staff:1",
                "c5"));
        assertThat(returnedCancelled.status()).isEqualTo(CodCollectionStatus.RETURNED);
    }

    @Test
    void concurrentCollectionAndReconciliationRacesPreserveSingleAuthoritativeState() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cod.race@commerceos.test");
        UUID tenantId = scenario.kitroom().tenantId();
        String actor = "staff:" + scenario.kitroomOwner().userId();

        // Race 1: Concurrent conflicting recordCollected vs markFailed from DUE -> exactly 1 mutates.
        UUID raceOrder1 = seedOrder(tenantId, "ORD-2026-30001", OrderPaymentMethod.COD, OrderStatus.CONFIRMED, 19_000L);
        codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                tenantId, raceOrder1, 19_000L, "INR", ActorType.SYSTEM, "sys", "r1-due"));

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch gate1 = new CountDownLatch(1);
            List<Callable<String>> race1Tasks = List.of(
                    () -> {
                        gate1.await();
                        try {
                            codCollectionPort.recordCollected(new RecordCodCollectedCommand(
                                    tenantId,
                                    raceOrder1,
                                    19_000L,
                                    CodCollectionSource.COURIER,
                                    "AWB-R1",
                                    null,
                                    ActorType.MERCHANT_USER,
                                    actor,
                                    "r1-col"));
                            return "COLLECTED";
                        } catch (CommerceOsException ex) {
                            return "ERR:" + ex.errorCode().name();
                        }
                    },
                    () -> {
                        gate1.await();
                        try {
                            codCollectionPort.markFailed(new FailCodCollectionCommand(
                                    tenantId, raceOrder1, "NDR refusal", ActorType.MERCHANT_USER, actor, "r1-fail"));
                            return "FAILED";
                        } catch (CommerceOsException ex) {
                            return "ERR:" + ex.errorCode().name();
                        }
                    });
            List<Future<String>> race1Futures = new ArrayList<>();
            for (Callable<String> task : race1Tasks) {
                race1Futures.add(pool.submit(task));
            }
            gate1.countDown();
            List<String> race1Results = new ArrayList<>();
            for (Future<String> future : race1Futures) {
                race1Results.add(future.get(15, TimeUnit.SECONDS));
            }
            assertThat(race1Results).hasSize(2);
            long successes1 =
                    race1Results.stream().filter(s -> !s.startsWith("ERR:")).count();
            long rejections1 = race1Results.stream()
                    .filter(s -> s.equals("ERR:INVALID_TRANSITION"))
                    .count();
            assertThat(successes1).isEqualTo(1L);
            assertThat(rejections1).isEqualTo(1L);

            CodCollectionDetail persistedR1 =
                    codCollectionPort.findDetailByOrderId(tenantId, raceOrder1).orElseThrow();
            assertThat(persistedR1.version()).isEqualTo(2L);
            assertThat(persistedR1.status()).isIn(CodCollectionStatus.COLLECTED, CodCollectionStatus.FAILED);

            // Race 2: 4 concurrent recordCollected calls (same details) from DUE -> 1 non-replay + 3 replays.
            UUID raceOrder2 =
                    seedOrder(tenantId, "ORD-2026-30002", OrderPaymentMethod.COD, OrderStatus.CONFIRMED, 25_000L);
            codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                    tenantId, raceOrder2, 25_000L, "INR", ActorType.SYSTEM, "sys", "r2-due"));

            CountDownLatch gate2 = new CountDownLatch(1);
            List<Future<CodCollectionDetail>> race2Futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                final int idx = i;
                race2Futures.add(pool.submit(() -> {
                    gate2.await();
                    return codCollectionPort.recordCollected(new RecordCodCollectedCommand(
                            tenantId,
                            raceOrder2,
                            25_000L,
                            CodCollectionSource.COURIER,
                            "POD-SAME-99",
                            Instant.parse("2026-12-08T11:30:00Z"),
                            ActorType.MERCHANT_USER,
                            actor,
                            "r2-" + idx));
                }));
            }
            gate2.countDown();
            int nonReplayCount = 0;
            int replayCount = 0;
            for (Future<CodCollectionDetail> future : race2Futures) {
                CodCollectionDetail res = future.get(15, TimeUnit.SECONDS);
                assertThat(res.status()).isEqualTo(CodCollectionStatus.COLLECTED);
                if (res.idempotentReplay()) {
                    replayCount++;
                } else {
                    nonReplayCount++;
                }
            }
            assertThat(nonReplayCount).isEqualTo(1);
            assertThat(replayCount).isEqualTo(3);

            // Race 3: Concurrent reconcile with conflicting remittance refs -> 1 wins, 1 conflicts.
            CountDownLatch gate3 = new CountDownLatch(1);
            Future<String> recA = pool.submit(() -> {
                gate3.await();
                try {
                    codCollectionPort.reconcile(new ReconcileCodCollectionCommand(
                            tenantId, raceOrder2, "UTR-A", null, ActorType.MERCHANT_USER, actor, "rec-a"));
                    return "WIN";
                } catch (CommerceOsException ex) {
                    return "ERR:" + ex.errorCode().name();
                }
            });
            Future<String> recB = pool.submit(() -> {
                gate3.await();
                try {
                    codCollectionPort.reconcile(new ReconcileCodCollectionCommand(
                            tenantId, raceOrder2, "UTR-B", null, ActorType.MERCHANT_USER, actor, "rec-b"));
                    return "WIN";
                } catch (CommerceOsException ex) {
                    return "ERR:" + ex.errorCode().name();
                }
            });
            gate3.countDown();
            List<String> recResults = List.of(recA.get(15, TimeUnit.SECONDS), recB.get(15, TimeUnit.SECONDS));
            assertThat(recResults).containsExactlyInAnyOrder("WIN", "ERR:IDEMPOTENCY_CONFLICT");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void enforcesCrossTenantRlsDeleteDenialMissingContextAndExposes6D3RoutesWithAuth() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cod.rls@commerceos.test");
        UUID kitId = scenario.kitroom().tenantId();
        UUID loomId = scenario.loomcraft().tenantId();
        UUID kitOrderId = seedOrder(kitId, "ORD-2026-40001", OrderPaymentMethod.COD, OrderStatus.CONFIRMED, 14_000L);
        var kitCod = codCollectionPort.createDueCollection(new CreateDueCodCollectionCommand(
                kitId, kitOrderId, 14_000L, "INR", ActorType.SYSTEM, "sys", "kit-due"));

        // Service-level cross-tenant read & mutate fail closed with NOT_FOUND.
        assertThat(codCollectionPort.findDetailById(loomId, kitCod.id())).isEmpty();
        assertThat(codCollectionPort.findDetailByOrderId(loomId, kitOrderId)).isEmpty();
        assertThat(codCollectionPort.listByTenant(loomId, null, null, null, 20).items())
                .isEmpty();
        assertThatThrownBy(() -> codCollectionPort.recordCollected(new RecordCodCollectedCommand(
                        loomId,
                        kitOrderId,
                        14_000L,
                        CodCollectionSource.MERCHANT,
                        "CROSS-1",
                        null,
                        ActorType.MERCHANT_USER,
                        "staff:loom",
                        "cross")))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.NOT_FOUND));

        // Direct app_runtime JDBC queries under Loomcraft and unbound session fail closed / deny DELETE.
        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, loomId, conn -> {
            assertThat(countSql(conn, "SELECT count(*) FROM public.cod_collections"))
                    .isZero();
            assertThatThrownBy(() -> {
                        try (PreparedStatement ps =
                                conn.prepareStatement("DELETE FROM public.cod_collections WHERE id = ?")) {
                            ps.setObject(1, kitCod.id());
                            ps.executeUpdate();
                        }
                    })
                    .isInstanceOf(SQLException.class);
            return null;
        });

        // Unbound app_runtime query with missing tenant context fails closed (0 rows).
        try (var unboundConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            assertThat(countSql(unboundConn, "SELECT count(*) FROM public.cod_collections"))
                    .isZero();
        }

        // Verify Batch 6D.3 merchant COD financial routes are mounted (fail-closed auth covered in
        // MerchantCodCollectionApiAndSecurityIntegrationTest).
        List<String> codRoutes = handlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPatternValues().stream())
                .filter(pattern -> pattern.contains("cod-collect") || pattern.contains("cod-reconcile"))
                .toList();
        assertThat(codRoutes)
                .containsExactlyInAnyOrder(
                        "/api/v1/merchant/orders/{orderId}/cod-collect",
                        "/api/v1/merchant/orders/{orderId}/cod-reconcile",
                        "/api/v1/merchant/orders/{orderId}/cod-collection",
                        "/api/v1/merchant/cod-collections");
    }

    private UUID seedOrder(
            UUID tenantId, String displayNumber, OrderPaymentMethod method, OrderStatus status, long totalPaise) {
        UUID orderId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.orders (
                                id, tenant_id, display_number, customer_id, quote_id, cart_id,
                                payment_method, contact_snapshot, address_snapshot, policy_snapshot,
                                currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                                cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                                tax_paise, grand_total_paise, status, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :num, NULL, NULL, NULL,
                                :method, '{"recipientName":"COD Ledger"}'::jsonb,
                                '{"postalCode":"560001"}'::jsonb, '{}'::jsonb,
                                'INR', :total, 0, 0, 0, 0, :total, 0, 0, 0, 0,
                                0, :total, :status, 1, now(), now()
                            )
                            """)
                    .param("id", orderId)
                    .param("tid", tenantId)
                    .param("num", displayNumber)
                    .param("method", method.name())
                    .param("total", totalPaise)
                    .param("status", status.name())
                    .update();
            return null;
        });
        return orderId;
    }

    private static int countSql(java.sql.Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }
}
