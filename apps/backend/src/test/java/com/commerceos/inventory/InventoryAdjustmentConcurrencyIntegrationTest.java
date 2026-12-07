package com.commerceos.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.TestCatalogEntitlementConfig;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.inventory.application.InventoryAdjustmentService;
import com.commerceos.inventory.application.InventoryDtos.CreateStockAdjustmentRequest;
import com.commerceos.inventory.application.InventoryDtos.CreateStockLocationCommand;
import com.commerceos.inventory.application.InventoryDtos.InventoryAdjustmentResponse;
import com.commerceos.inventory.application.InventoryDtos.UpdateInventoryThresholdRequest;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.InventorySnapshot;
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.AllocateReservationCommand;
import com.commerceos.inventory.application.InventoryReservationPort.ReleaseReservationCommand;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationResult;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveStockCommand;
import com.commerceos.inventory.application.InventoryThresholdService;
import com.commerceos.inventory.application.ReservationExpiryProcessor;
import com.commerceos.inventory.application.StockLocationService;
import com.commerceos.inventory.domain.InventoryAdjustmentReason;
import com.commerceos.inventory.domain.InventoryReconciliationReport;
import com.commerceos.inventory.domain.StockLocation;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Multi-thread PostgreSQL concurrency & stress verification for Phase 4C manual stock adjustments,
 * idempotent operation-key races, commitment-floor contention against reservations, optimistic
 * threshold races, and single-episode low-stock outbox alert emission.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class InventoryAdjustmentConcurrencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_4cRace8v";
    private static final String MIGRATION_PW = "TestMigPw_4cRace2c";
    private static final String RUNTIME_PW = "TestAppPw_4cRace6y";
    private static final String MFA_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CONTROL_TOKEN = IsolationTestSupport.randomSecretBase64();

    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("commerceos.auth.mfa-encryption-key", () -> MFA_KEY_B64);
        registry.add("commerceos.auth.csrf-hmac-key", () -> CSRF_KEY_B64);
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_B64);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CONTROL_TOKEN);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private TestEntitlementFixture entitlementFixture;

    @Autowired
    private StockLocationService locationService;

    @Autowired
    private InventoryAdjustmentService adjustmentService;

    @Autowired
    private InventoryThresholdService thresholdService;

    @Autowired
    private InventoryReservationPort reservationPort;

    @Autowired
    private InventoryReadFacade inventoryFacade;

    @Autowired
    private ReservationExpiryProcessor expiryProcessor;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void concurrentAdjustmentsReservationsAndThresholdUpdatesRemainDeadlockFreeAndBalanced() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("adj.race@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        locationService.createStockLocation(new CreateStockLocationCommand(
                kitId, "blr-race", "Bengaluru Race", "12 Race Rd", null, "Bengaluru", "KA", "560001", "IN", true));
        UUID sku = createVariant(s.kitroomOwner(), kitId, "Race Jersey", "race-jersey", "RACE-01");
        InventorySnapshot inv =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku).orElseThrow();
        AuthenticatedActor ownerActor = merchantActor(s.kitroomOwner());

        adjustmentService.adjustStock(
                ownerActor,
                kitId,
                new CreateStockAdjustmentRequest(
                        inv.inventoryId(), InventoryAdjustmentReason.RESTOCK, 20, null, "Seed", "seed-20"));
        thresholdService.updateThreshold(
                ownerActor, kitId, inv.inventoryId(), 2L, new UpdateInventoryThresholdRequest(5));

        verifyConcurrentIdempotentReplay(kitId, inv.inventoryId(), ownerActor);
        verifyConcurrentConflictKey(kitId, inv.inventoryId(), ownerActor);
        verifyConcurrentMixedReserveAndWriteOff(kitId, sku, inv.inventoryId(), ownerActor);
        verifyConcurrentThresholdOptimisticLocking(kitId, inv.inventoryId(), ownerActor);

        InventoryReconciliationReport report = inventoryFacade.reconcileTenantInventory(kitId);
        assertThat(report.balanced()).isTrue();
    }

    private void verifyConcurrentIdempotentReplay(UUID kitId, UUID invId, AuthenticatedActor actor) throws Exception {
        AtomicInteger createdCount = new AtomicInteger();
        AtomicInteger replayCount = new AtomicInteger();
        List<Callable<InventoryAdjustmentResponse>> sameKeyTasks = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            sameKeyTasks.add(() -> {
                InventoryAdjustmentResponse res = adjustmentService.adjustStock(
                        actor,
                        kitId,
                        new CreateStockAdjustmentRequest(
                                invId,
                                InventoryAdjustmentReason.DAMAGE_WRITE_OFF,
                                -12,
                                null,
                                "Concurrent retry writeoff",
                                "same-op-key"));
                if (res.idempotentReplay()) {
                    replayCount.incrementAndGet();
                } else {
                    createdCount.incrementAndGet();
                }
                return res;
            });
        }
        runConcurrently(sameKeyTasks);
        assertThat(createdCount.get()).isEqualTo(1);
        assertThat(replayCount.get()).isEqualTo(7);
        assertThat(inventoryFacade.findInventoryById(kitId, invId).orElseThrow().available())
                .isEqualTo(8);
    }

    private void verifyConcurrentConflictKey(UUID kitId, UUID invId, AuthenticatedActor actor) throws Exception {
        AtomicInteger conflictCount = new AtomicInteger();
        AtomicInteger successCount = new AtomicInteger();
        List<Callable<Void>> tasks = List.of(
                () -> runConflictAttempt(kitId, invId, actor, 3, "Winner", successCount, conflictCount),
                () -> runConflictAttempt(kitId, invId, actor, 4, "Loser", successCount, conflictCount));
        runConcurrently(tasks);
        assertThat(successCount.get()).isEqualTo(1);
        assertThat(conflictCount.get()).isEqualTo(1);
    }

    private Void runConflictAttempt(
            UUID kitId,
            UUID invId,
            AuthenticatedActor actor,
            int delta,
            String reason,
            AtomicInteger successCount,
            AtomicInteger conflictCount) {
        try {
            adjustmentService.adjustStock(
                    actor,
                    kitId,
                    new CreateStockAdjustmentRequest(
                            invId, InventoryAdjustmentReason.RESTOCK, delta, null, reason, "race-conflict-key"));
            successCount.incrementAndGet();
        } catch (CommerceOsException ex) {
            if (ex.errorCode() == ApiErrorCode.CONFLICT) {
                conflictCount.incrementAndGet();
            }
        }
        return null;
    }

    private void verifyConcurrentMixedReserveAndWriteOff(UUID kitId, UUID sku, UUID invId, AuthenticatedActor actor)
            throws Exception {
        int startingOnHand =
                inventoryFacade.findInventoryById(kitId, invId).orElseThrow().onHand();
        AtomicInteger reservedUnits = new AtomicInteger();
        AtomicInteger deductedUnits = new AtomicInteger();
        List<Callable<Void>> mixedTasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final int idx = i;
            mixedTasks.add(() -> {
                try {
                    reservationPort.reserve(new ReserveStockCommand(
                            kitId,
                            "race-res-" + idx,
                            null,
                            null,
                            null,
                            ActorType.SYSTEM,
                            "checkout-" + idx,
                            "checkout",
                            List.of(new ReservationLineInput(sku, null, 2, null, null)),
                            List.of()));
                    reservedUnits.addAndGet(2);
                } catch (CommerceOsException ex) {
                    assertThat(ex.errorCode()).isIn(ApiErrorCode.STOCK_UNAVAILABLE, ApiErrorCode.VALIDATION_FAILED);
                }
                return null;
            });
            mixedTasks.add(() -> {
                try {
                    adjustmentService.adjustStock(
                            actor,
                            kitId,
                            new CreateStockAdjustmentRequest(
                                    invId,
                                    InventoryAdjustmentReason.DAMAGE_WRITE_OFF,
                                    -2,
                                    null,
                                    "Concurrent writeoff",
                                    "race-wo-" + idx));
                    deductedUnits.addAndGet(2);
                } catch (CommerceOsException ex) {
                    assertThat(ex.errorCode()).isIn(ApiErrorCode.STOCK_UNAVAILABLE, ApiErrorCode.VALIDATION_FAILED);
                }
                return null;
            });
        }
        runConcurrently(mixedTasks);

        InventorySnapshot afterMixed =
                inventoryFacade.findInventoryById(kitId, invId).orElseThrow();
        assertThat(afterMixed.onHand()).isEqualTo(startingOnHand - deductedUnits.get());
        assertThat(afterMixed.reserved()).isEqualTo(reservedUnits.get());
        assertThat(afterMixed.available()).isGreaterThanOrEqualTo(0);

        int lowStockCount = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                kitId,
                () -> jdbcClient
                        .sql("""
                                SELECT count(*)
                                FROM public.outbox_events
                                WHERE tenant_id = :tid AND type = 'inventory.low_stock.v1'
                                """)
                        .param("tid", kitId)
                        .query(Integer.class)
                        .single());
        assertThat(lowStockCount).isBetween(0, 1);
        if (afterMixed.available() <= 5) {
            assertThat(lowStockCount).isEqualTo(1);
        }
    }

    private void verifyConcurrentThresholdOptimisticLocking(UUID kitId, UUID invId, AuthenticatedActor actor)
            throws Exception {
        long currentVersion =
                inventoryFacade.findInventoryById(kitId, invId).orElseThrow().version();
        AtomicInteger threshOk = new AtomicInteger();
        AtomicInteger threshStale = new AtomicInteger();
        List<Callable<Void>> threshTasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final int nextT = i + 1;
            threshTasks.add(() -> {
                try {
                    thresholdService.updateThreshold(
                            actor, kitId, invId, currentVersion, new UpdateInventoryThresholdRequest(nextT));
                    threshOk.incrementAndGet();
                } catch (CommerceOsException ex) {
                    assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.PRECONDITION_FAILED);
                    threshStale.incrementAndGet();
                }
                return null;
            });
        }
        runConcurrently(threshTasks);
        assertThat(threshOk.get()).isEqualTo(1);
        assertThat(threshStale.get()).isEqualTo(5);
    }

    @Test
    void globalLockOrderingRemainsDeadlockFreeAcrossAdjustmentsAllocateReleaseExpiryLocationAndTenantToggle()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("lockorder@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        locationService.createStockLocation(new CreateStockLocationCommand(
                kitId, "blr-lock-1", "Bengaluru Lock 1", "10 Lock Rd", null, "Bengaluru", "KA", "560001", "IN", true));
        StockLocation inactiveLoc = locationService.createStockLocation(new CreateStockLocationCommand(
                kitId, "blr-lock-2", "Bengaluru Lock 2", "11 Lock Rd", null, "Bengaluru", "KA", "560002", "IN", false));
        UUID sku = createVariant(s.kitroomOwner(), kitId, "Lock Order Kit", "lock-order-kit", "LOCK-01");
        InventorySnapshot inv =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku).orElseThrow();
        AuthenticatedActor ownerActor = merchantActor(s.kitroomOwner());

        adjustmentService.adjustStock(
                ownerActor,
                kitId,
                new CreateStockAdjustmentRequest(
                        inv.inventoryId(), InventoryAdjustmentReason.RESTOCK, 60, null, "Seed", "lock-seed"));
        thresholdService.updateThreshold(
                ownerActor, kitId, inv.inventoryId(), 2L, new UpdateInventoryThresholdRequest(15));

        ReservationResult allocRes1 = createSimpleReservation(kitId, sku, "lock-r1", 2);
        ReservationResult allocRes2 = createSimpleReservation(kitId, sku, "lock-r2", 2);
        ReservationResult relRes1 = createSimpleReservation(kitId, sku, "lock-r3", 2);
        ReservationResult expRes1 = createSimpleReservation(kitId, sku, "lock-r4", 2);
        backdateReservation(kitId, expRes1.reservationId());

        List<Callable<Void>> phase1Tasks =
                buildLockOrderContentionTasks(kitId, sku, inv.inventoryId(), ownerActor, allocRes1, allocRes2, relRes1);
        runConcurrently(phase1Tasks);

        adjustmentService.adjustStock(
                ownerActor,
                kitId,
                new CreateStockAdjustmentRequest(
                        inv.inventoryId(), InventoryAdjustmentReason.RESTOCK, 40, null, "Phase2 seed", "lock-p2-seed"));

        List<Callable<Void>> phase2Tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            phase2Tasks.add(() -> {
                try {
                    adjustmentService.adjustStock(
                            ownerActor,
                            kitId,
                            new CreateStockAdjustmentRequest(
                                    inv.inventoryId(),
                                    idx % 2 == 0
                                            ? InventoryAdjustmentReason.RESTOCK
                                            : InventoryAdjustmentReason.DAMAGE_WRITE_OFF,
                                    idx % 2 == 0 ? 3 : -25,
                                    null,
                                    "Phase2 race " + idx,
                                    "lock-p2-" + idx));
                } catch (CommerceOsException ex) {
                    assertThat(ex.errorCode()).isIn(ApiErrorCode.STOCK_UNAVAILABLE, ApiErrorCode.VALIDATION_FAILED);
                }
                return null;
            });
        }
        phase2Tasks.add(() -> {
            locationService.activateStockLocation(kitId, inactiveLoc.id(), inactiveLoc.version());
            return null;
        });
        phase2Tasks.add(() -> {
            toggleTenantStatusCycle(kitId);
            return null;
        });
        runConcurrently(phase2Tasks);

        InventoryReconciliationReport report = inventoryFacade.reconcileTenantInventory(kitId);
        assertThat(report.balanced()).isTrue();
    }

    private List<Callable<Void>> buildLockOrderContentionTasks(
            UUID kitId,
            UUID sku,
            UUID invId,
            AuthenticatedActor ownerActor,
            ReservationResult alloc1,
            ReservationResult alloc2,
            ReservationResult rel1) {
        UUID stubOrder1 = suite.createStubOrder(kitId);
        UUID stubOrder2 = suite.createStubOrder(kitId);
        List<Callable<Void>> tasks = new ArrayList<>();
        tasks.add(() -> {
            reservationPort.allocate(new AllocateReservationCommand(
                    kitId, alloc1.reservationId(), "alloc-1", stubOrder1, ActorType.SYSTEM, "test", "alloc1"));
            return null;
        });
        tasks.add(() -> {
            reservationPort.allocate(new AllocateReservationCommand(
                    kitId, alloc2.reservationId(), "alloc-2", stubOrder2, ActorType.SYSTEM, "test", "alloc2"));
            return null;
        });
        tasks.add(() -> {
            reservationPort.release(new ReleaseReservationCommand(
                    kitId, rel1.reservationId(), "rel-1", ActorType.SYSTEM, "test", "rel1"));
            return null;
        });
        tasks.add(() -> {
            expiryProcessor.expireTenantBatch(kitId, 50);
            return null;
        });
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            tasks.add(() -> {
                try {
                    adjustmentService.adjustStock(
                            ownerActor,
                            kitId,
                            new CreateStockAdjustmentRequest(
                                    invId,
                                    InventoryAdjustmentReason.DAMAGE_WRITE_OFF,
                                    -18,
                                    null,
                                    "Contention writeoff " + idx,
                                    "lock-adj-" + idx));
                } catch (CommerceOsException ex) {
                    assertThat(ex.errorCode()).isIn(ApiErrorCode.STOCK_UNAVAILABLE, ApiErrorCode.VALIDATION_FAILED);
                }
                return null;
            });
        }
        tasks.add(() -> {
            try {
                thresholdService.updateThreshold(ownerActor, kitId, invId, 3L, new UpdateInventoryThresholdRequest(18));
            } catch (CommerceOsException ex) {
                assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.PRECONDITION_FAILED);
            }
            return null;
        });
        tasks.add(() -> {
            try {
                reservationPort.reserve(new ReserveStockCommand(
                        kitId,
                        "lock-resv-concurrent",
                        null,
                        null,
                        15,
                        ActorType.SYSTEM,
                        "test",
                        "concurrent-resv",
                        List.of(new ReservationLineInput(sku, null, 2, null, null)),
                        List.of()));
            } catch (CommerceOsException ex) {
                assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.STOCK_UNAVAILABLE);
            }
            return null;
        });
        return tasks;
    }

    private ReservationResult createSimpleReservation(UUID tenantId, UUID sku, String opKey, int qty) {
        return reservationPort.reserve(new ReserveStockCommand(
                tenantId,
                opKey,
                null,
                null,
                15,
                ActorType.SYSTEM,
                "test",
                "seed-resv",
                List.of(new ReservationLineInput(sku, null, qty, null, null)),
                List.of()));
    }

    private void backdateReservation(UUID tenantId, UUID reservationId) {
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.stock_reservation_groups
                            SET created_at = now() - interval '20 minutes',
                                expires_at = now() - interval '5 minutes',
                                updated_at = now()
                            WHERE tenant_id = :tid AND id = :id
                            """)
                    .param("tid", tenantId)
                    .param("id", reservationId)
                    .update();
            jdbcClient
                    .sql("""
                            UPDATE public.stock_reservations
                            SET created_at = now() - interval '20 minutes',
                                expires_at = now() - interval '5 minutes',
                                updated_at = now()
                            WHERE tenant_id = :tid AND reservation_id = :id
                            """)
                    .param("tid", tenantId)
                    .param("id", reservationId)
                    .update();
        });
    }

    private void toggleTenantStatusCycle(UUID tenantId) throws SQLException {
        for (String status : List.of("RESTRICTED", "ACTIVE", "RESTRICTED", "ACTIVE")) {
            try (Connection conn = DriverManager.getConnection(
                            POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                    PreparedStatement ps = conn.prepareStatement("UPDATE tenants SET status = ? WHERE id = ?")) {
                ps.setString(1, status);
                ps.setObject(2, tenantId);
                ps.executeUpdate();
            }
        }
    }

    private UUID createVariant(MerchantSessionFixture actor, UUID tenantId, String title, String slug, String sku)
            throws Exception {
        MvcResult prodRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("title", title, "slug", slug, "taxClass", "STANDARD", "countryOfOrigin", "IN"))))
                .andExpect(status().isCreated())
                .andReturn();
        String productId = jsonMapper
                .readTree(prodRes.getResponse().getContentAsString())
                .get("id")
                .asString();
        MvcResult varRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("sku", sku, "pricePaise", 149900, "weightG", 250, "options", List.of()))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(varRes.getResponse().getContentAsString())
                .get("id")
                .asString());
    }

    private static AuthenticatedActor merchantActor(MerchantSessionFixture fixture) {
        return new AuthenticatedActor(
                fixture.userId(),
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                Instant.now(),
                true);
    }

    private static <T> List<T> runConcurrently(List<Callable<T>> tasks) throws Exception {
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>(tasks.size());
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return task.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<T> results = new ArrayList<>(tasks.size());
            for (Future<T> future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }
            return results;
        }
    }
}
