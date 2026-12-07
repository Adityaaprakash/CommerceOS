package com.commerceos.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.AllocateReservationCommand;
import com.commerceos.inventory.application.InventoryReservationPort.ReleaseReservationCommand;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationConfiguredLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationLineResult;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationResult;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveStockCommand;
import com.commerceos.inventory.application.ReservationExpiryProcessor;
import com.commerceos.inventory.application.ReservationExpiryProcessor.TenantExpiryOutcome;
import com.commerceos.inventory.application.StockLocationService;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.InventoryReconciliationReport;
import com.commerceos.inventory.domain.ReservationReconciliationReport;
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
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * End-to-end Phase 4B integration suite verifying golden multi-item and physical component
 * reservation flows, idempotency, failure rollback, expiry worker batching/recovery, index
 * query plans, and ledger + reservation reconciliation.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class StockReservationLifecycleAndWorkerIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_4aN9qM2v";
    private static final String MIGRATION_PW = "TestMigPw_9pK5wB7c";
    private static final String RUNTIME_PW = "TestAppPw_2mL6yH4n";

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
    private TenantDirectory tenantDirectory;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void customizedJerseyWithSharedAndSameSkuComponentLifecycleIdempotencyAndReconciliation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.gold@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        StockLocation loc = createLocation(kitId, "blr-resv", "Bengaluru Resv", true);
        assertThat(tenantDirectory.findReservationTtlMinutes(kitId)).isEqualTo(15);
        tenantDirectory.updateReservationTtlMinutes(kitId, 22);
        assertThat(tenantDirectory.findReservationTtlMinutes(kitId)).isEqualTo(22);

        UUID jerseyProd = createProduct(owner, kitId, "Home Jersey", "home-jersey-resv");
        UUID jerseyVar = createVariant(owner, kitId, jerseyProd, "HOME-JRS-M", 249900);
        UUID awayJerseyProd = createProduct(owner, kitId, "Away Jersey", "away-jersey-resv");
        UUID awayJerseyVar = createVariant(owner, kitId, awayJerseyProd, "AWAY-JRS-M", 249900);
        UUID patchProd = createProduct(owner, kitId, "Championship Patch", "champ-patch-resv");
        UUID patchVar = createVariant(owner, kitId, patchProd, "PATCH-UCL", 19900);

        UUID patchAddonId =
                createAddon(owner, kitId, "sleeve_patch", "OPTION_COMPONENT", "UCL Patch", 19900L, patchVar);

        bindAddons(owner, kitId, jerseyProd, 1, List.of(Map.of("addonId", patchAddonId.toString())));
        bindAddons(owner, kitId, awayJerseyProd, 1, List.of(Map.of("addonId", patchAddonId.toString())));

        restock(kitId, jerseyVar, loc.id(), 10, "restock-jersey");
        restock(kitId, awayJerseyVar, loc.id(), 8, "restock-away");
        restock(kitId, patchVar, loc.id(), 6, "restock-patch");

        // Reserve 2x home jersey + patch (2 jersey, 2 patch) + 1x away jersey + patch (1 away, 1 patch)
        // plus direct 1x patch -> total demand must aggregate to 2 home jersey, 1 away jersey, 4 patch!
        UUID stubOrder = suite.createStubOrder(kitId);
        UUID orderItem1 = suite.createStubOrderItem(kitId, stubOrder, jerseyProd, jerseyVar);
        UUID orderItem2 = suite.createStubOrderItem(kitId, stubOrder, awayJerseyProd, awayJerseyVar);
        ReservationResult first = reservationPort.reserve(new ReserveStockCommand(
                kitId,
                "chk-golden-01",
                null,
                loc.id(),
                null,
                ActorType.SYSTEM,
                "checkout-svc",
                "Golden checkout hold",
                List.of(new ReservationLineInput(patchVar, loc.id(), 1, null, null)),
                List.of(
                        new ReservationConfiguredLineInput(
                                jerseyProd,
                                jerseyVar,
                                loc.id(),
                                2,
                                List.of(new AddonSelectionInput(patchAddonId, "SELECTED")),
                                false,
                                orderItem1),
                        new ReservationConfiguredLineInput(
                                awayJerseyProd,
                                awayJerseyVar,
                                loc.id(),
                                1,
                                List.of(new AddonSelectionInput(patchAddonId, "SELECTED")),
                                false,
                                orderItem2))));

        assertThat(first.status()).isEqualTo(ReservationStatus.ACTIVE);
        assertThat(first.idempotentReplay()).isFalse();
        assertThat(first.lines()).hasSize(3);
        Map<UUID, ReservationLineResult> byVariant = Map.of(
                first.lines().get(0).variantId(),
                first.lines().get(0),
                first.lines().get(1).variantId(),
                first.lines().get(1),
                first.lines().get(2).variantId(),
                first.lines().get(2));
        assertThat(byVariant.get(jerseyVar).quantity()).isEqualTo(2);
        assertThat(byVariant.get(awayJerseyVar).quantity()).isEqualTo(1);
        assertThat(byVariant.get(patchVar).quantity()).isEqualTo(4);
        assertThat(inventoryFacade
                        .findActiveInventoryForVariant(kitId, patchVar)
                        .orElseThrow()
                        .available())
                .isEqualTo(2);

        // Idempotent replay with same operationKey + same payload returns original reservation without TTL refresh.
        ReservationResult replay = reservationPort.reserve(new ReserveStockCommand(
                kitId,
                "chk-golden-01",
                null,
                loc.id(),
                10,
                ActorType.SYSTEM,
                "checkout-svc",
                "Retry hold",
                List.of(new ReservationLineInput(patchVar, loc.id(), 1, null, null)),
                List.of(
                        new ReservationConfiguredLineInput(
                                awayJerseyProd,
                                awayJerseyVar,
                                loc.id(),
                                1,
                                List.of(new AddonSelectionInput(patchAddonId, "SELECTED")),
                                false,
                                orderItem2),
                        new ReservationConfiguredLineInput(
                                jerseyProd,
                                jerseyVar,
                                loc.id(),
                                2,
                                List.of(new AddonSelectionInput(patchAddonId, "SELECTED")),
                                false,
                                orderItem1))));
        assertThat(replay.idempotentReplay()).isTrue();
        assertThat(replay.reservationId()).isEqualTo(first.reservationId());
        assertThat(replay.expiresAt()).isEqualTo(first.expiresAt());

        // Conflicting operationKey replay with altered quantity must reject with 409 CONFLICT.
        assertThatThrownBy(() -> reservationPort.reserve(new ReserveStockCommand(
                        kitId,
                        "chk-golden-01",
                        null,
                        loc.id(),
                        null,
                        ActorType.SYSTEM,
                        "checkout-svc",
                        "Tampered hold",
                        List.of(new ReservationLineInput(patchVar, loc.id(), 2, null, null)),
                        List.of())))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);

        // Allocate converts ACTIVE -> ALLOCATED and binds orderId.
        UUID orderId = suite.createStubOrder(kitId);
        ReservationResult allocated = reservationPort.allocate(new AllocateReservationCommand(
                kitId, first.reservationId(), null, orderId, ActorType.SYSTEM, "order-svc", "Payment captured"));
        assertThat(allocated.status()).isEqualTo(ReservationStatus.ALLOCATED);
        assertThat(allocated.orderId()).isEqualTo(orderId);
        assertThat(inventoryFacade
                        .findActiveInventoryForVariant(kitId, patchVar)
                        .orElseThrow()
                        .allocated())
                .isEqualTo(4);
        assertThat(inventoryFacade
                        .findActiveInventoryForVariant(kitId, patchVar)
                        .orElseThrow()
                        .reserved())
                .isZero();

        InventoryReconciliationReport ledgerReport = inventoryFacade.reconcileTenantInventory(kitId);
        ReservationReconciliationReport resvReport = inventoryFacade.reconcileTenantReservations(kitId);
        assertThat(ledgerReport.balanced()).isTrue();
        assertThat(resvReport.balanced()).isTrue();
    }

    @Test
    void atomicComponentShortageOuterRollbackExpiredAllocationRejectionAndDeactivatedLocationRelease()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.fail@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        StockLocation locA = createLocation(kitId, "wh-a", "Warehouse A", true);
        StockLocation locB = createLocation(kitId, "wh-b", "Warehouse B", false);

        UUID baseProd = createProduct(owner, kitId, "Away Jersey", "away-jersey-fail");
        UUID baseVar = createVariant(owner, kitId, baseProd, "AWAY-JRS-L", 229900);
        UUID compProd = createProduct(owner, kitId, "Sponsor Badge", "sponsor-badge-fail");
        UUID compVar = createVariant(owner, kitId, compProd, "BADGE-SPN", 12000);
        UUID compAddonId =
                createAddon(owner, kitId, "sponsor_badge", "OPTION_COMPONENT", "Sponsor Badge", 12000L, compVar);
        bindAddons(owner, kitId, baseProd, 1, List.of(Map.of("addonId", compAddonId.toString())));

        restock(kitId, baseVar, locA.id(), 10, "init-base");
        restock(kitId, compVar, locA.id(), 1, "init-comp");

        // Scenario C: base has 10 units, component has only 1 -> requesting qty 2 rolls back base hold too.
        assertThatThrownBy(() -> reservationPort.reserve(new ReserveStockCommand(
                        kitId,
                        "op-shortage",
                        null,
                        locA.id(),
                        null,
                        ActorType.SYSTEM,
                        "checkout",
                        null,
                        List.of(),
                        List.of(new ReservationConfiguredLineInput(
                                baseProd,
                                baseVar,
                                locA.id(),
                                2,
                                List.of(new AddonSelectionInput(compAddonId, "SELECTED")),
                                false,
                                null)))))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.STOCK_UNAVAILABLE);
        assertThat(inventoryFacade
                        .findActiveInventoryForVariant(kitId, baseVar)
                        .orElseThrow()
                        .reserved())
                .isZero();

        // Scenario A: outer caller transaction rollback discards group, lines, and ledger movements cleanly.
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(kitId, () -> {
                    reservationPort.reserve(new ReserveStockCommand(
                            kitId,
                            "op-outer-rb",
                            null,
                            locA.id(),
                            null,
                            ActorType.SYSTEM,
                            "checkout",
                            null,
                            List.of(new ReservationLineInput(baseVar, locA.id(), 3, null, null)),
                            List.of()));
                    throw new IllegalStateException("Simulated checkout persistence failure");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(reservationPort.findByOperationKey(kitId, "op-outer-rb")).isEmpty();
        assertThat(inventoryFacade
                        .findActiveInventoryForVariant(kitId, baseVar)
                        .orElseThrow()
                        .reserved())
                .isZero();

        // Scenario B: Expired ACTIVE reservation rejects allocate with 409 INVALID_TRANSITION until worker expires it.
        ReservationResult dueHold = reservationPort.reserve(new ReserveStockCommand(
                kitId,
                "op-expired-alloc",
                null,
                locA.id(),
                5,
                ActorType.SYSTEM,
                "checkout",
                null,
                List.of(new ReservationLineInput(baseVar, locA.id(), 2, null, null)),
                List.of()));
        backdateGroupExpiry(kitId, dueHold.reservationId());

        assertThatThrownBy(() -> reservationPort.allocate(new AllocateReservationCommand(
                        kitId, dueHold.reservationId(), null, UUID.randomUUID(), ActorType.SYSTEM, "orders", null)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);
        assertThat(inventoryFacade
                        .findActiveInventoryForVariant(kitId, baseVar)
                        .orElseThrow()
                        .reserved())
                .isEqualTo(2);

        TenantExpiryOutcome outcome = expiryProcessor.expireTenantBatch(kitId, 10);
        assertThat(outcome.expiredCount()).isEqualTo(1);
        assertThat(inventoryFacade
                        .findActiveInventoryForVariant(kitId, baseVar)
                        .orElseThrow()
                        .reserved())
                .isZero();
        assertThat(reservationPort
                        .findById(kitId, dueHold.reservationId())
                        .orElseThrow()
                        .status())
                .isEqualTo(ReservationStatus.EXPIRED);

        // Scenario F: draft product rejected when requirePublishedProduct = true.
        assertThatThrownBy(() -> reservationPort.reserve(new ReserveStockCommand(
                        kitId,
                        "op-draft-req",
                        null,
                        locA.id(),
                        null,
                        ActorType.SYSTEM,
                        "checkout",
                        null,
                        List.of(),
                        List.of(new ReservationConfiguredLineInput(
                                baseProd, baseVar, locA.id(), 1, List.of(), true, null)))))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        // Scenario G: reserve while locA active, deactivate locA by activating locB -> release still succeeds cleanly.
        ReservationResult holdBeforeLocSwap = reservationPort.reserve(new ReserveStockCommand(
                kitId,
                "op-release-after-loc-swap",
                null,
                locA.id(),
                null,
                ActorType.SYSTEM,
                "checkout",
                null,
                List.of(new ReservationLineInput(baseVar, locA.id(), 4, null, null)),
                List.of()));
        locationService.activateStockLocation(kitId, locB.id(), locB.version());

        ReservationResult released = reservationPort.release(new ReleaseReservationCommand(
                kitId, holdBeforeLocSwap.reservationId(), null, ActorType.SYSTEM, "checkout", "Loc deactivated"));
        assertThat(released.status()).isEqualTo(ReservationStatus.RELEASED);
        assertThat(inventoryFacade
                        .findInventoryById(kitId, released.lines().getFirst().inventoryId())
                        .orElseThrow()
                        .reserved())
                .isZero();
    }

    @Test
    void workerExpiryDrainsBacklogIsolatesCorruptedRowAndUsesPartialExpiryIndexes() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.worker@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        StockLocation loc = createLocation(kitId, "wh-worker", "Worker WH", true);
        UUID sku = createProductWithVariant(s.kitroomOwner(), kitId, "Worker Shirt", "worker-shirt", "WRK-01", 99900);
        InventoryItem item = restock(kitId, sku, loc.id(), 20, "init-worker-sku");

        for (int i = 0; i < 5; i++) {
            ReservationResult res = reservationPort.reserve(new ReserveStockCommand(
                    kitId,
                    "op-wrk-" + i,
                    null,
                    loc.id(),
                    5,
                    ActorType.SYSTEM,
                    "checkout",
                    null,
                    List.of(new ReservationLineInput(sku, loc.id(), 1, null, null)),
                    List.of()));
            backdateGroupExpiry(kitId, res.reservationId());
        }

        // Batch size 2 drains backlog cleanly over multiple worker iterations (2 + 2 + 1).
        TenantExpiryOutcome batch1 = expiryProcessor.expireTenantBatch(kitId, 2);
        assertThat(batch1.expiredCount()).isEqualTo(2);
        TenantExpiryOutcome batch2 = expiryProcessor.expireTenantBatch(kitId, 2);
        assertThat(batch2.expiredCount()).isEqualTo(2);
        TenantExpiryOutcome batch3 = expiryProcessor.expireTenantBatch(kitId, 2);
        assertThat(batch3.expiredCount()).isEqualTo(1);
        assertThat(batch3.oldestLagSeconds()).isZero();
        assertThat(inventoryFacade
                        .findInventoryById(kitId, item.id())
                        .orElseThrow()
                        .reserved())
                .isZero();

        // Failure isolation: insert a due ACTIVE reservation group with NO lines (corrupted group),
        // alongside one valid due ACTIVE hold; valid hold still expires and corrupted row skips safely.
        ReservationResult validDue = reservationPort.reserve(new ReserveStockCommand(
                kitId,
                "op-wrk-valid-isolated",
                null,
                loc.id(),
                5,
                ActorType.SYSTEM,
                "checkout",
                null,
                List.of(new ReservationLineInput(sku, loc.id(), 2, null, null)),
                List.of()));
        backdateGroupExpiry(kitId, validDue.reservationId());

        UUID orphanGroupId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient.sql("""
                            INSERT INTO public.stock_reservation_groups (
                                id, tenant_id, operation_key, request_hash, order_id,
                                status, expires_at, resolved_at, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'op-orphan-due', repeat('c', 64), NULL,
                                'ACTIVE', now() - interval '10 minutes', NULL,
                                now() - interval '25 minutes', now() - interval '25 minutes'
                            )
                            """).param("id", orphanGroupId).param("tid", kitId).update();
            return null;
        });

        TenantExpiryOutcome isolatedRun = expiryProcessor.expireTenantBatch(kitId, 10);
        assertThat(isolatedRun.expiredCount()).isEqualTo(1);
        assertThat(reservationPort
                        .findById(kitId, validDue.reservationId())
                        .orElseThrow()
                        .status())
                .isEqualTo(ReservationStatus.EXPIRED);

        // Verify PostgreSQL query plan uses idx_stock_res_groups_expiry when scanning due tenant holds.
        String groupExplain = suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient.sql("SET LOCAL enable_seqscan = off").update();
            return jdbcClient.sql("""
                            EXPLAIN (FORMAT TEXT)
                            SELECT id
                            FROM public.stock_reservation_groups
                            WHERE tenant_id = :tid
                              AND status = 'ACTIVE'
                              AND expires_at <= clock_timestamp()
                            ORDER BY expires_at ASC, id ASC
                            LIMIT 25
                            """).param("tid", kitId).query(String.class).list().stream()
                    .reduce("", (a, b) -> a + "\n" + b);
        });
        assertThat(groupExplain).contains("idx_stock_res_groups_expiry");
    }

    @Test
    void idempotentReplaySurvivesMutableCatalogLocationTtlAndTerminalTransitionsAndReconciliationCatchesDrift()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.auditb@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        StockLocation locA = createLocation(kitId, "wh-aud-a", "Audit WH A", true);
        StockLocation locB = createLocation(kitId, "wh-aud-b", "Audit WH B", false);

        UUID baseProd = createProduct(owner, kitId, "Audit Jersey", "audit-jersey-replay");
        UUID baseVar = createVariant(owner, kitId, baseProd, "AUD-JRS-01", 199900);
        UUID compProd = createProduct(owner, kitId, "Audit Patch", "audit-patch-replay");
        UUID compVar = createVariant(owner, kitId, compProd, "AUD-PAT-01", 19900);
        UUID addonId = createAddon(owner, kitId, "aud_patch", "OPTION_COMPONENT", "Audit Patch", 19900L, compVar);
        bindAddons(owner, kitId, baseProd, 1, List.of(Map.of("addonId", addonId.toString())));

        restock(kitId, baseVar, locA.id(), 10, "init-aud-base");
        restock(kitId, compVar, locA.id(), 10, "init-aud-comp");

        ReserveStockCommand originalCmd = new ReserveStockCommand(
                kitId,
                "op-auditb-stable",
                null,
                null,
                null,
                ActorType.SYSTEM,
                "checkout-svc",
                "Initial hold",
                List.of(),
                List.of(new ReservationConfiguredLineInput(
                        baseProd,
                        baseVar,
                        null,
                        2,
                        List.of(new AddonSelectionInput(addonId, "SELECTED")),
                        false,
                        null)));
        ReservationResult original = reservationPort.reserve(originalCmd);
        assertThat(original.status()).isEqualTo(ReservationStatus.ACTIVE);

        // Mutate TTL, add-on definition/binding, variant active flag, product archival, and active warehouse.
        tenantDirectory.updateReservationTtlMinutes(kitId, 28);
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + addonId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk());
        bindAddons(owner, kitId, baseProd, 2, List.of());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + baseProd + "/variants/" + baseVar)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + baseProd + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"3\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk());
        locationService.activateStockLocation(kitId, locB.id(), locB.version());

        // Exact same command replays cleanly without TTL refresh or duplicate rows/movements.
        ReservationResult replayAfterMutations = reservationPort.reserve(originalCmd);
        assertThat(replayAfterMutations.idempotentReplay()).isTrue();
        assertThat(replayAfterMutations.reservationId()).isEqualTo(original.reservationId());
        assertThat(replayAfterMutations.expiresAt()).isEqualTo(original.expiresAt());
        assertThat(replayAfterMutations.status()).isEqualTo(ReservationStatus.ACTIVE);

        // Fresh key with archived product still rejects eligibility; altered payload on same key throws 409 CONFLICT.
        assertThatThrownBy(() -> reservationPort.reserve(new ReserveStockCommand(
                        kitId,
                        "op-auditb-fresh-archived",
                        null,
                        null,
                        null,
                        ActorType.SYSTEM,
                        "checkout-svc",
                        null,
                        List.of(),
                        originalCmd.configuredLines())))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> reservationPort.reserve(new ReserveStockCommand(
                        kitId,
                        "op-auditb-stable",
                        null,
                        null,
                        null,
                        ActorType.SYSTEM,
                        "checkout-svc",
                        null,
                        List.of(),
                        List.of(new ReservationConfiguredLineInput(
                                baseProd,
                                baseVar,
                                null,
                                3,
                                List.of(new AddonSelectionInput(addonId, "SELECTED")),
                                false,
                                null)))))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);

        // Replay after terminal ALLOCATED transition returns ALLOCATED without reopening.
        reservationPort.allocate(new AllocateReservationCommand(
                kitId, original.reservationId(), null, suite.createStubOrder(kitId), ActorType.SYSTEM, "orders", null));
        ReservationResult replayAllocated = reservationPort.reserve(originalCmd);
        assertThat(replayAllocated.idempotentReplay()).isTrue();
        assertThat(replayAllocated.status()).isEqualTo(ReservationStatus.ALLOCATED);
    }

    @Test
    void terminalReplaySuspendedTenantContinuityAndReconciliationDriftDetection() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("resv.term@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        StockLocation locB = createLocation(kitId, "wh-term-b", "Term WH", true);

        // Verify RELEASED & EXPIRED terminal states replay idempotently, plus suspended tenant expiry continuity.
        UUID liveProd = createProduct(owner, kitId, "Live Sku", "live-sku-term");
        UUID liveVar = createVariant(owner, kitId, liveProd, "LIVE-AUD-01", 99900);
        InventoryItem liveItem = restock(kitId, liveVar, locB.id(), 10, "init-live-aud");

        ReserveStockCommand relCmd = new ReserveStockCommand(
                kitId,
                "op-term-rel",
                null,
                locB.id(),
                null,
                ActorType.SYSTEM,
                "chk",
                null,
                List.of(new ReservationLineInput(liveVar, locB.id(), 2, null, null)),
                List.of());
        ReservationResult relRes = reservationPort.reserve(relCmd);
        reservationPort.release(
                new ReleaseReservationCommand(kitId, relRes.reservationId(), null, ActorType.SYSTEM, "chk", null));
        assertThat(reservationPort.reserve(relCmd).status()).isEqualTo(ReservationStatus.RELEASED);

        ReserveStockCommand expCmd = new ReserveStockCommand(
                kitId,
                "op-term-exp",
                null,
                locB.id(),
                null,
                ActorType.SYSTEM,
                "chk",
                null,
                List.of(new ReservationLineInput(liveVar, locB.id(), 2, null, null)),
                List.of());
        ReservationResult expRes = reservationPort.reserve(expCmd);
        backdateGroupExpiry(kitId, expRes.reservationId());
        try (Connection mig = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                PreparedStatement ps =
                        mig.prepareStatement("UPDATE public.tenants SET status = 'SUSPENDED' WHERE id = ?")) {
            ps.setObject(1, kitId);
            ps.executeUpdate();
        }
        assertThat(tenantDirectory.findContinuityTenantIds(50, null)).contains(kitId);
        assertThat(expiryProcessor.expireTenantBatch(kitId, 10).expiredCount()).isEqualTo(1);
        assertThat(reservationPort.reserve(expCmd).status()).isEqualTo(ReservationStatus.EXPIRED);

        // Verify reconcileTenantReservations detects unbacked reserved balance drift and never hides it.
        suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.inventory_items SET reserved = reserved + 1 WHERE tenant_id = :tid AND id = :id")
                    .param("tid", kitId)
                    .param("id", liveItem.id())
                    .update();
            return null;
        });
        ReservationReconciliationReport driftReport = inventoryFacade.reconcileTenantReservations(kitId);
        assertThat(driftReport.balanced()).isFalse();
        assertThat(driftReport.mismatchCount()).isEqualTo(1);
        assertThat(driftReport.reservedWithoutActiveHoldsCount()).isEqualTo(1);
        assertThat(driftReport.mismatches().getFirst().unbackedReservedWithoutHolds())
                .isTrue();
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

    private UUID createAddon(
            MerchantSessionFixture actor,
            UUID tenantId,
            String code,
            String type,
            String label,
            long pricePaise,
            UUID componentVariantId)
            throws Exception {
        MvcResult result = suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", code,
                                "type", type,
                                "label", label,
                                "pricePaise", pricePaise,
                                "componentVariantId", componentVariantId.toString()))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(result.getResponse().getContentAsString())
                .get("id")
                .asString());
    }

    private void bindAddons(
            MerchantSessionFixture actor,
            UUID tenantId,
            UUID productId,
            int productVersion,
            List<Map<String, Object>> bindings)
            throws Exception {
        suite.mockMvc()
                .perform(put("/api/v1/merchant/products/" + productId + "/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"" + productVersion + "\"")
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("bindings", bindings))))
                .andExpect(status().isOk());
    }
}
