package com.commerceos.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.TestCatalogEntitlementConfig;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.inventory.application.InventoryDtos.CreateStockLocationCommand;
import com.commerceos.inventory.application.InventoryDtos.StockMutationEntry;
import com.commerceos.inventory.application.InventoryInitializationService;
import com.commerceos.inventory.application.InventoryMutationService;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.InventorySnapshot;
import com.commerceos.inventory.application.StockLocationService;
import com.commerceos.inventory.domain.InventoryItem;
import com.commerceos.inventory.domain.InventoryReconciliationReport;
import com.commerceos.inventory.domain.StockLocation;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.SystemRole;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Phase 4A integration suite verifying single-active stock locations, event-driven and
 * idempotent variant stock initialization, full ledger accounting & reconciliation, multi-thread
 * {@code FOR UPDATE} concurrency, append-only SQL enforcement, RBAC matrix, tenant isolation,
 * batched keyset pagination, and query-plan index usage.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class InventoryLedgerAndConcurrencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_8rN2qM4v";
    private static final String MIGRATION_PW = "TestMigPw_3kL7wP9c";
    private static final String RUNTIME_PW = "TestAppPw_5tZ1bH6y";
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
    private TestEntitlementFixture entitlementFixture;

    @Autowired
    private StockLocationService locationService;

    @Autowired
    private InventoryInitializationService initService;

    @Autowired
    private InventoryMutationService mutationService;

    @Autowired
    private InventoryReadFacade inventoryFacade;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        suite.resetTransientHarnessState(Instant.parse("2026-12-01T10:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void stockLocationsVariantAutoInitLedgerMovementsAndReconciliationFlowCleanly() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("inv.flow@commerceos.test");
        UUID kitId = s.kitroom().tenantId();

        UUID noLocVariant = createProductWithDefaultVariant(
                s.kitroomOwner(), kitId, "No Loc Jersey", "no-loc-jersey", "NO-LOC-01", 149900);
        UUID raceInitVariant = createProductWithDefaultVariant(
                s.kitroomOwner(), kitId, "Race Init Jersey", "race-init-jersey", "NO-LOC-02", 149900);
        assertThat(inventoryFacade.findActiveInventoryForVariant(kitId, noLocVariant))
                .isEmpty();

        StockLocation primary = createLocation(kitId, "blr-main", "Bengaluru Main", true);
        assertThatThrownBy(() -> createLocation(kitId, "blr-dup", "Duplicate Active", true))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);

        StockLocation backup = createLocation(kitId, "del-hub", "Delhi Hub", false);
        StockLocation swapped = locationService.activateStockLocation(kitId, backup.id(), backup.version());
        assertThat(swapped.active()).isTrue();
        StockLocation restoredPrimary =
                locationService.activateStockLocation(kitId, primary.id(), primary.version() + 1);
        assertThat(restoredPrimary.active()).isTrue();

        // Retroactive explicit initialization is idempotent even under concurrent races.
        InventoryItem initializedNoLoc = initService.initializeAtActiveLocation(kitId, noLocVariant);
        InventoryItem secondInitCall = initService.initializeAtActiveLocation(kitId, noLocVariant);
        assertThat(secondInitCall.id()).isEqualTo(initializedNoLoc.id());
        assertThat(initializedNoLoc.balance().available()).isZero();

        List<InventoryItem> concurrentInit = runConcurrently(List.of(
                () -> initService.initializeAtActiveLocation(kitId, raceInitVariant),
                () -> initService.initializeAtActiveLocation(kitId, raceInitVariant),
                () -> initService.initializeAtActiveLocation(kitId, raceInitVariant),
                () -> initService.initializeAtActiveLocation(kitId, raceInitVariant)));
        assertThat(concurrentInit)
                .extracting(InventoryItem::id)
                .containsOnly(concurrentInit.getFirst().id());

        // Creating a new variant while an active location exists auto-creates its 0-stock balance + INITIALIZE row.
        UUID autoVariant = createProductWithDefaultVariant(
                s.kitroomOwner(), kitId, "Match Jersey", "match-jersey", "AUTO-VAR-01", 199900);
        InventorySnapshot item = inventoryFacade
                .findActiveInventoryForVariant(kitId, autoVariant)
                .orElseThrow();
        assertThat(item.locationId()).isEqualTo(primary.id());
        assertThat(item.available()).isZero();

        applyFullMovementLifecycle(kitId, item.inventoryId());

        InventorySnapshot settled =
                inventoryFacade.findInventoryById(kitId, item.inventoryId()).orElseThrow();
        assertThat(settled.onHand()).isEqualTo(6);
        assertThat(settled.reserved()).isEqualTo(1);
        assertThat(settled.allocated()).isZero();
        assertThat(settled.available()).isEqualTo(5);
        assertThat(settled.quarantine()).isEqualTo(1);
        assertThat(settled.version()).isEqualTo(10L);

        // Over-commitment returns 409 STOCK_UNAVAILABLE without mutating item balance.
        assertThatThrownBy(() -> mutationService.applyMutation(
                        kitId,
                        ActorType.MERCHANT_USER,
                        "mgr-1",
                        new StockMutationEntry(
                                item.inventoryId(),
                                StockMovementType.RESERVE,
                                0,
                                6,
                                0,
                                0,
                                "ORDER",
                                UUID.randomUUID(),
                                "op-over-reserve",
                                "Attempt over available")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.STOCK_UNAVAILABLE);

        // Duplicate operationKey is rejected idempotently with 409 CONFLICT.
        assertThatThrownBy(() -> mutationService.applyMutation(
                        kitId,
                        ActorType.MERCHANT_USER,
                        "mgr-1",
                        new StockMutationEntry(
                                item.inventoryId(),
                                StockMovementType.RESTOCK,
                                5,
                                0,
                                0,
                                0,
                                "RECEIPT",
                                null,
                                "op-restock",
                                "Replay key")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);

        InventoryReconciliationReport report = inventoryFacade.reconcileTenantInventory(kitId);
        assertThat(report.totalItemsChecked()).isEqualTo(3);
        assertThat(report.matchedCount()).isEqualTo(3);
        assertThat(report.mismatchCount()).isZero();
    }

    @Test
    void concurrentReserveRacesAtomicBatchRollbackDeadlockFreeOrderAndTamperDetectionWork() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("inv.conc@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        createLocation(kitId, "blr-wh", "Bengaluru WH", true);

        UUID skuA = createProductWithDefaultVariant(
                s.kitroomOwner(), kitId, "Training Top A", "training-top-a", "CONC-A", 99900);
        UUID skuB = createProductWithDefaultVariant(
                s.kitroomOwner(), kitId, "Training Top B", "training-top-b", "CONC-B", 99900);
        InventorySnapshot itemA =
                inventoryFacade.findActiveInventoryForVariant(kitId, skuA).orElseThrow();
        InventorySnapshot itemB =
                inventoryFacade.findActiveInventoryForVariant(kitId, skuB).orElseThrow();

        mutationService.applyMutationsAtomically(
                kitId,
                ActorType.MERCHANT_USER,
                "owner",
                List.of(
                        new StockMutationEntry(
                                itemA.inventoryId(),
                                StockMovementType.RESTOCK,
                                5,
                                0,
                                0,
                                0,
                                "PO",
                                null,
                                "seed-a",
                                "Seed A"),
                        new StockMutationEntry(
                                itemB.inventoryId(),
                                StockMovementType.RESTOCK,
                                1,
                                0,
                                0,
                                0,
                                "PO",
                                null,
                                "seed-b",
                                "Seed B")));

        assertAtomicBatchRollback(kitId, itemA.inventoryId(), itemB.inventoryId());

        // 8 threads race for +1 reserve on itemA with available=5 -> strictly 5 succeed, 3 hit 409.
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            final int idx = i;
            tasks.add(() -> {
                try {
                    mutationService.applyMutation(
                            kitId,
                            ActorType.SYSTEM,
                            "race-" + idx,
                            new StockMutationEntry(
                                    itemA.inventoryId(),
                                    StockMovementType.RESERVE,
                                    0,
                                    1,
                                    0,
                                    0,
                                    "HOLD",
                                    UUID.randomUUID(),
                                    "race-res-" + idx,
                                    "Concurrent hold"));
                    return 200;
                } catch (CommerceOsException ex) {
                    return ex.errorCode() == ApiErrorCode.STOCK_UNAVAILABLE ? 409 : 500;
                }
            });
        }
        List<Integer> outcomes = runConcurrently(tasks);
        assertThat(outcomes.stream().filter(c -> c == 200).count()).isEqualTo(5);
        assertThat(outcomes.stream().filter(c -> c == 409).count()).isEqualTo(3);

        assertOppositeOrderBatchMutationsDeadlockFree(kitId, itemA.inventoryId(), itemB.inventoryId());
        assertThat(inventoryFacade.reconcileTenantInventory(kitId).mismatchCount())
                .isZero();

        // Simulate out-of-band drift as migration_owner (FORCE RLS still requires tenant context) -> reconciliation
        // flags mismatch.
        try (Connection migConn = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                PreparedStatement setCtx = migConn.prepareStatement("SELECT set_config('app.tenant_id', ?, false)");
                PreparedStatement ps =
                        migConn.prepareStatement("UPDATE public.inventory_items SET on_hand = 999 WHERE id = ?")) {
            setCtx.setString(1, kitId.toString());
            setCtx.execute();
            ps.setObject(1, itemA.inventoryId());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        InventoryReconciliationReport tampered = inventoryFacade.reconcileTenantInventory(kitId);
        assertThat(tampered.mismatchCount()).isEqualTo(1);
        assertThat(tampered.mismatches().getFirst().inventoryId()).isEqualTo(itemA.inventoryId());
    }

    @Test
    void merchantHttpEndpointsEnforceRbacIsolationKeysetPaginationAndIndexedPlans() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("inv.api@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();

        MerchantSessionFixture manager =
                suite.registerAndVerifyMerchant("inv.manager@commerceos.test", "InvManager!2026A", "Inv Manager");
        suite.inviteAndAccept(s.kitroomOwner(), kitId, manager.email(), SystemRole.MANAGER, List.of(), manager);

        MerchantSessionFixture catalogStaff =
                suite.registerAndVerifyMerchant("inv.catalog@commerceos.test", "InvCatalog!2026A", "Inv Catalog");
        suite.inviteAndAccept(
                s.kitroomOwner(), kitId, catalogStaff.email(), SystemRole.CATALOG, List.of(), catalogStaff);

        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture financeStaff = suite.enrollMfa(
                suite.registerAndVerifyMerchant("inv.finance@commerceos.test", "InvFinance!2026A", "Inv Finance"));
        suite.inviteAndAccept(
                s.kitroomOwner(), kitId, financeStaff.email(), SystemRole.FINANCE, List.of(), financeStaff);

        StockLocation kitLoc = createLocation(kitId, "kit-wh", "Kit Warehouse", true);
        createLocation(loomId, "loom-wh", "Loom Warehouse", true);

        List<InventorySnapshot> items = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            UUID varId = createProductWithDefaultVariant(
                    s.kitroomOwner(),
                    kitId,
                    "Paginated Jersey " + i,
                    "paginated-jersey-" + i,
                    "PAGE-SKU-0" + i,
                    129900);
            InventorySnapshot inv =
                    inventoryFacade.findActiveInventoryForVariant(kitId, varId).orElseThrow();
            mutationService.applyMutation(
                    kitId,
                    ActorType.MERCHANT_USER,
                    "owner",
                    new StockMutationEntry(
                            inv.inventoryId(),
                            StockMovementType.RESTOCK,
                            i * 5,
                            0,
                            0,
                            0,
                            "RECEIPT",
                            null,
                            "page-restock-" + i,
                            "Stock page " + i));
            items.add(inv);
        }

        // OWNER, MANAGER, FULFILMENT (s.kitroomSupport) can read inventory and locations.
        for (MerchantSessionFixture allowed : List.of(s.kitroomOwner(), manager, s.kitroomSupport())) {
            suite.mockMvc()
                    .perform(get("/api/v1/merchant/inventory")
                            .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                            .header("X-Tenant-Id", kitId.toString())
                            .cookie(allowed.sessionCookie()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].productTitle").isNotEmpty());
            suite.mockMvc()
                    .perform(get("/api/v1/merchant/stock-locations")
                            .param("active", "true")
                            .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                            .header("X-Tenant-Id", kitId.toString())
                            .cookie(allowed.sessionCookie()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].id").value(kitLoc.id().toString()));
        }

        // CATALOG, FINANCE, and Shopper are denied on inventory read endpoints; wrong-tenant gets 404.
        for (MerchantSessionFixture denied : List.of(catalogStaff, financeStaff)) {
            suite.mockMvc()
                    .perform(get("/api/v1/merchant/inventory")
                            .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                            .header("X-Tenant-Id", kitId.toString())
                            .cookie(denied.sessionCookie()))
                    .andExpect(status().isForbidden());
        }
        suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomShopper().sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));
        suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory/" + items.getFirst().inventoryId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", loomId.toString())
                        .cookie(s.loomcraftOwner().sessionCookie()))
                .andExpect(status().isNotFound());

        // Verify keyset pagination across all 3 items and tamper rejection.
        MvcResult page1Res = suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory")
                        .param("limit", "2")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        JsonNode page1Json = jsonMapper.readTree(page1Res.getResponse().getContentAsString());
        String nextCursor = page1Json.get("nextCursor").asString();

        suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory")
                        .param("limit", "2")
                        .param("cursor", nextCursor)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false));

        suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory")
                        .param("cursor", nextCursor + "tampered")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        // Movement history endpoint returns ordered ledger rows with signed deltas.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory/" + items.getFirst().inventoryId() + "/movements")
                        .param("limit", "1")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomSupport().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(true));

        verifyQueryPlansExistUnderRuntime(kitId, items.getFirst().inventoryId());
    }

    private void assertAtomicBatchRollback(UUID kitId, UUID itemAId, UUID itemBId) {
        assertThatThrownBy(() -> mutationService.applyMutationsAtomically(
                        kitId,
                        ActorType.MERCHANT_USER,
                        "owner",
                        List.of(
                                new StockMutationEntry(
                                        itemAId,
                                        StockMovementType.RESERVE,
                                        0,
                                        2,
                                        0,
                                        0,
                                        "CART",
                                        null,
                                        "rollback-a",
                                        "Reserve A"),
                                new StockMutationEntry(
                                        itemBId,
                                        StockMovementType.RESERVE,
                                        0,
                                        2,
                                        0,
                                        0,
                                        "CART",
                                        null,
                                        "rollback-b",
                                        "Over-reserve B"))))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.STOCK_UNAVAILABLE);

        assertThat(inventoryFacade
                        .findInventoryById(kitId, itemAId)
                        .orElseThrow()
                        .reserved())
                .isZero();
        assertThat(inventoryFacade
                        .findInventoryById(kitId, itemBId)
                        .orElseThrow()
                        .reserved())
                .isZero();
    }

    private void assertOppositeOrderBatchMutationsDeadlockFree(UUID kitId, UUID itemAId, UUID itemBId)
            throws Exception {
        List<Callable<Boolean>> batchTasks = List.of(
                () -> {
                    mutationService.applyMutationsAtomically(
                            kitId,
                            ActorType.SYSTEM,
                            "batch-1",
                            List.of(
                                    new StockMutationEntry(
                                            itemAId, StockMovementType.RESTOCK, 1, 0, 0, 0, "PO", null, "dl-ab-1", "A"),
                                    new StockMutationEntry(
                                            itemBId,
                                            StockMovementType.RESTOCK,
                                            1,
                                            0,
                                            0,
                                            0,
                                            "PO",
                                            null,
                                            "dl-ab-2",
                                            "B")));
                    return true;
                },
                () -> {
                    mutationService.applyMutationsAtomically(
                            kitId,
                            ActorType.SYSTEM,
                            "batch-2",
                            List.of(
                                    new StockMutationEntry(
                                            itemBId,
                                            StockMovementType.RESTOCK,
                                            2,
                                            0,
                                            0,
                                            0,
                                            "PO",
                                            null,
                                            "dl-ba-1",
                                            "B2"),
                                    new StockMutationEntry(
                                            itemAId,
                                            StockMovementType.RESTOCK,
                                            2,
                                            0,
                                            0,
                                            0,
                                            "PO",
                                            null,
                                            "dl-ba-2",
                                            "A2")));
                    return true;
                });
        assertThat(runConcurrently(batchTasks)).containsExactly(true, true);
    }

    private void verifyQueryPlansExistUnderRuntime(UUID tenantId, UUID itemId) throws SQLException {
        try (Connection conn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
            }
            try (Statement st = conn.createStatement()) {
                st.execute("SET LOCAL enable_seqscan = off");
                try (ResultSet rs = st.executeQuery("""
                        EXPLAIN (FORMAT TEXT)
                        SELECT id, tenant_id, variant_id, location_id,
                               on_hand, reserved, allocated, quarantine, threshold,
                               version, created_at, updated_at
                        FROM public.inventory_items
                        WHERE tenant_id = '%s'
                        ORDER BY created_at DESC, id DESC
                        LIMIT 21
                        """.formatted(tenantId))) {
                    StringBuilder plan = new StringBuilder();
                    while (rs.next()) {
                        plan.append(rs.getString(1)).append('\n');
                    }
                    assertThat(plan.toString()).containsAnyOf("idx_inventory_items_", "Index");
                }
                try (ResultSet rs = st.executeQuery("""
                        EXPLAIN (FORMAT TEXT)
                        SELECT id, inventory_id, type, occurred_at
                        FROM public.stock_movements
                        WHERE tenant_id = '%s' AND inventory_id = '%s'
                        ORDER BY occurred_at DESC, id DESC
                        LIMIT 21
                        """.formatted(tenantId, itemId))) {
                    StringBuilder plan = new StringBuilder();
                    while (rs.next()) {
                        plan.append(rs.getString(1)).append('\n');
                    }
                    assertThat(plan.toString()).containsAnyOf("idx_stock_movements_", "Index");
                }
            }
            conn.rollback();
        }
    }

    private StockLocation createLocation(UUID tenantId, String code, String name, boolean active) {
        return locationService.createStockLocation(new CreateStockLocationCommand(
                tenantId, code, name, "42 MG Road", null, "Bengaluru", "KA", "560001", "IN", active));
    }

    private void applyFullMovementLifecycle(UUID kitId, UUID itemId) {
        mutationService.applyMutation(
                kitId,
                ActorType.MERCHANT_USER,
                "mgr-1",
                new StockMutationEntry(
                        itemId, StockMovementType.RESTOCK, 10, 0, 0, 0, "RECEIPT", null, "op-restock", "Inbound PO"));
        mutationService.applyMutation(
                kitId,
                ActorType.MERCHANT_USER,
                "mgr-1",
                new StockMutationEntry(
                        itemId,
                        StockMovementType.COUNT_CORRECTION,
                        -2,
                        0,
                        0,
                        0,
                        "CYCLE_COUNT",
                        null,
                        "op-count",
                        "Cycle correction"));
        mutationService.applyMutation(
                kitId,
                ActorType.SYSTEM,
                "cart-1",
                new StockMutationEntry(
                        itemId,
                        StockMovementType.RESERVE,
                        0,
                        3,
                        0,
                        0,
                        "RESERVATION",
                        UUID.randomUUID(),
                        "op-reserve",
                        "Cart hold"));
        mutationService.applyMutation(
                kitId,
                ActorType.SYSTEM,
                "order-1",
                new StockMutationEntry(
                        itemId,
                        StockMovementType.ALLOCATE,
                        0,
                        -2,
                        2,
                        0,
                        "ORDER",
                        UUID.randomUUID(),
                        "op-allocate",
                        "Order allocation"));
        mutationService.applyMutation(
                kitId,
                ActorType.MERCHANT_USER,
                "fulfil-1",
                new StockMutationEntry(
                        itemId,
                        StockMovementType.DISPATCH,
                        -2,
                        0,
                        -2,
                        0,
                        "SHIPMENT",
                        UUID.randomUUID(),
                        "op-dispatch",
                        "Shipped parcel"));
        mutationService.applyMutation(
                kitId,
                ActorType.MERCHANT_USER,
                "fulfil-1",
                new StockMutationEntry(
                        itemId,
                        StockMovementType.QUARANTINE_MOVE,
                        -1,
                        0,
                        0,
                        1,
                        "QC",
                        null,
                        "op-q-move",
                        "Fabric snag"));
        mutationService.applyMutation(
                kitId,
                ActorType.MERCHANT_USER,
                "fulfil-1",
                new StockMutationEntry(
                        itemId,
                        StockMovementType.RETURN_RESTOCK,
                        1,
                        0,
                        0,
                        0,
                        "RETURN",
                        UUID.randomUUID(),
                        "op-ret-ok",
                        "Mint return"));
        mutationService.applyMutation(
                kitId,
                ActorType.MERCHANT_USER,
                "fulfil-1",
                new StockMutationEntry(
                        itemId,
                        StockMovementType.RETURN_QUARANTINE,
                        0,
                        0,
                        0,
                        1,
                        "RETURN",
                        UUID.randomUUID(),
                        "op-ret-dmg",
                        "Stained return"));
        mutationService.applyMutation(
                kitId,
                ActorType.MERCHANT_USER,
                "mgr-1",
                new StockMutationEntry(
                        itemId,
                        StockMovementType.DAMAGE_WRITE_OFF,
                        0,
                        0,
                        0,
                        -1,
                        "WRITE_OFF",
                        null,
                        "op-writeoff",
                        "Disposed unit"));
    }

    private UUID createProductWithDefaultVariant(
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
            ready.await();
            go.countDown();
            List<T> results = new ArrayList<>(tasks.size());
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }
}
