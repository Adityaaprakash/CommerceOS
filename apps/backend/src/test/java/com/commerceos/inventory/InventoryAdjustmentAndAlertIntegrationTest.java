package com.commerceos.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.TestCatalogEntitlementConfig;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.inventory.application.InventoryAdjustmentService;
import com.commerceos.inventory.application.InventoryDtos.CreateStockAdjustmentRequest;
import com.commerceos.inventory.application.InventoryDtos.CreateStockLocationCommand;
import com.commerceos.inventory.application.InventoryDtos.StockMutationEntry;
import com.commerceos.inventory.application.InventoryInitializationService;
import com.commerceos.inventory.application.InventoryMutationService;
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
import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.inventory.domain.StockLocation;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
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
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Phase 4C integration verification covering reasoned manual adjustments, commitment
 * floor protection, canonical idempotency and conflict detection, low-stock episode deduplication
 * & re-arming across adjustments/reservations/expiries/threshold updates, worker outbox dispatch,
 * scoped RBAC, audit immutability, lowStock keyset filtering, and query-plan index usage.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class InventoryAdjustmentAndAlertIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_4cM8qR2v";
    private static final String MIGRATION_PW = "TestMigPw_9kL3wP7c";
    private static final String RUNTIME_PW = "TestAppPw_6tZ2bH5y";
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
    private InventoryReadFacade inventoryFacade;

    @Autowired
    private InventoryReservationPort reservationPort;

    @Autowired
    private ReservationExpiryProcessor expiryProcessor;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private InventoryMutationService mutationService;

    @Autowired
    private InventoryAdjustmentService adjustmentService;

    @Autowired
    private InventoryThresholdService thresholdService;

    @Autowired
    private InventoryInitializationService initializationService;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void manualAdjustmentLifecycleCommitmentFloorAndIdempotencyWorkEndToEnd() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("adj.lifecycle@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();

        createLocation(kitId, "blr-main", "Bengaluru Main");
        createLocation(loomId, "del-main", "Delhi Main");

        UUID sku1 = createVariant(s.kitroomOwner(), kitId, "Away Jersey", "away-jersey", "AWAY-M-01");
        UUID loomSku = createVariant(s.loomcraftOwner(), loomId, "Loom Kit", "loom-kit", "LOOM-01");

        InventorySnapshot item1 =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku1).orElseThrow();
        InventorySnapshot loomItem =
                inventoryFacade.findActiveInventoryForVariant(loomId, loomSku).orElseThrow();

        performThresholdUpdate(s.kitroomOwner(), kitId, item1.inventoryId(), "1", 4)
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.threshold").value(4))
                .andExpect(jsonPath("$.lowStock").value(true))
                .andExpect(jsonPath("$.lowStockAlertActive").value(true));
        assertThat(countStockMovements(kitId, item1.inventoryId())).isEqualTo(1);
        assertThat(countLowStockOutboxEvents(kitId, item1.inventoryId())).isEqualTo(1);

        verifyRestockQuarantineAndIdempotentReplay(s, kitId, loomId, item1.inventoryId(), loomItem.inventoryId());
        verifyCommitmentFloorAndQuarantineWriteOff(s.kitroomOwner(), kitId, sku1, item1.inventoryId());

        InventoryReconciliationReport report = inventoryFacade.reconcileTenantInventory(kitId);
        assertThat(report.balanced()).isTrue();
        assertThat(report.mismatchCount()).isZero();

        int authEmailsBefore = suite.authEmails().all().size();
        int inviteEmailsBefore = suite.invitationEmails().all().size();
        int processed = outboxCoordinator.processTenantOnce(kitId, "test-worker-4c");
        assertThat(processed).isEqualTo(2);
        assertThat(countOutboxByState(kitId, "PUBLISHED")).isEqualTo(2);
        assertThat(countOutboxByState(kitId, "DEAD_LETTER")).isZero();
        assertThat(suite.authEmails().all()).hasSize(authEmailsBefore);
        assertThat(suite.invitationEmails().all()).hasSize(inviteEmailsBefore);

        suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory?lowStock=true")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(item1.inventoryId().toString()))
                .andExpect(jsonPath("$.items[0].lowStock").value(true))
                .andExpect(jsonPath("$.items[0].lowStockAlertActive").value(true));

        verifyLowStockQueryPlanAndAppendOnlyDbEnforcement(kitId);
    }

    @Test
    void outerTransactionAlertSemanticsAndRollbackIntegrity() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("outertx@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        createLocation(kitId, "blr-outer", "Bengaluru Outer");
        UUID sku1 = createVariant(s.kitroomOwner(), kitId, "Outer One", "outer-one", "OUTER-01");
        UUID sku2 = createVariant(s.kitroomOwner(), kitId, "Outer Two", "outer-two", "OUTER-02");
        InventorySnapshot item1 =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku1).orElseThrow();
        InventorySnapshot item2 =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku2).orElseThrow();
        AuthenticatedActor ownerActor = merchantActor(s.kitroomOwner());

        performAdjustment(s.kitroomOwner(), kitId, item1.inventoryId(), "RESTOCK", 10, null, "Seed 1", "o1")
                .andExpect(status().isOk());
        performThresholdUpdate(s.kitroomOwner(), kitId, item1.inventoryId(), "2", 5)
                .andExpect(status().isOk());
        performAdjustment(s.kitroomOwner(), kitId, item2.inventoryId(), "RESTOCK", 10, null, "Seed 2", "o2")
                .andExpect(status().isOk());
        performThresholdUpdate(s.kitroomOwner(), kitId, item2.inventoryId(), "2", 5)
                .andExpect(status().isOk());

        // 1) Dip below threshold (10 -> 4) then recover (4 -> 10) in one TX => zero false alerts
        tenantTxExecutor.executeInTenantTransactionWithoutResult(kitId, () -> {
            mutationService.applyMutation(
                    kitId,
                    ActorType.SYSTEM,
                    "test-outer-tx",
                    new StockMutationEntry(
                            item1.inventoryId(),
                            StockMovementType.DAMAGE_WRITE_OFF,
                            -6,
                            0,
                            0,
                            0,
                            "TEST",
                            UUID.randomUUID(),
                            "outer-dip-1",
                            "dip"));
            mutationService.applyMutation(
                    kitId,
                    ActorType.SYSTEM,
                    "test-outer-tx",
                    new StockMutationEntry(
                            item1.inventoryId(),
                            StockMovementType.RESTOCK,
                            6,
                            0,
                            0,
                            0,
                            "TEST",
                            UUID.randomUUID(),
                            "outer-rec-1",
                            "recover"));
        });
        InventorySnapshot afterDipRecover =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku1).orElseThrow();
        assertThat(afterDipRecover.available()).isEqualTo(10);
        assertThat(isLowStockAlertActive(kitId, item1.inventoryId())).isFalse();
        assertThat(countLowStockOutboxEvents(kitId, item1.inventoryId())).isZero();

        // 2) Active low state (4) -> recover (10) -> dip (4) in one TX => zero duplicate alerts
        performAdjustment(s.kitroomOwner(), kitId, item1.inventoryId(), "DAMAGE_WRITE_OFF", -6, null, "Drop", "o3")
                .andExpect(status().isOk());
        assertThat(countLowStockOutboxEvents(kitId, item1.inventoryId())).isEqualTo(1);
        tenantTxExecutor.executeInTenantTransactionWithoutResult(kitId, () -> {
            mutationService.applyMutation(
                    kitId,
                    ActorType.SYSTEM,
                    "test-outer-tx",
                    new StockMutationEntry(
                            item1.inventoryId(),
                            StockMovementType.RESTOCK,
                            6,
                            0,
                            0,
                            0,
                            "TEST",
                            UUID.randomUUID(),
                            "outer-rec-2",
                            "recover"));
            mutationService.applyMutation(
                    kitId,
                    ActorType.SYSTEM,
                    "test-outer-tx",
                    new StockMutationEntry(
                            item1.inventoryId(),
                            StockMovementType.DAMAGE_WRITE_OFF,
                            -6,
                            0,
                            0,
                            0,
                            "TEST",
                            UUID.randomUUID(),
                            "outer-dip-2",
                            "dip"));
        });
        assertThat(countLowStockOutboxEvents(kitId, item1.inventoryId())).isEqualTo(1);

        verifyOuterTxRollbackAndMultiSkuAlerts(s, kitId, sku1, item1.inventoryId(), item2.inventoryId(), ownerActor);
        InventoryReconciliationReport report = inventoryFacade.reconcileTenantInventory(kitId);
        assertThat(report.balanced()).isTrue();
    }

    private void verifyOuterTxRollbackAndMultiSkuAlerts(
            DualTenantScenario s, UUID kitId, UUID sku1, UUID invId1, UUID invId2, AuthenticatedActor ownerActor)
            throws Exception {
        // 3) Rollback integrity: Low -> Healthy -> rollback leaves item low and movement count intact
        int movementsBeforeRollback1 = countStockMovements(kitId, invId1);
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransactionWithoutResult(kitId, () -> {
                    adjustmentService.adjustStock(
                            ownerActor,
                            kitId,
                            new CreateStockAdjustmentRequest(
                                    invId1, InventoryAdjustmentReason.RESTOCK, 10, null, "Rb1", "rb-1"));
                    throw new IllegalStateException("force-rollback-recovery");
                }))
                .isInstanceOf(IllegalStateException.class);
        InventorySnapshot afterRb1 =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku1).orElseThrow();
        assertThat(afterRb1.onHand()).isEqualTo(4);
        assertThat(isLowStockAlertActive(kitId, invId1)).isTrue();
        assertThat(countStockMovements(kitId, invId1)).isEqualTo(movementsBeforeRollback1);

        // Bring healthy (4 -> 14), then Healthy -> Low -> rollback emits zero outbox/movement/audit rows
        performAdjustment(s.kitroomOwner(), kitId, invId1, "RESTOCK", 10, null, "Healthy", "o4")
                .andExpect(status().isOk());
        int movementsBeforeRollback2 = countStockMovements(kitId, invId1);
        int auditsBeforeRollback2 = countAuditActions(kitId, "INVENTORY_ADJUSTED");
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransactionWithoutResult(kitId, () -> {
                    adjustmentService.adjustStock(
                            ownerActor,
                            kitId,
                            new CreateStockAdjustmentRequest(
                                    invId1, InventoryAdjustmentReason.DAMAGE_WRITE_OFF, -12, null, "Rb2", "rb-2"));
                    throw new IllegalStateException("force-rollback-drop");
                }))
                .isInstanceOf(IllegalStateException.class);
        InventorySnapshot afterRb2 =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku1).orElseThrow();
        assertThat(afterRb2.onHand()).isEqualTo(14);
        assertThat(isLowStockAlertActive(kitId, invId1)).isFalse();
        assertThat(countLowStockOutboxEvents(kitId, invId1)).isEqualTo(1);
        assertThat(countStockMovements(kitId, invId1)).isEqualTo(movementsBeforeRollback2);
        assertThat(countAuditActions(kitId, "INVENTORY_ADJUSTED")).isEqualTo(auditsBeforeRollback2);

        // 4) Two distinct SKUs crossing below threshold in one outer TX each emit exactly one alert
        tenantTxExecutor.executeInTenantTransactionWithoutResult(kitId, () -> {
            adjustmentService.adjustStock(
                    ownerActor,
                    kitId,
                    new CreateStockAdjustmentRequest(
                            invId1, InventoryAdjustmentReason.DAMAGE_WRITE_OFF, -12, null, "Multi 1", "multi-1"));
            adjustmentService.adjustStock(
                    ownerActor,
                    kitId,
                    new CreateStockAdjustmentRequest(
                            invId2, InventoryAdjustmentReason.DAMAGE_WRITE_OFF, -8, null, "Multi 2", "multi-2"));
        });
        assertThat(countLowStockOutboxEvents(kitId, invId1)).isEqualTo(2);
        assertThat(countLowStockOutboxEvents(kitId, invId2)).isEqualTo(1);
    }

    @Test
    void permissionRevocationReplayNamespaceDisjointnessAndInitialAlertStates() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("auditf@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        createLocation(kitId, "blr-auditf", "Bengaluru AuditF");
        UUID sku1 = createVariant(s.kitroomOwner(), kitId, "AuditF Shirt", "auditf-shirt", "AUDF-01");
        InventorySnapshot item1 =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku1).orElseThrow();

        performAdjustment(s.kitroomOwner(), kitId, item1.inventoryId(), "RESTOCK", 20, null, "Seed", "af-seed")
                .andExpect(status().isOk());

        verifyReplayRequiresCurrentPermission(s, kitId, item1.inventoryId());
        verifyOperationKeyNamespaceDisjointness(s.kitroomOwner(), kitId, sku1, item1.inventoryId());
        verifyInitialAlertStatesAndArchivedCatalogAdjustments(s.kitroomOwner(), kitId);

        InventoryReconciliationReport report = inventoryFacade.reconcileTenantInventory(kitId);
        assertThat(report.balanced()).isTrue();
    }

    private void verifyReplayRequiresCurrentPermission(DualTenantScenario s, UUID kitId, UUID invId) throws Exception {
        performAdjustment(s.sharedMerchant(), kitId, invId, "RESTOCK", 2, null, "Shared restock", "shared-demote-op")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(false));

        suite.stepUpMerchant(s.kitroomOwner());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/staff/" + s.sharedKitroomMembershipId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "1")
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("systemRole", SystemRole.FINANCE.name(), "extraPermissions", List.of()))))
                .andExpect(status().isOk());

        performAdjustment(s.sharedMerchant(), kitId, invId, "RESTOCK", 2, null, "Shared restock", "shared-demote-op")
                .andExpect(status().isForbidden());

        performAdjustment(
                        s.kitroomSupport(),
                        kitId,
                        invId,
                        "DAMAGE_WRITE_OFF",
                        -1,
                        null,
                        "Fulfilment damage",
                        "support-revoke-op")
                .andExpect(status().isOk());

        suite.stepUpMerchant(s.kitroomOwner());
        suite.mockMvc()
                .perform(delete("/api/v1/merchant/staff/" + s.kitroomSupportMembershipId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "1")
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk());

        performAdjustment(
                        s.kitroomSupport(),
                        kitId,
                        invId,
                        "DAMAGE_WRITE_OFF",
                        -1,
                        null,
                        "Fulfilment damage",
                        "support-revoke-op")
                .andExpect(status().isForbidden());

        performAdjustment(s.kitroomOwner(), kitId, invId, "RESTOCK", 2, null, "Shared restock", "shared-demote-op")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true));
    }

    private void verifyOperationKeyNamespaceDisjointness(MerchantSessionFixture owner, UUID kitId, UUID sku, UUID invId)
            throws Exception {
        String rawMerchantKey = "resv:synthetic-collision-check";
        MvcResult adjRes = performAdjustment(owner, kitId, invId, "RESTOCK", 3, null, "Opkey test", rawMerchantKey)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andReturn();
        String adjustmentId = jsonMapper
                .readTree(adjRes.getResponse().getContentAsString())
                .path("adjustmentId")
                .asString();

        Map<String, Object> storedKeys = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                kitId,
                () -> jdbcClient
                        .sql("""
                                SELECT a.operation_key AS adj_op, m.operation_key AS mov_op
                                FROM inventory_adjustments a
                                JOIN stock_movements m ON m.tenant_id = a.tenant_id AND m.id = a.movement_id
                                WHERE a.tenant_id = :tid AND a.id = :aid
                                """)
                        .param("tid", kitId)
                        .param("aid", UUID.fromString(adjustmentId))
                        .query()
                        .singleRow());
        assertThat(storedKeys.get("adj_op")).isEqualTo(rawMerchantKey);
        assertThat(storedKeys.get("mov_op")).isEqualTo("adj:" + adjustmentId);

        ReservationResult resv = reservationPort.reserve(reserveCmd(kitId, rawMerchantKey, sku, 1));
        assertThat(resv.status()).isEqualTo(ReservationStatus.ACTIVE);
        reservationPort.release(new ReleaseReservationCommand(
                kitId, resv.reservationId(), rawMerchantKey + "-rel", ActorType.SYSTEM, "test", "done"));
    }

    private void verifyInitialAlertStatesAndArchivedCatalogAdjustments(MerchantSessionFixture owner, UUID kitId)
            throws Exception {
        ProductVariantIds initIds = createProductAndVariant(owner, kitId, "Zero Init", "zero-init", "ZINIT-01");
        InventorySnapshot zeroInit = inventoryFacade
                .findActiveInventoryForVariant(kitId, initIds.variantId())
                .orElseThrow();
        assertThat(zeroInit.threshold()).isZero();
        assertThat(isLowStockAlertActive(kitId, zeroInit.inventoryId())).isFalse();
        assertThat(countLowStockOutboxEvents(kitId, zeroInit.inventoryId())).isZero();

        // Raising threshold above zero triggers once; repeating same threshold stays deduplicated
        performThresholdUpdate(owner, kitId, zeroInit.inventoryId(), "1", 5)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lowStockAlertActive").value(true));
        assertThat(countLowStockOutboxEvents(kitId, zeroInit.inventoryId())).isEqualTo(1);
        performThresholdUpdate(owner, kitId, zeroInit.inventoryId(), "2", 5)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lowStockAlertActive").value(true));
        assertThat(countLowStockOutboxEvents(kitId, zeroInit.inventoryId())).isEqualTo(1);

        // Pre-V028 low row (available=3, threshold=5, low_stock_alert_active=false) alerts on next drop
        ProductVariantIds legacyIds = createProductAndVariant(owner, kitId, "Legacy Low", "legacy-low", "LEGLOW-01");
        InventorySnapshot legacy = inventoryFacade
                .findActiveInventoryForVariant(kitId, legacyIds.variantId())
                .orElseThrow();
        performAdjustment(owner, kitId, legacy.inventoryId(), "RESTOCK", 3, null, "Legacy seed", "leg-1")
                .andExpect(status().isOk());
        performThresholdUpdate(owner, kitId, legacy.inventoryId(), "2", 5).andExpect(status().isOk());
        setLegacyInactiveLowFlag(kitId, legacy.inventoryId());
        int eventsBeforeLegacyDrop = countLowStockOutboxEvents(kitId, legacy.inventoryId());
        performAdjustment(owner, kitId, legacy.inventoryId(), "DAMAGE_WRITE_OFF", -1, null, "Legacy drop", "leg-2")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lowStockAlertActive").value(true));
        assertThat(countLowStockOutboxEvents(kitId, legacy.inventoryId())).isEqualTo(eventsBeforeLegacyDrop + 1);

        // Archived product & deactivated variant remain adjustable operationally
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + initIds.productId() + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "1")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk());
        performAdjustment(owner, kitId, zeroInit.inventoryId(), "RESTOCK", 4, null, "Archived stock", "arch-adj")
                .andExpect(status().isOk());

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + legacyIds.productId() + "/variants/"
                                + legacyIds.variantId())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "1")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk());
        performAdjustment(owner, kitId, legacy.inventoryId(), "DAMAGE_WRITE_OFF", -1, null, "Inactive adj", "inact-adj")
                .andExpect(status().isOk());
    }

    private ProductVariantIds createProductAndVariant(
            MerchantSessionFixture actor, UUID tenantId, String title, String slug, String sku) throws Exception {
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
        UUID productId = UUID.fromString(jsonMapper
                .readTree(prodRes.getResponse().getContentAsString())
                .path("id")
                .asString());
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
        UUID variantId = UUID.fromString(jsonMapper
                .readTree(varRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        return new ProductVariantIds(productId, variantId);
    }

    private void setLegacyInactiveLowFlag(UUID tenantId, UUID inventoryId) throws SQLException {
        try (Connection conn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE inventory_items SET low_stock_alert_active = false WHERE tenant_id = ? AND id = ?")) {
                ps.setObject(1, tenantId);
                ps.setObject(2, inventoryId);
                ps.executeUpdate();
            }
            conn.commit();
        }
    }

    private boolean isLowStockAlertActive(UUID tenantId, UUID inventoryId) {
        return Boolean.TRUE.equals(tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("""
                                SELECT low_stock_alert_active
                                FROM inventory_items
                                WHERE tenant_id = :tid AND id = :id
                                """)
                        .param("tid", tenantId)
                        .param("id", inventoryId)
                        .query(Boolean.class)
                        .single()));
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

    private record ProductVariantIds(UUID productId, UUID variantId) {}

    @Test
    void lowStockFilterPaginationAndCursorBindingWorkCleanly() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("adj.filter@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        createLocation(kitId, "blr-filter", "Bengaluru Filter");

        UUID sku1 = createVariant(s.kitroomOwner(), kitId, "Low Item", "low-item", "LOW-01");
        UUID sku2 = createVariant(s.kitroomOwner(), kitId, "Low Item Two", "low-item-two", "LOW-02");
        UUID sku3 = createVariant(s.kitroomOwner(), kitId, "Healthy Item", "healthy-item", "OK-01");

        InventorySnapshot i1 =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku1).orElseThrow();
        InventorySnapshot i2 =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku2).orElseThrow();
        InventorySnapshot i3 =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku3).orElseThrow();

        performThresholdUpdate(s.kitroomOwner(), kitId, i1.inventoryId(), "1", 5)
                .andExpect(status().isOk());
        performThresholdUpdate(s.kitroomOwner(), kitId, i2.inventoryId(), "1", 5)
                .andExpect(status().isOk());
        performAdjustment(s.kitroomOwner(), kitId, i3.inventoryId(), "RESTOCK", 20, null, "Healthy", "flt-1")
                .andExpect(status().isOk());
        performThresholdUpdate(s.kitroomOwner(), kitId, i3.inventoryId(), "2", 2)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lowStock").value(false));

        MvcResult page1 = suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory")
                        .param("lowStock", "true")
                        .param("limit", "1")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].lowStock").value(true))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        String cursor = jsonMapper
                .readTree(page1.getResponse().getContentAsString())
                .get("nextCursor")
                .asString();

        suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory")
                        .param("lowStock", "true")
                        .param("limit", "1")
                        .param("cursor", cursor)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false));

        // Cursor generated under lowStock=true fails cleanly when replayed under lowStock=false.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory")
                        .param("lowStock", "false")
                        .param("cursor", cursor)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isBadRequest());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/inventory")
                        .param("lowStock", "false")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(i3.inventoryId().toString()))
                .andExpect(jsonPath("$.items[0].lowStock").value(false));
    }

    @Test
    void lowStockAlertsTriggerOncePerEpisodeAcrossReservationsExpiriesReleasesAndThresholds() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("adj.alerts@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        createLocation(kitId, "blr-main", "Bengaluru Main");

        UUID sku = createVariant(s.kitroomOwner(), kitId, "Club Scarf", "club-scarf", "SCARF-01");
        InventorySnapshot item =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku).orElseThrow();

        performAdjustment(s.kitroomOwner(), kitId, item.inventoryId(), "RESTOCK", 10, null, "Initial", "ep-1")
                .andExpect(status().isOk());
        performThresholdUpdate(s.kitroomOwner(), kitId, item.inventoryId(), "2", 3)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lowStock").value(false));
        assertThat(countLowStockOutboxEvents(kitId, item.inventoryId())).isZero();

        ReservationResult holdA = reservationPort.reserve(reserveCmd(kitId, "ep-res-a", sku, 6));
        assertThat(countLowStockOutboxEvents(kitId, item.inventoryId())).isZero();

        ReservationResult holdB = reservationPort.reserve(reserveCmd(kitId, "ep-res-b", sku, 1));
        assertThat(countLowStockOutboxEvents(kitId, item.inventoryId())).isEqualTo(1);

        reservationPort.allocate(new AllocateReservationCommand(
                kitId,
                holdA.reservationId(),
                "pay-a",
                suite.createStubOrder(kitId),
                ActorType.SYSTEM,
                "pay",
                "Captured"));
        performAdjustment(
                        s.kitroomOwner(), kitId, item.inventoryId(), "COUNT_CORRECTION", -1, null, "Drop to 2", "ep-2")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lowStockAlertActive").value(true))
                .andExpect(jsonPath("$.lowStockAlertTriggered").value(false));
        assertThat(countLowStockOutboxEvents(kitId, item.inventoryId())).isEqualTo(1);

        backdateReservationExpiry(kitId, holdB.reservationId());
        assertThat(expiryProcessor.expireTenantBatch(kitId, 10).expiredCount()).isEqualTo(1);
        assertThat(reservationPort
                        .findById(kitId, holdA.reservationId())
                        .orElseThrow()
                        .status())
                .isEqualTo(ReservationStatus.ALLOCATED);
        assertThat(reservationPort
                        .findById(kitId, holdB.reservationId())
                        .orElseThrow()
                        .status())
                .isEqualTo(ReservationStatus.EXPIRED);
        assertThat(countLowStockOutboxEvents(kitId, item.inventoryId())).isEqualTo(1);

        ReservationResult holdC = reservationPort.reserve(reserveCmd(kitId, "ep-res-c", sku, 1));
        assertThat(countLowStockOutboxEvents(kitId, item.inventoryId())).isEqualTo(1);

        performAdjustment(s.kitroomOwner(), kitId, item.inventoryId(), "COUNT_CORRECTION", 5, null, "Re-arm", "ep-3")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lowStockAlertActive").value(false));
        reservationPort.release(new ReleaseReservationCommand(
                kitId, holdC.reservationId(), "ep-rel-c", ActorType.SYSTEM, "checkout", "Customer cancelled"));

        long vBeforeDown = inventoryFacade
                .findInventoryById(kitId, item.inventoryId())
                .orElseThrow()
                .version();
        performThresholdUpdate(s.kitroomOwner(), kitId, item.inventoryId(), Long.toString(vBeforeDown), 1)
                .andExpect(status().isOk());
        performThresholdUpdate(s.kitroomOwner(), kitId, item.inventoryId(), Long.toString(vBeforeDown + 1L), 8)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lowStock").value(true))
                .andExpect(jsonPath("$.lowStockAlertActive").value(true));
        assertThat(countLowStockOutboxEvents(kitId, item.inventoryId())).isEqualTo(2);
    }

    @Test
    void enforcesScopedRbacPreconditionsUnknownFieldsAuditAndTenantLifecycle() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("adj.rbac@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();

        createLocation(kitId, "blr-main", "Bengaluru Main");
        UUID sku = createVariant(s.kitroomOwner(), kitId, "Track Pant", "track-pant", "PANT-01");
        InventorySnapshot kitItem =
                inventoryFacade.findActiveInventoryForVariant(kitId, sku).orElseThrow();

        MerchantSessionFixture manager =
                suite.registerAndVerifyMerchant("rbac.manager@commerceos.test", "InvManager!2026B", "Inv Manager");
        suite.inviteAndAccept(s.kitroomOwner(), kitId, manager.email(), SystemRole.MANAGER, List.of(), manager);

        MerchantSessionFixture catalogStaff =
                suite.registerAndVerifyMerchant("rbac.catalog@commerceos.test", "InvCatalog!2026B", "Inv Catalog");
        suite.inviteAndAccept(
                s.kitroomOwner(), kitId, catalogStaff.email(), SystemRole.CATALOG, List.of(), catalogStaff);

        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture financeStaff = suite.enrollMfa(
                suite.registerAndVerifyMerchant("rbac.finance@commerceos.test", "InvFinance!2026B", "Inv Finance"));
        suite.inviteAndAccept(
                s.kitroomOwner(), kitId, financeStaff.email(), SystemRole.FINANCE, List.of(), financeStaff);

        verifyRoleMatrix(s, kitId, loomId, kitItem.inventoryId(), manager, catalogStaff, financeStaff);
        verifyPreconditionsAuditAndLifecycle(s, kitId, kitItem.inventoryId());
    }

    private void verifyRestockQuarantineAndIdempotentReplay(
            DualTenantScenario s, UUID kitId, UUID loomId, UUID item1Id, UUID loomItemId) throws Exception {
        performAdjustment(s.kitroomOwner(), kitId, item1Id, "RESTOCK", 12, null, "Cafe\u0301 restock", "adj-restock-1")
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "false"))
                .andExpect(jsonPath("$.resultingOnHand").value(12))
                .andExpect(jsonPath("$.lowStock").value(false))
                .andExpect(jsonPath("$.lowStockAlertActive").value(false));

        performAdjustment(s.kitroomOwner(), kitId, item1Id, "QUARANTINE_MOVE", -3, null, "Seam check", "adj-qm-1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultingOnHand").value(9))
                .andExpect(jsonPath("$.resultingQuarantine").value(3));

        performAdjustment(
                        s.kitroomOwner(),
                        kitId,
                        item1Id,
                        "RESTOCK",
                        12,
                        "ON_HAND",
                        "Caf\u00e9 restock",
                        "adj-restock-1")
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andExpect(jsonPath("$.idempotentReplay").value(true))
                .andExpect(jsonPath("$.resultingOnHand").value(12))
                .andExpect(jsonPath("$.resultingQuarantine").value(0));

        performAdjustment(s.kitroomOwner(), kitId, item1Id, "RESTOCK", 15, null, "Tampered", "adj-restock-1")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        performAdjustment(s.loomcraftOwner(), loomId, loomItemId, "RESTOCK", 7, null, "Loom opening", "adj-restock-1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andExpect(jsonPath("$.resultingOnHand").value(7));
    }

    private void verifyCommitmentFloorAndQuarantineWriteOff(
            MerchantSessionFixture owner, UUID kitId, UUID sku1, UUID item1Id) throws Exception {
        ReservationResult hold = reservationPort.reserve(reserveCmd(kitId, "4c-hold-1", sku1, 5));
        reservationPort.allocate(new AllocateReservationCommand(
                kitId,
                hold.reservationId(),
                "pay:4c",
                suite.createStubOrder(kitId),
                ActorType.SYSTEM,
                "pay",
                "Captured"));
        reservationPort.reserve(reserveCmd(kitId, "4c-hold-2", sku1, 3));
        assertThat(countLowStockOutboxEvents(kitId, item1Id)).isEqualTo(2);

        for (String code : List.of("COUNT_CORRECTION", "DAMAGE_WRITE_OFF", "QUARANTINE_MOVE")) {
            performAdjustment(owner, kitId, item1Id, code, -2, null, "Floor fail", "floor-fail-" + code)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("STOCK_UNAVAILABLE"));
        }

        performAdjustment(
                        owner,
                        kitId,
                        item1Id,
                        "DAMAGE_WRITE_OFF",
                        -2,
                        "QUARANTINE",
                        "Disposed torn quarantine",
                        "adj-q-writeoff-1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deltaQuarantine").value(-2))
                .andExpect(jsonPath("$.resultingQuarantine").value(1));

        performAdjustment(owner, kitId, item1Id, "QUARANTINE_MOVE", 1, null, "Passed inspection", "adj-qm-back-1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deltaOnHand").value(1))
                .andExpect(jsonPath("$.deltaQuarantine").value(-1))
                .andExpect(jsonPath("$.resultingQuarantine").value(0));
    }

    private void verifyRoleMatrix(
            DualTenantScenario s,
            UUID kitId,
            UUID loomId,
            UUID itemId,
            MerchantSessionFixture manager,
            MerchantSessionFixture catalogStaff,
            MerchantSessionFixture financeStaff)
            throws Exception {
        MerchantSessionFixture fulfilment = s.kitroomSupport();

        performAdjustment(manager, kitId, itemId, "RESTOCK", 10, null, "Manager restock", "rbac-mgr-1")
                .andExpect(status().isOk());
        performAdjustment(fulfilment, kitId, itemId, "DAMAGE_WRITE_OFF", -1, null, "Damaged hem", "rbac-ful-1")
                .andExpect(status().isOk());
        performAdjustment(fulfilment, kitId, itemId, "QUARANTINE_MOVE", -2, null, "Stain quarantine", "rbac-ful-2")
                .andExpect(status().isOk());

        performAdjustment(fulfilment, kitId, itemId, "RESTOCK", 5, null, "Blocked restock", "rbac-ful-deny-1")
                .andExpect(status().isForbidden());
        performAdjustment(fulfilment, kitId, itemId, "COUNT_CORRECTION", 1, null, "Blocked count", "rbac-ful-deny-2")
                .andExpect(status().isForbidden());
        performAdjustment(fulfilment, kitId, itemId, "QUARANTINE_MOVE", 1, null, "Blocked release", "rbac-ful-deny-3")
                .andExpect(status().isForbidden());
        performThresholdUpdate(fulfilment, kitId, itemId, "4", 2).andExpect(status().isForbidden());

        for (MerchantSessionFixture denied : List.of(catalogStaff, financeStaff)) {
            performAdjustment(denied, kitId, itemId, "DAMAGE_WRITE_OFF", -1, null, "Denied", "deny-" + denied.userId())
                    .andExpect(status().isForbidden());
            performThresholdUpdate(denied, kitId, itemId, "4", 2).andExpect(status().isForbidden());
        }
        suite.mockMvc()
                .perform(post("/api/v1/merchant/inventory/adjustments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomShopper().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        performAdjustment(s.loomcraftOwner(), loomId, itemId, "RESTOCK", 5, null, "Cross tenant", "cross-adj-1")
                .andExpect(status().isNotFound());
        performThresholdUpdate(s.loomcraftOwner(), loomId, itemId, "4", 2).andExpect(status().isNotFound());
    }

    private void verifyPreconditionsAuditAndLifecycle(DualTenantScenario s, UUID kitId, UUID itemId) throws Exception {
        performThresholdUpdate(s.kitroomOwner(), kitId, itemId, "999", 2)
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"));
        performThresholdUpdate(s.kitroomOwner(), kitId, itemId, "W/\"4\"", 2)
                .andExpect(status().isPreconditionFailed());
        performThresholdUpdate(s.kitroomOwner(), kitId, itemId, "*", 2).andExpect(status().isPreconditionFailed());

        suite.mockMvc()
                .perform(post("/api/v1/merchant/inventory/adjustments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "inventoryId", itemId.toString(),
                                "reasonCode", "RESTOCK",
                                "quantityDelta", 1,
                                "reason", "Extra field test",
                                "operationKey", "unknown-prop-test",
                                "extraEvilField", "hack"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));

        assertThat(countAuditActions(kitId, "INVENTORY_ADJUSTED")).isEqualTo(3);
        assertThat(countAuditActions(kitId, "INVENTORY_ADJUSTMENT_DENIED")).isGreaterThanOrEqualTo(3);

        setTenantStatus(kitId, "RESTRICTED");
        performAdjustment(s.kitroomOwner(), kitId, itemId, "RESTOCK", 2, null, "Restricted allowed", "res-ok-1")
                .andExpect(status().isOk());

        setTenantStatus(kitId, "SUSPENDED");
        performAdjustment(s.kitroomOwner(), kitId, itemId, "RESTOCK", 2, null, "Suspended denied", "susp-no-1")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_SUSPENDED"));
    }

    private static ReserveStockCommand reserveCmd(UUID tenantId, String opKey, UUID variantId, int qty) {
        return new ReserveStockCommand(
                tenantId,
                opKey,
                null,
                null,
                null,
                ActorType.SYSTEM,
                "checkout-test",
                "checkout",
                List.of(new ReservationLineInput(variantId, null, qty, null, null)),
                List.of());
    }

    private void backdateReservationExpiry(UUID tenantId, UUID reservationId) {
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

    private ResultActions performAdjustment(
            MerchantSessionFixture actor,
            UUID tenantId,
            UUID inventoryId,
            String reasonCode,
            int quantityDelta,
            String bucket,
            String reason,
            String operationKey)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("inventoryId", inventoryId.toString());
        body.put("reasonCode", reasonCode);
        body.put("quantityDelta", quantityDelta);
        if (bucket != null) {
            body.put("bucket", bucket);
        }
        body.put("reason", reason);
        body.put("operationKey", operationKey);
        return suite.mockMvc()
                .perform(post("/api/v1/merchant/inventory/adjustments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(body)));
    }

    private ResultActions performThresholdUpdate(
            MerchantSessionFixture actor, UUID tenantId, UUID inventoryId, String ifMatch, int threshold)
            throws Exception {
        return suite.mockMvc()
                .perform(patch("/api/v1/merchant/inventory/" + inventoryId + "/threshold")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", ifMatch)
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("threshold", threshold))));
    }

    private void verifyLowStockQueryPlanAndAppendOnlyDbEnforcement(UUID tenantId) throws SQLException {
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
                        SELECT id
                        FROM public.inventory_items
                        WHERE tenant_id = '%s'
                          AND (on_hand::bigint - reserved::bigint - allocated::bigint) <= threshold::bigint
                        ORDER BY created_at DESC, id DESC
                        LIMIT 21
                        """.formatted(tenantId))) {
                    StringBuilder plan = new StringBuilder();
                    while (rs.next()) {
                        plan.append(rs.getString(1)).append('\n');
                    }
                    assertThat(plan.toString()).containsAnyOf("idx_inventory_items_tenant_low_stock", "Index");
                }
                assertThatThrownBy(() -> st.execute("UPDATE public.inventory_adjustments SET reason_code = 'RESTOCK'"))
                        .isInstanceOf(SQLException.class);
                conn.rollback();
            }
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    Statement st = conn.createStatement()) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
                assertThatThrownBy(() -> st.execute("DELETE FROM public.inventory_adjustments"))
                        .isInstanceOf(SQLException.class);
                conn.rollback();
            }
        }
    }

    private StockLocation createLocation(UUID tenantId, String code, String name) {
        return locationService.createStockLocation(new CreateStockLocationCommand(
                tenantId, code, name, "100 MG Road", null, "Bengaluru", "KA", "560001", "IN", true));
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

    private int countLowStockOutboxEvents(UUID tenantId, UUID inventoryId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("""
                                SELECT count(*)
                                FROM public.outbox_events
                                WHERE tenant_id = :tid
                                  AND type = 'inventory.low_stock.v1'
                                  AND aggregate_id = :aggId
                                """)
                        .param("tid", tenantId)
                        .param("aggId", inventoryId.toString())
                        .query(Integer.class)
                        .single());
    }

    private int countOutboxByState(UUID tenantId, String state) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.outbox_events WHERE tenant_id = :tid AND state = :st")
                        .param("tid", tenantId)
                        .param("st", state)
                        .query(Integer.class)
                        .single());
    }

    private int countStockMovements(UUID tenantId, UUID inventoryId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.stock_movements WHERE tenant_id = :tid AND inventory_id = :iid")
                        .param("tid", tenantId)
                        .param("iid", inventoryId)
                        .query(Integer.class)
                        .single());
    }

    private int countAuditActions(UUID tenantId, String action) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.audit_logs WHERE tenant_id = :tid AND action = :act")
                        .param("tid", tenantId)
                        .param("act", action)
                        .query(Integer.class)
                        .single());
    }

    private void setTenantStatus(UUID tenantId, String statusValue) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                PreparedStatement ps = conn.prepareStatement("UPDATE public.tenants SET status = ? WHERE id = ?")) {
            ps.setString(1, statusValue);
            ps.setObject(2, tenantId);
            ps.executeUpdate();
        }
    }
}
