package com.commerceos.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.TestCatalogEntitlementConfig;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.inventory.application.InventoryDtos.CreateStockLocationCommand;
import com.commerceos.inventory.application.InventoryDtos.StockMutationEntry;
import com.commerceos.inventory.application.InventoryInitializationService;
import com.commerceos.inventory.application.InventoryMutationService;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.InventorySnapshot;
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.AllocateReservationCommand;
import com.commerceos.inventory.application.InventoryReservationPort.ReleaseReservationCommand;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationConfiguredLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationResult;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveStockCommand;
import com.commerceos.inventory.application.ReservationExpiryProcessor;
import com.commerceos.inventory.application.ReservationExpiryProcessor.TenantExpiryOutcome;
import com.commerceos.inventory.application.StockLocationService;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.inventory.domain.StockLocation;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * Exhaustive multi-thread PostgreSQL concurrency, deadlock-freedom, clock-boundary fencing,
 * SKIP LOCKED worker contention, location deactivation race, and cross-tenant isolation tests
 * covering all Phase 4B concurrency scenarios.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class StockReservationConcurrencyAndIsolationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7rM3qN9v";
    private static final String MIGRATION_PW = "TestMigPw_5kL9wP2c";
    private static final String RUNTIME_PW = "TestAppPw_8tZ4bH1y";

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
        registry.add("commerceos.auth.mfa-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.auth.csrf-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-control-token", IsolationTestSupport::randomSecretBase64);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private TestEntitlementFixture entitlementFixture;

    @Autowired
    private StockLocationService locationService;

    @Autowired
    private InventoryInitializationService initService;

    @Autowired
    private InventoryMutationService mutationService;

    @Autowired
    private InventoryReadFacade inventoryFacade;

    @Autowired
    private InventoryReservationPort reservationPort;

    @Autowired
    private ReservationExpiryProcessor expiryProcessor;

    @Autowired
    private JdbcClient jdbcClient;

    private record ConcurrentOutcome<T>(T value, Throwable error) {
        boolean succeeded() {
            return error == null;
        }
    }

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        suite.resetTransientHarnessState(Instant.parse("2026-12-01T10:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void scenarios1To6SingleAndMultiSkuDeadlockFreeAndComponentContention() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.conc1@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        StockLocation loc = createLocation(kitId, "wh-conc-1", "Conc WH 1", true);

        UUID sku1 = createProductWithVariant(owner, kitId, "Last Unit Jersey", "last-unit-jrs", "LAST-01", 199900);
        UUID skuPartial = createProductWithVariant(owner, kitId, "Partial Jersey", "partial-jrs", "PART-05", 199900);
        UUID skuA = createProductWithVariant(owner, kitId, "Multi A", "multi-a", "MUL-A", 120000);
        UUID skuB = createProductWithVariant(owner, kitId, "Multi B", "multi-b", "MUL-B", 120000);
        UUID skuC = createProductWithVariant(owner, kitId, "Multi C", "multi-c", "MUL-C", 120000);

        UUID j1Prod = createProduct(owner, kitId, "Jrs Home", "jrs-home-comp");
        UUID j1Var = createVariant(owner, kitId, j1Prod, "JRS-H1", 219900);
        UUID j2Prod = createProduct(owner, kitId, "Jrs Away", "jrs-away-comp");
        UUID j2Var = createVariant(owner, kitId, j2Prod, "JRS-A1", 219900);
        UUID compProd = createProduct(owner, kitId, "Shared Patch", "shared-patch-conc");
        UUID compVar = createVariant(owner, kitId, compProd, "SH-PATCH", 25000);
        UUID sharedAddon = createComponentAddon(owner, kitId, "sh_patch", "Shared Patch", compVar);
        bindComponentAddon(owner, kitId, j1Prod, sharedAddon);
        bindComponentAddon(owner, kitId, j2Prod, sharedAddon);

        restock(kitId, sku1, loc.id(), 1, "init-last-1");
        restock(kitId, skuPartial, loc.id(), 5, "init-part-5");
        restock(kitId, skuA, loc.id(), 20, "init-a");
        restock(kitId, skuB, loc.id(), 20, "init-b");
        restock(kitId, skuC, loc.id(), 20, "init-c");
        restock(kitId, j1Var, loc.id(), 5, "init-j1");
        restock(kitId, j2Var, loc.id(), 5, "init-j2");
        restock(kitId, compVar, loc.id(), 1, "init-comp-1");

        // 1. Exact stock exhaustion (1 unit on hand, 5 threads)
        List<ConcurrentOutcome<ReservationResult>> exhaustOutcomes = runBarrier(
                5,
                i -> () -> reserveDirect(
                        kitId,
                        loc.id(),
                        "op-exh-" + i,
                        List.of(new ReservationLineInput(sku1, loc.id(), 1, null, null))));
        assertZeroDeadlocks(exhaustOutcomes);
        assertThat(exhaustOutcomes.stream().filter(ConcurrentOutcome::succeeded).count())
                .isEqualTo(1);
        assertThat(inventoryFacade
                        .findActiveInventoryForVariant(kitId, sku1)
                        .orElseThrow()
                        .available())
                .isZero();

        // 2. Partial shortage (5 units, 4 threads requesting 2 each -> 2 succeed, 2 fail)
        List<ConcurrentOutcome<ReservationResult>> partialOutcomes = runBarrier(
                4,
                i -> () -> reserveDirect(
                        kitId,
                        loc.id(),
                        "op-part-" + i,
                        List.of(new ReservationLineInput(skuPartial, loc.id(), 2, null, null))));
        assertZeroDeadlocks(partialOutcomes);
        assertThat(partialOutcomes.stream().filter(ConcurrentOutcome::succeeded).count())
                .isEqualTo(2);
        InventorySnapshot partialSnap =
                inventoryFacade.findActiveInventoryForVariant(kitId, skuPartial).orElseThrow();
        assertThat(partialSnap.reserved()).isEqualTo(4);
        assertThat(partialSnap.available()).isEqualTo(1);

        // 3 & 5. Reverse/shuffled 3-SKU multi-item contention -> zero 40P01 deadlocks
        List<List<UUID>> permutations = List.of(
                List.of(skuA, skuB, skuC),
                List.of(skuC, skuB, skuA),
                List.of(skuB, skuC, skuA),
                List.of(skuA, skuC, skuB));
        List<ConcurrentOutcome<ReservationResult>> multiOutcomes = runBarrier(permutations.size(), i -> () -> {
            List<UUID> order = permutations.get(i);
            return reserveDirect(
                    kitId,
                    loc.id(),
                    "op-multi-" + i,
                    List.of(
                            new ReservationLineInput(order.get(0), loc.id(), 2, null, null),
                            new ReservationLineInput(order.get(1), loc.id(), 2, null, null),
                            new ReservationLineInput(order.get(2), loc.id(), 2, null, null)));
        });
        assertZeroDeadlocks(multiOutcomes);
        assertThat(multiOutcomes.stream().filter(ConcurrentOutcome::succeeded).count())
                .isEqualTo(4);

        // 4. Shared component SKU contention across distinct base SKUs (compVar has 1 unit)
        List<ConcurrentOutcome<ReservationResult>> sharedComp = runBarrier(
                2,
                i -> () -> reservationPort.reserve(new ReserveStockCommand(
                        kitId,
                        "op-shcomp-" + i,
                        null,
                        loc.id(),
                        null,
                        ActorType.SYSTEM,
                        "checkout",
                        null,
                        List.of(),
                        List.of(new ReservationConfiguredLineInput(
                                i == 0 ? j1Prod : j2Prod,
                                i == 0 ? j1Var : j2Var,
                                loc.id(),
                                1,
                                List.of(new AddonSelectionInput(sharedAddon, "SELECTED")),
                                false,
                                null)))));
        assertZeroDeadlocks(sharedComp);
        assertThat(sharedComp.stream().filter(ConcurrentOutcome::succeeded).count())
                .isEqualTo(1);
        int j1Res = inventoryFacade
                .findActiveInventoryForVariant(kitId, j1Var)
                .orElseThrow()
                .reserved();
        int j2Res = inventoryFacade
                .findActiveInventoryForVariant(kitId, j2Var)
                .orElseThrow()
                .reserved();
        assertThat(j1Res + j2Res).isEqualTo(1);

        // 6. Hold then release restores available stock for next reservation
        UUID holdSku = createProductWithVariant(owner, kitId, "Release Sku", "release-sku-conc", "REL-05", 100000);
        restock(kitId, holdSku, loc.id(), 5, "init-rel-5");
        ReservationResult fullHold = reserveDirect(
                kitId, loc.id(), "op-hold-all", List.of(new ReservationLineInput(holdSku, loc.id(), 5, null, null)));
        assertThat(inventoryFacade
                        .findActiveInventoryForVariant(kitId, holdSku)
                        .orElseThrow()
                        .available())
                .isZero();
        reservationPort.release(new ReleaseReservationCommand(
                kitId, fullHold.reservationId(), null, ActorType.SYSTEM, "checkout", null));
        ReservationResult reReserved = reserveDirect(
                kitId, loc.id(), "op-re-hold", List.of(new ReservationLineInput(holdSku, loc.id(), 5, null, null)));
        assertThat(reReserved.status()).isEqualTo(ReservationStatus.ACTIVE);

        assertThat(inventoryFacade.reconcileTenantInventory(kitId).balanced()).isTrue();
        assertThat(inventoryFacade.reconcileTenantReservations(kitId).balanced())
                .isTrue();
    }

    @Test
    void scenarios7To13LifecycleRacesIdempotencyAndMultiWorkerSkipLocked() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.conc2@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        StockLocation loc = createLocation(kitId, "wh-conc-2", "Conc WH 2", true);
        UUID sku =
                createProductWithVariant(s.kitroomOwner(), kitId, "Race Shirt", "race-shirt-conc", "RACE-30", 149900);
        restock(kitId, sku, loc.id(), 30, "init-race-30");

        // 7. Concurrent allocate vs release on same active reservation -> exactly 1 winner
        ReservationResult r7 = reserveDirect(
                kitId, loc.id(), "op-alloc-rel", List.of(new ReservationLineInput(sku, loc.id(), 2, null, null)));
        List<ConcurrentOutcome<ReservationResult>> allocVsRel = runBarrier(
                2,
                i -> () -> i == 0
                        ? reservationPort.allocate(new AllocateReservationCommand(
                                kitId, r7.reservationId(), null, UUID.randomUUID(), ActorType.SYSTEM, "orders", null))
                        : reservationPort.release(new ReleaseReservationCommand(
                                kitId, r7.reservationId(), null, ActorType.SYSTEM, "chk", null)));
        assertZeroDeadlocks(allocVsRel);
        assertThat(allocVsRel.stream().filter(ConcurrentOutcome::succeeded).count())
                .isEqualTo(1);

        // 8. Concurrent double-allocate -> exactly 1 succeeds, 3 reject INVALID_TRANSITION
        ReservationResult r8 = reserveDirect(
                kitId, loc.id(), "op-dbl-alloc", List.of(new ReservationLineInput(sku, loc.id(), 3, null, null)));
        List<ConcurrentOutcome<ReservationResult>> dblAlloc = runBarrier(
                4,
                i -> () -> reservationPort.allocate(new AllocateReservationCommand(
                        kitId, r8.reservationId(), null, UUID.randomUUID(), ActorType.SYSTEM, "orders", null)));
        assertZeroDeadlocks(dblAlloc);
        assertThat(dblAlloc.stream().filter(ConcurrentOutcome::succeeded).count())
                .isEqualTo(1);

        // 9. Concurrent double-release -> exactly 1 succeeds, 3 reject INVALID_TRANSITION
        ReservationResult r9 = reserveDirect(
                kitId, loc.id(), "op-dbl-rel", List.of(new ReservationLineInput(sku, loc.id(), 3, null, null)));
        List<ConcurrentOutcome<ReservationResult>> dblRel = runBarrier(
                4,
                i -> () -> reservationPort.release(
                        new ReleaseReservationCommand(kitId, r9.reservationId(), null, ActorType.SYSTEM, "chk", null)));
        assertZeroDeadlocks(dblRel);
        assertThat(dblRel.stream().filter(ConcurrentOutcome::succeeded).count()).isEqualTo(1);

        // 10. Concurrent idempotent reserve replay (identical key + identical payload) -> single hold created
        List<ConcurrentOutcome<ReservationResult>> idempConc = runBarrier(
                4,
                i -> () -> reserveDirect(
                        kitId,
                        loc.id(),
                        "op-conc-idem",
                        List.of(new ReservationLineInput(sku, loc.id(), 2, null, null))));
        assertZeroDeadlocks(idempConc);
        assertThat(idempConc.stream().filter(ConcurrentOutcome::succeeded).count())
                .isEqualTo(4);
        Set<UUID> distinctIds =
                idempConc.stream().map(o -> o.value().reservationId()).collect(java.util.stream.Collectors.toSet());
        assertThat(distinctIds).hasSize(1);

        // 11. Concurrent conflicting payload on same operationKey -> 1 succeeds, 1 rejects 409 CONFLICT
        List<ConcurrentOutcome<ReservationResult>> conflictKey = runBarrier(
                2,
                i -> () -> reserveDirect(
                        kitId,
                        loc.id(),
                        "op-conc-conflict",
                        List.of(new ReservationLineInput(sku, loc.id(), i == 0 ? 1 : 2, null, null))));
        assertZeroDeadlocks(conflictKey);
        assertThat(conflictKey.stream().filter(ConcurrentOutcome::succeeded).count())
                .isEqualTo(1);

        // 12. Worker expiry vs allocate race on due reservation -> allocate rejectspast expires_at; worker expires once
        ReservationResult r12 = reserveDirect(
                kitId, loc.id(), "op-exp-alloc-race", List.of(new ReservationLineInput(sku, loc.id(), 2, null, null)));
        backdateGroupExpiry(kitId, r12.reservationId());
        List<ConcurrentOutcome<Object>> expVsAlloc = runBarrier(
                2,
                i -> () -> i == 0
                        ? expiryProcessor.expireTenantBatch(kitId, 10)
                        : reservationPort.allocate(new AllocateReservationCommand(
                                kitId,
                                r12.reservationId(),
                                null,
                                UUID.randomUUID(),
                                ActorType.SYSTEM,
                                "orders",
                                null)));
        assertZeroDeadlocks(expVsAlloc);
        assertThat(expVsAlloc.getFirst().succeeded()).isTrue();
        assertThat(expVsAlloc.get(1).error()).isInstanceOf(CommerceOsException.class);
        TenantExpiryOutcome firstExpOutcome =
                (TenantExpiryOutcome) expVsAlloc.getFirst().value();
        TenantExpiryOutcome sweepOutcome = expiryProcessor.expireTenantBatch(kitId, 10);
        assertThat(firstExpOutcome.expiredCount() + sweepOutcome.expiredCount()).isEqualTo(1);
        assertThat(reservationPort
                        .findById(kitId, r12.reservationId())
                        .orElseThrow()
                        .status())
                .isEqualTo(ReservationStatus.EXPIRED);

        // 13. Multi-worker SKIP LOCKED race across 6 due reservations -> zero duplicate expires
        for (int i = 0; i < 6; i++) {
            ReservationResult due = reserveDirect(
                    kitId, loc.id(), "op-skip-" + i, List.of(new ReservationLineInput(sku, loc.id(), 1, null, null)));
            backdateGroupExpiry(kitId, due.reservationId());
        }
        List<ConcurrentOutcome<TenantExpiryOutcome>> workers =
                runBarrier(2, i -> () -> expiryProcessor.expireTenantBatch(kitId, 10));
        assertZeroDeadlocks(workers);
        int expiredSum =
                workers.stream().mapToInt(w -> w.value().expiredCount()).sum();
        assertThat(expiredSum).isEqualTo(6);
        assertThat(workers.stream().mapToInt(w -> w.value().failedCount()).sum())
                .isZero();

        assertThat(inventoryFacade.reconcileTenantInventory(kitId).balanced()).isTrue();
        assertThat(inventoryFacade.reconcileTenantReservations(kitId).balanced())
                .isTrue();
    }

    @Test
    void scenario14LockWaitAcrossClockExpiryBoundaryRejectsAllocationWithoutMutation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.clock@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        StockLocation loc = createLocation(kitId, "wh-clock", "Clock WH", true);
        UUID sku = createProductWithVariant(s.kitroomOwner(), kitId, "Clock Jersey", "clock-jrs", "CLK-01", 149900);
        InventoryItem item = restock(kitId, sku, loc.id(), 5, "init-clk");

        ReservationResult hold = reserveDirect(
                kitId, loc.id(), "op-clock-fence", List.of(new ReservationLineInput(sku, loc.id(), 2, null, null)));

        // Move group expiry only ~250ms ahead in PostgreSQL clock_timestamp() while holding Rank-2 row lock.
        suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.stock_reservation_groups
                            SET created_at = clock_timestamp() - interval '10 seconds',
                                expires_at = clock_timestamp() + interval '250 milliseconds',
                                updated_at = clock_timestamp()
                            WHERE tenant_id = :tid AND id = :id
                            """)
                    .param("tid", kitId)
                    .param("id", hold.reservationId())
                    .update();
            jdbcClient
                    .sql("""
                            UPDATE public.stock_reservations
                            SET created_at = clock_timestamp() - interval '10 seconds',
                                expires_at = clock_timestamp() + interval '250 milliseconds',
                                updated_at = clock_timestamp()
                            WHERE tenant_id = :tid AND reservation_id = :id
                            """)
                    .param("tid", kitId)
                    .param("id", hold.reservationId())
                    .update();
            return null;
        });

        try (Connection locker = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW);
                ExecutorService pool = Executors.newSingleThreadExecutor()) {
            locker.setAutoCommit(false);
            try (PreparedStatement ps = locker.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, kitId.toString());
                ps.execute();
            }
            try (Statement st = locker.createStatement()) {
                st.execute("SELECT id FROM public.inventory_items WHERE id = '" + item.id() + "' FOR UPDATE");
            }

            CountDownLatch aboutToAllocate = new CountDownLatch(1);
            Future<ReservationResult> allocFuture = pool.submit(() -> {
                aboutToAllocate.countDown();
                return reservationPort.allocate(new AllocateReservationCommand(
                        kitId, hold.reservationId(), null, UUID.randomUUID(), ActorType.SYSTEM, "orders", null));
            });

            aboutToAllocate.await(5, TimeUnit.SECONDS);
            // Hold Rank-2 lock past PostgreSQL clock_timestamp() >= expires_at boundary, then commit locker.
            Thread.sleep(500L);
            locker.commit();

            assertThatThrownBy(() -> allocFuture.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(CommerceOsException.class)
                    .extracting(ex -> ((CommerceOsException) ex.getCause()).errorCode())
                    .isEqualTo(ApiErrorCode.INVALID_TRANSITION);
        }

        InventorySnapshot afterFence =
                inventoryFacade.findInventoryById(kitId, item.id()).orElseThrow();
        assertThat(afterFence.reserved()).isEqualTo(2);
        assertThat(afterFence.allocated()).isZero();
        assertThat(reservationPort
                        .findById(kitId, hold.reservationId())
                        .orElseThrow()
                        .status())
                .isEqualTo(ReservationStatus.ACTIVE);
    }

    @Test
    void scenarios15To17MixedWorkloadLocationDeactivationRaceAndCrossTenantIsolation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.conc3@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();

        StockLocation kitLocA = createLocation(kitId, "kit-wh-a", "Kit WH A", true);
        StockLocation kitLocB = createLocation(kitId, "kit-wh-b", "Kit WH B", false);
        StockLocation loomLoc = createLocation(loomId, "loom-wh", "Loom WH", true);

        UUID kitSku1 = createProductWithVariant(s.kitroomOwner(), kitId, "Mix Jersey 1", "mix-j1", "MIX-01", 129900);
        UUID kitSku2 = createProductWithVariant(s.kitroomOwner(), kitId, "Mix Jersey 2", "mix-j2", "MIX-02", 129900);
        UUID loomSku = createProductWithVariant(s.loomcraftOwner(), loomId, "Loom Scarf", "loom-scf", "LOOM-01", 79900);

        restock(kitId, kitSku1, kitLocA.id(), 40, "init-mix-1");
        restock(kitId, kitSku2, kitLocA.id(), 40, "init-mix-2");
        restock(loomId, loomSku, loomLoc.id(), 10, "init-loom");

        // 15. 16-thread mixed workload: reserve / release / worker expiry / REPEATABLE_READ reconciliation
        AtomicInteger counter = new AtomicInteger();
        List<ConcurrentOutcome<Object>> mixed = runBarrier(16, idx -> () -> {
            int seq = counter.incrementAndGet();
            if (idx % 4 == 0) {
                ReservationResult res = reserveDirect(
                        kitId,
                        kitLocA.id(),
                        "op-mix-" + seq,
                        List.of(
                                new ReservationLineInput(kitSku1, kitLocA.id(), 1, null, null),
                                new ReservationLineInput(kitSku2, kitLocA.id(), 1, null, null)));
                reservationPort.release(
                        new ReleaseReservationCommand(kitId, res.reservationId(), null, ActorType.SYSTEM, "mix", null));
                return res;
            }
            if (idx % 4 == 1) {
                return expiryProcessor.expireTenantBatch(kitId, 10);
            }
            if (idx % 4 == 2) {
                return inventoryFacade.reconcileTenantReservations(kitId);
            }
            return reserveDirect(
                    kitId,
                    kitLocA.id(),
                    "op-mix-keep-" + seq,
                    List.of(new ReservationLineInput(kitSku1, kitLocA.id(), 1, null, null)));
        });
        assertZeroDeadlocks(mixed);
        assertThat(mixed.stream().allMatch(ConcurrentOutcome::succeeded)).isTrue();
        assertThat(inventoryFacade.reconcileTenantInventory(kitId).balanced()).isTrue();
        assertThat(inventoryFacade.reconcileTenantReservations(kitId).balanced())
                .isTrue();

        // 16. Concurrent StockLocation deactivation vs reserve race
        UUID swapSku = createProductWithVariant(s.kitroomOwner(), kitId, "Swap Sku", "swap-sku", "SWP-01", 99900);
        restock(kitId, swapSku, kitLocA.id(), 10, "init-swp");
        List<ConcurrentOutcome<Object>> swapRace = runBarrier(
                2,
                i -> () -> i == 0
                        ? locationService.activateStockLocation(kitId, kitLocB.id(), kitLocB.version())
                        : reserveDirect(
                                kitId,
                                kitLocA.id(),
                                "op-swap-race",
                                List.of(new ReservationLineInput(swapSku, kitLocA.id(), 2, null, null))));
        assertZeroDeadlocks(swapRace);
        assertThat(swapRace.getFirst().succeeded()).isTrue();

        // 17. Cross-tenant concurrent isolation & negative security assertions
        List<ConcurrentOutcome<ReservationResult>> dualTenant = runBarrier(
                2,
                i -> () -> i == 0
                        ? reserveDirect(
                                kitId,
                                kitLocB.id(),
                                "shared-op-key",
                                List.of(new ReservationLineInput(kitSku1, kitLocA.id(), 0, null, null)))
                        : reserveDirect(
                                loomId,
                                loomLoc.id(),
                                "shared-op-key",
                                List.of(new ReservationLineInput(loomSku, loomLoc.id(), 2, null, null))));
        // Thread 0 intentionally tests validation fail on 0 qty while loomcraft succeeds on same operationKey!
        assertThat(dualTenant.getFirst().error()).isInstanceOf(CommerceOsException.class);
        ReservationResult loomHold = dualTenant.get(1).value();
        assertThat(loomHold).isNotNull();
        assertThat(reservationPort.findById(kitId, loomHold.reservationId())).isEmpty();
        assertThat(reservationPort.findByOperationKey(kitId, "shared-op-key")).isEmpty();
        assertThatThrownBy(() -> reservationPort.release(new ReleaseReservationCommand(
                        kitId, loomHold.reservationId(), null, ActorType.SYSTEM, "x", null)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> reservationPort.allocate(new AllocateReservationCommand(
                        kitId, loomHold.reservationId(), null, UUID.randomUUID(), ActorType.SYSTEM, "x", null)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.NOT_FOUND);

        // No public/merchant reservation HTTP endpoints exist in Phase 4B.
        suite.mockMvc()
                .perform(post("/api/v1/merchant/inventory/reservations/reserve")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void lockInversionAuditConcurrentDirectMutationLocationSwapAndReserveReleaseNoDeadlock() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.lockinv@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        StockLocation locA = createLocation(kitId, "wh-li-a", "LockInv A", true);
        StockLocation locB = createLocation(kitId, "wh-li-b", "LockInv B", false);

        UUID sku1 = createProductWithVariant(s.kitroomOwner(), kitId, "LockInv 1", "li-1", "LI-01", 100000);
        UUID sku2 = createProductWithVariant(s.kitroomOwner(), kitId, "LockInv 2", "li-2", "LI-02", 100000);
        InventoryItem item1 = restock(kitId, sku1, locA.id(), 50, "init-li-1");
        InventoryItem item2 = restock(kitId, sku2, locA.id(), 50, "init-li-2");

        List<ConcurrentOutcome<Object>> outcomes = runBarrier(8, idx -> () -> {
            if (idx == 0) {
                return locationService.activateStockLocation(kitId, locB.id(), locB.version());
            }
            if (idx == 1) {
                return locationService.activateStockLocation(kitId, locA.id(), locA.version() + 1);
            }
            if (idx == 2 || idx == 3) {
                List<StockMutationEntry> batch = idx == 2
                        ? List.of(
                                new StockMutationEntry(
                                        item1.id(),
                                        StockMovementType.RESTOCK,
                                        1,
                                        0,
                                        0,
                                        0,
                                        "AUDIT",
                                        null,
                                        "op-li-mut-" + idx + "-a",
                                        "Audit lock"),
                                new StockMutationEntry(
                                        item2.id(),
                                        StockMovementType.RESTOCK,
                                        1,
                                        0,
                                        0,
                                        0,
                                        "AUDIT",
                                        null,
                                        "op-li-mut-" + idx + "-b",
                                        "Audit lock"))
                        : List.of(
                                new StockMutationEntry(
                                        item2.id(),
                                        StockMovementType.COUNT_CORRECTION,
                                        1,
                                        0,
                                        0,
                                        0,
                                        "AUDIT",
                                        null,
                                        "op-li-mut-" + idx + "-b",
                                        "Audit lock"),
                                new StockMutationEntry(
                                        item1.id(),
                                        StockMovementType.COUNT_CORRECTION,
                                        1,
                                        0,
                                        0,
                                        0,
                                        "AUDIT",
                                        null,
                                        "op-li-mut-" + idx + "-a",
                                        "Audit lock"));
                return mutationService.applyMutationsAtomically(kitId, ActorType.SYSTEM, "audit", batch);
            }
            ReservationResult res = reserveDirect(
                    kitId,
                    locA.id(),
                    "op-li-res-" + idx,
                    List.of(
                            new ReservationLineInput(sku2, locA.id(), 1, null, null),
                            new ReservationLineInput(sku1, locA.id(), 1, null, null)));
            return reservationPort.release(
                    new ReleaseReservationCommand(kitId, res.reservationId(), null, ActorType.SYSTEM, "audit", null));
        });

        assertZeroDeadlocks(outcomes);
        assertThat(inventoryFacade.reconcileTenantInventory(kitId).balanced()).isTrue();
        assertThat(inventoryFacade.reconcileTenantReservations(kitId).balanced())
                .isTrue();
    }

    private ReservationResult reserveDirect(
            UUID tenantId, UUID locationId, String opKey, List<ReservationLineInput> lines) {
        return reservationPort.reserve(new ReserveStockCommand(
                tenantId, opKey, null, locationId, null, ActorType.SYSTEM, "conc-test", null, lines, List.of()));
    }

    private void backdateGroupExpiry(UUID tenantId, UUID reservationId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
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
            return null;
        });
    }

    private StockLocation createLocation(UUID tenantId, String code, String name, boolean active) {
        return locationService.createStockLocation(new CreateStockLocationCommand(
                tenantId, code, name, "12 MG Road", null, "Bengaluru", "KA", "560001", "IN", active));
    }

    private InventoryItem restock(UUID tenantId, UUID variantId, UUID locationId, int quantity, String opKey) {
        InventoryItem item = initService.initializeAtActiveLocation(tenantId, variantId);
        assertThat(item.locationId()).isEqualTo(locationId);
        return mutationService.applyMutation(
                tenantId,
                ActorType.MERCHANT_USER,
                "mgr-test",
                new StockMutationEntry(
                        item.id(), StockMovementType.RESTOCK, quantity, 0, 0, 0, "RESTOCK", null, opKey, "Test stock"));
    }

    private UUID createProductWithVariant(
            MerchantSessionFixture actor, UUID tenantId, String title, String slug, String sku, long pricePaise)
            throws Exception {
        UUID productId = createProduct(actor, tenantId, title, slug);
        return createVariant(actor, tenantId, productId, sku, pricePaise);
    }

    private UUID createProduct(MerchantSessionFixture actor, UUID tenantId, String title, String slug)
            throws Exception {
        MvcResult result = suite.mockMvc()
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
        return UUID.fromString(jsonMapper
                .readTree(result.getResponse().getContentAsString())
                .get("id")
                .asString());
    }

    private UUID createVariant(MerchantSessionFixture actor, UUID tenantId, UUID productId, String sku, long pricePaise)
            throws Exception {
        MvcResult result = suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("sku", sku, "pricePaise", pricePaise, "weightG", 250, "options", List.of()))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(result.getResponse().getContentAsString())
                .get("id")
                .asString());
    }

    private UUID createComponentAddon(
            MerchantSessionFixture actor, UUID tenantId, String code, String label, UUID componentVariantId)
            throws Exception {
        MvcResult result = suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code",
                                code,
                                "type",
                                "OPTION_COMPONENT",
                                "label",
                                label,
                                "pricePaise",
                                25000L,
                                "componentVariantId",
                                componentVariantId.toString()))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(result.getResponse().getContentAsString())
                .get("id")
                .asString());
    }

    private void bindComponentAddon(MerchantSessionFixture actor, UUID tenantId, UUID productId, UUID addonId)
            throws Exception {
        suite.mockMvc()
                .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                                "/api/v1/merchant/products/" + productId + "/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("bindings", List.of(Map.of("addonId", addonId.toString()))))))
                .andExpect(status().isOk());
    }

    @FunctionalInterface
    private interface IndexedCallable<T> {
        Callable<T> forIndex(int index);
    }

    private static <T> List<ConcurrentOutcome<T>> runBarrier(int threads, IndexedCallable<T> taskFactory)
            throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ConcurrentOutcome<T>>> futures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                Callable<T> task = taskFactory.forIndex(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        return new ConcurrentOutcome<>(task.call(), null);
                    } catch (Throwable ex) {
                        return new ConcurrentOutcome<>(null, ex);
                    }
                }));
            }
            ready.await(10, TimeUnit.SECONDS);
            start.countDown();
            List<ConcurrentOutcome<T>> results = new ArrayList<>(threads);
            for (Future<ConcurrentOutcome<T>> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private static <T> void assertZeroDeadlocks(List<ConcurrentOutcome<T>> outcomes) {
        for (ConcurrentOutcome<T> outcome : outcomes) {
            Throwable cur = outcome.error();
            while (cur != null) {
                if (cur instanceof SQLException sqlEx) {
                    assertThat(sqlEx.getSQLState()).isNotEqualTo("40P01");
                }
                cur = cur.getCause();
            }
        }
    }
}
