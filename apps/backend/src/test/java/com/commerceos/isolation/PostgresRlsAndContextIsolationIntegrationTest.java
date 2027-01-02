package com.commerceos.isolation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.CommerceOsApplication;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.SchemaRlsRow;
import com.commerceos.isolation.TenantIsolationSuite.TenantDbSnapshot;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.internal.persistence.RbacJdbcRepository;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Verifies complete PostgreSQL catalog RLS inventory, runtime native SQL isolation across all
 * 9 tenant-owned tables under {@code app_runtime}, role boundaries, restricted {@code SECURITY DEFINER}
 * functions, single-connection HikariCP physical PID reuse, transaction propagation/suspension,
 * and disposable negative controls.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PostgresRlsAndContextIsolationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5pR2wN8k";
    private static final String MIGRATION_PW = "TestMigPw_3cL7qV4x";
    private static final String RUNTIME_PW = "TestAppPw_8mZ1bT6y";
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
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "1");
        registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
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
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private TenancyJdbcRepository tenancyRepository;

    @Autowired
    private RbacJdbcRepository rbacRepository;

    enum TenantRlsTable {
        TENANT_SETTINGS("tenant_settings", true, false),
        ONBOARDING_STATES("onboarding_states", true, false),
        SHOPPER_IDENTITIES("shopper_identities", true, false),
        SHOPPER_SESSIONS("shopper_sessions", true, true),
        SHOPPER_VERIFICATION_TOKENS("shopper_verification_tokens", true, true),
        AUDIT_LOGS("audit_logs", false, true),
        OUTBOX_EVENTS("outbox_events", true, false),
        MEMBERSHIPS("memberships", true, false),
        STAFF_INVITATIONS("staff_invitations", true, true),
        SIZE_GUIDES("size_guides", true, false),
        PRODUCTS("products", true, true),
        ATTRIBUTES("attributes", true, false),
        ATTRIBUTE_VALUES("attribute_values", true, true),
        PRODUCT_VARIANTS("product_variants", true, true),
        VARIANT_ATTRIBUTE_VALUES("variant_attribute_values", true, true),
        PRODUCT_IMAGES("product_images", true, true),
        PRODUCT_ATTRIBUTE_VALUES("product_attribute_values", true, true),
        CATEGORIES("categories", true, true),
        PRODUCT_CATEGORIES("product_categories", true, true),
        COLLECTIONS("collections", true, false),
        COLLECTION_PRODUCTS("collection_products", true, true),
        ADDON_DEFINITIONS("addon_definitions", true, true),
        PRODUCT_ADDONS("product_addons", true, true),
        STOCK_LOCATIONS("stock_locations", true, false),
        INVENTORY_ITEMS("inventory_items", true, true),
        STOCK_MOVEMENTS("stock_movements", false, true),
        INVENTORY_ADJUSTMENTS("inventory_adjustments", false, true),
        STOCK_RESERVATION_GROUPS("stock_reservation_groups", true, false),
        STOCK_RESERVATIONS("stock_reservations", true, true),
        THEMES("themes", true, false),
        PAGES("pages", true, true),
        PAGE_SECTIONS("page_sections", true, true),
        CUSTOMERS("customers", true, true),
        CUSTOMER_ADDRESSES("customer_addresses", true, true),
        PRIVACY_REQUESTS("privacy_requests", true, true),
        TAX_RULES("tax_rules", true, false),
        COUPONS("coupons", true, false),
        PROMOTION_RULES("promotion_rules", true, true),
        COUPON_COUNTERS("coupon_counters", true, true),
        COUPON_REDEMPTIONS("coupon_redemptions", true, true),
        CARTS("carts", true, true),
        CART_ITEMS("cart_items", true, true),
        CANCELLATION_REQUESTS("cancellation_requests", true, true),
        SEQUENCE_COUNTERS("sequence_counters", true, false),
        ORDERS("orders", true, true),
        ORDER_ITEMS("order_items", true, true),
        ORDER_ITEM_ADDONS("order_item_addons", true, true),
        ORDER_STATUS_HISTORY("order_status_history", false, true),
        IDEMPOTENCY_RECORDS("idempotency_records", true, false),
        PAYMENT_CONNECTIONS("payment_connections", true, false),
        PAYMENT_ATTEMPTS("payment_attempts", true, true),
        WEBHOOK_EVENTS("webhook_events", true, true),
        PAYMENT_TRANSACTIONS("payment_transactions", true, true),
        REFUNDS("refunds", true, true),
        COD_COLLECTIONS("cod_collections", true, true),
        SHIPMENTS("shipments", true, true),
        SHIPMENT_ITEMS("shipment_items", false, true),
        INVOICES("invoices", true, true),
        INVOICE_ITEMS("invoice_items", false, true),
        SHIPPING_CONNECTIONS("shipping_connections", true, false),
        SHIPPING_PROVIDER_OPERATIONS("shipping_provider_operations", true, true),
        SHIPPING_WEBHOOK_EVENTS("shipping_webhook_events", true, true),
        SHIPPING_TRACKING_EVENTS("shipping_tracking_events", false, true),
        RETURN_REQUESTS("return_requests", true, true),
        RETURN_ITEMS("return_items", true, true),
        RETURN_RECEIPTS("return_receipts", true, true),
        RETURN_INSPECTIONS("return_inspections", true, true),
        RETURN_EVIDENCE("return_evidence", true, true),
        RETURN_RESOLUTION_OBLIGATIONS("return_resolution_obligations", true, true),
        EXCHANGES("exchanges", true, true),
        REFUND_ITEMS("refund_items", false, true),
        REFUND_CREDIT_NOTE_LINKS("refund_credit_note_links", false, true),
        NOTIFICATION_LOGS("notification_logs", true, true),
        OUTBOX_REPLAY_HISTORY("outbox_replay_history", false, true),
        COMMERCE_EVENTS("commerce_events", false, true),
        DAILY_METRICS("daily_metrics", true, false),
        ANALYTICS_BUCKET_WATERMARKS("analytics_bucket_watermarks", true, false),
        EXPORT_JOBS("export_jobs", true, true),
        SUBSCRIPTIONS("subscriptions", true, false),
        SUBSCRIPTION_TERMS_HISTORY("subscription_terms_history", false, false),
        SUBSCRIPTION_BILLING_OPERATIONS("subscription_billing_operations", true, false),
        BILLING_INVOICES("billing_invoices", false, false),
        USAGE_COUNTERS("usage_counters", true, false);

        final String tableName;
        final boolean runtimeUpdateAllowed;
        final boolean hasCrossTenantCompositeParentFk;

        TenantRlsTable(String tableName, boolean runtimeUpdateAllowed, boolean hasCrossTenantCompositeParentFk) {
            this.tableName = tableName;
            this.runtimeUpdateAllowed = runtimeUpdateAllowed;
            this.hasCrossTenantCompositeParentFk = hasCrossTenantCompositeParentFk;
        }
    }

    static Stream<TenantRlsTable> allTenantTables() {
        return Stream.of(TenantRlsTable.values());
    }

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    private static final Set<String> EXPECTED_TENANT_SCOPED_TABLES = Set.of(
            "addon_definitions",
            "analytics_bucket_watermarks",
            "attributes",
            "attribute_values",
            "audit_logs",
            "billing_invoices",
            "cart_items",
            "carts",
            "cancellation_requests",
            "categories",
            "checkout_quotes",
            "cod_collections",
            "collection_products",
            "collections",
            "commerce_events",
            "coupon_counters",
            "coupon_redemptions",
            "coupons",
            "customer_addresses",
            "customers",
            "daily_metrics",
            "exchanges",
            "export_jobs",
            "idempotency_records",
            "inventory_adjustments",
            "inventory_items",
            "invoice_items",
            "invoices",
            "memberships",
            "notification_logs",
            "onboarding_states",
            "order_item_addons",
            "order_items",
            "order_status_history",
            "orders",
            "outbox_events",
            "outbox_replay_history",
            "page_sections",
            "pages",
            "payment_attempts",
            "payment_connections",
            "payment_transactions",
            "privacy_requests",
            "product_addons",
            "product_attribute_values",
            "product_categories",
            "product_images",
            "product_variants",
            "products",
            "promotion_rules",
            "refund_credit_note_links",
            "refund_items",
            "refunds",
            "return_evidence",
            "return_inspections",
            "return_items",
            "return_receipts",
            "return_requests",
            "return_resolution_obligations",
            "sequence_counters",
            "shipment_items",
            "shipments",
            "shipping_connections",
            "shipping_provider_operations",
            "shipping_tracking_events",
            "shipping_webhook_events",
            "shopper_identities",
            "shopper_sessions",
            "shopper_verification_tokens",
            "shipping_zones",
            "size_guides",
            "staff_invitations",
            "stock_locations",
            "stock_movements",
            "stock_reservation_groups",
            "stock_reservations",
            "subscriptions",
            "subscription_billing_operations",
            "subscription_terms_history",
            "tax_rules",
            "tenant_settings",
            "themes",
            "usage_counters",
            "variant_attribute_values",
            "webhook_events");

    @Test
    void catalogAuditVerifiesAllNineTenantTablesRlsAndRuntimeRoleBoundaries() throws Exception {
        try (Connection migConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            suite.assertAllTenantTablesForceRlsProtected(
                    migConn, EXPECTED_TENANT_SCOPED_TABLES, IsolationTestSupport.MIGRATION_USER);
        }

        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, null, appConn -> {
            assertThatThrownBy(() -> execSql(appConn, "SET ROLE migration_owner"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> execSql(appConn, "SET ROLE rls_lookup_owner"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> execSql(appConn, "ALTER TABLE public.tenant_settings DISABLE ROW LEVEL SECURITY"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> execSql(appConn, "CREATE TABLE public.rogue_probe (id int)"))
                    .isInstanceOf(SQLException.class);
            return null;
        });
    }

    @ParameterizedTest(name = "Native SQL app_runtime isolation on {0}")
    @MethodSource("allTenantTables")
    void nativeSqlUnderAppRuntimeEnforcesIsolationOnEveryTenantTable(TenantRlsTable table) throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("sql.shopper@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        seedExtraCrossTenantRows(s);

        // 1. Missing tenant context exposes 0 rows and rejects INSERT.
        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, null, appConn -> {
            assertThat(countSql(appConn, "SELECT count(*) FROM public." + table.tableName))
                    .isZero();
            assertSqlThrowsUnderSavepoint(appConn, () -> insertSyntheticRow(appConn, table, s, loomId));
            return null;
        });

        // 2. Bound to Kitroom: sees Kitroom rows only, explicit Loomcraft predicate returns 0 rows,
        // cross-tenant INSERT fails WITH CHECK, cross-tenant UPDATE affects 0 rows (or denied for append-only),
        // tenant_id reassignment fails, DELETE & TRUNCATE are denied.
        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, kitId, appConn -> {
            assertThat(countSql(appConn, "SELECT count(*) FROM public." + table.tableName))
                    .isGreaterThan(0);
            assertThat(countSqlParam(
                            appConn, "SELECT count(*) FROM public." + table.tableName + " WHERE tenant_id = ?", loomId))
                    .isZero();
            assertSqlThrowsUnderSavepoint(appConn, () -> insertSyntheticRow(appConn, table, s, loomId));
            assertDeleteTruncateIsolation(appConn, table, loomId);
            verifyUpdateAndReassignmentIsolation(appConn, table, kitId, loomId);
            return null;
        });

        // 3. Cross-tenant composite FK rejected even when bound to Loomcraft referencing Kitroom parent.
        if (table.hasCrossTenantCompositeParentFk) {
            suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, loomId, appConn -> {
                assertSqlThrowsUnderSavepoint(appConn, () -> insertCrossTenantCompositeFkViolation(appConn, table, s));
                return null;
            });
        }
    }

    @Test
    void singleConnectionPidReuseSecurityDefinerAndTxSuspensionContextIsolateTransactions() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("pid.shopper@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();

        // Single-connection HikariCP pool (max=1) guarantees identical PostgreSQL backend PID reuse across TXs.
        Integer pidKit1 = suite.executeInTrustedTenantTx(kitId, () -> currentBackendPidAndAssertTenant(kitId));
        Integer pidLoom1 = suite.executeInTrustedTenantTx(loomId, () -> currentBackendPidAndAssertTenant(loomId));
        assertThat(pidLoom1).isEqualTo(pidKit1);

        // Unbound TX sees NULL tenant setting and 0 tenant_settings rows on same physical backend PID.
        TransactionTemplate plainTx = new TransactionTemplate(transactionManager);
        Integer pidUnbound = plainTx.execute(status -> {
            String setting = jdbcClient
                    .sql("SELECT NULLIF(current_setting('app.tenant_id', true), '')")
                    .query(String.class)
                    .optional()
                    .orElse(null);
            assertThat(setting).isNull();
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.tenant_settings")
                            .query(Integer.class)
                            .single())
                    .isZero();
            return jdbcClient
                    .sql("SELECT pg_backend_pid()")
                    .query(Integer.class)
                    .single();
        });
        assertThat(pidUnbound).isEqualTo(pidKit1);

        // Rollback under Kitroom must not bleed into next Loomcraft transaction on the same physical PID.
        assertThatThrownBy(() -> suite.executeInTrustedTenantTx(kitId, () -> {
                    throw new IllegalStateException("Simulated rollback");
                }))
                .isInstanceOf(IllegalStateException.class);
        Integer pidAfterRollback =
                suite.executeInTrustedTenantTx(loomId, () -> currentBackendPidAndAssertTenant(loomId));
        assertThat(pidAfterRollback).isEqualTo(pidKit1);

        // Conflicting tenant bind inside active Kitroom TX must fail closed (REQUIRES_NEW suspension tested in
        // Milestone1AdversarialIsolationIntegrationTest under multi-connection pool).
        suite.executeInTrustedTenantTx(kitId, () -> {
            assertThat(TenantContextHolder.requireCurrentTenantId()).isEqualTo(kitId);
            assertThatThrownBy(() -> tenantTxExecutor.bindCurrentTransactionToTenant(loomId))
                    .isInstanceOf(CommerceOsException.class)
                    .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                            .isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED));
            Integer pidResumed = currentBackendPidAndAssertTenant(kitId);
            assertThat(pidResumed).isEqualTo(pidKit1);
            return null;
        });

        // Missing active transaction must throw IllegalTransactionStateException.
        assertThatThrownBy(() -> tenantTxExecutor.bindCurrentTransactionToTenant(kitId))
                .isInstanceOf(IllegalTransactionStateException.class);

        // Verify sequential PROPAGATION_NOT_SUPPORTED on the single physical pool connection exposes zero rows.
        TransactionTemplate notSupportedTx = new TransactionTemplate(transactionManager);
        notSupportedTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        notSupportedTx.executeWithoutResult(status -> assertThat(jdbcClient
                        .sql("SELECT count(*) FROM public.tenant_settings")
                        .query(Integer.class)
                        .single())
                .isZero());

        // Security-definer lookups fail closed on malformed/unknown inputs without disclosing tenants.
        assertThat(tenancyRepository.resolveVerifiedDomainViaLookupFn("unknown.commerceos.test"))
                .isEmpty();
        assertThat(tenancyRepository.resolveVerifiedDomainViaLookupFn("bad host!"))
                .isEmpty();
        assertThat(rbacRepository.resolveStaffInvitationViaLookupFn("0".repeat(64)))
                .isEmpty();
        assertThat(rbacRepository.listMerchantMembershipsViaLookupFn(UUID.randomUUID()))
                .isEmpty();
    }

    @Test
    void disposableNegativeControlsFlagMissingRlsTableCleanlyAndRestore() throws Exception {
        String disposableTable = "phase2d_neg_ctrl_unprotected";
        try (Connection migConn = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                Statement st = migConn.createStatement()) {
            st.execute("CREATE TABLE public." + disposableTable + " (id uuid PRIMARY KEY, tenant_id uuid NOT NULL)");
            List<SchemaRlsRow> auditRows = suite.discoverAndVerifyAllTenantRlsTables(migConn);
            SchemaRlsRow unprotected = auditRows.stream()
                    .filter(r -> disposableTable.equals(r.tableName()))
                    .findFirst()
                    .orElseThrow();
            assertThat(unprotected.rlsEnabled()).isFalse();
            assertThat(unprotected.forceRls()).isFalse();
            assertThatThrownBy(() -> suite.assertAllTenantTablesForceRlsProtected(
                            migConn, EXPECTED_TENANT_SCOPED_TABLES, IsolationTestSupport.MIGRATION_USER))
                    .isInstanceOf(AssertionError.class);
        } finally {
            try (Connection migConn = DriverManager.getConnection(
                            POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW);
                    Statement st = migConn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS public." + disposableTable);
            }
        }

        UUID dummyTenantId = UUID.randomUUID();
        TenantDbSnapshot baseline = new TenantDbSnapshot(dummyTenantId, 2, 2L, 2, 1, 1, 1, 1, 1, 3);
        TenantDbSnapshot mutated = new TenantDbSnapshot(dummyTenantId, 2, 3L, 2, 1, 1, 1, 1, 1, 3);
        assertThatThrownBy(() -> suite.assertCoreEntityStateUnchanged(baseline, mutated))
                .isInstanceOf(AssertionError.class);
    }

    private Integer currentBackendPidAndAssertTenant(UUID expectedTenantId) {
        String pgSetting = jdbcClient
                .sql("SELECT current_setting('app.tenant_id', true)")
                .query(String.class)
                .single();
        assertThat(pgSetting).isEqualTo(expectedTenantId.toString());
        int count = jdbcClient
                .sql("SELECT count(*) FROM public.tenant_settings")
                .query(Integer.class)
                .single();
        assertThat(count).isEqualTo(1);
        return jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
    }

    private final Map<UUID, UUID> seededSizeGuideIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededProductIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededAttributeIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededAttributeValueIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededDescAttributeIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededDescAttributeValueIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededVariantIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededCategoryIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededCollectionIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededAddonIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededLocationIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededInventoryItemIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededInventoryMovementIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededReservationGroupIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededThemeIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededPageIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededCustomerIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededCouponIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededCartIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededOrderIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededOrderItemIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededPaymentConnectionIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededPaymentAttemptIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededPaymentTransactionIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededCodOrderIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededUnusedCodOrderIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededShipmentIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededUnusedShipmentIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededInvoiceIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededUnusedInvoiceIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededShippingConnectionIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededReturnRequestIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededParentReturnRequestIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededUnusedReturnRequestIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededReturnItemIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededUnusedReturnItemIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededReturnObligationIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededRefundIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededOutboxIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededNotificationIds = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> seededOwnerUserIds = new ConcurrentHashMap<>();

    private void seedExtraCrossTenantRows(DualTenantScenario s) {
        seededOwnerUserIds.put(s.kitroom().tenantId(), s.kitroomOwner().userId());
        seededOwnerUserIds.put(s.loomcraft().tenantId(), s.loomcraftOwner().userId());
        seedTenantExtraRows(s.kitroom().tenantId(), "kit");
        seedTenantExtraRows(s.loomcraft().tenantId(), "loom");
        seedPhase4DTenantExtraRows(
                s.kitroom().tenantId(), "kit", s.kitroomShopper().userId());
        seedPhase4DTenantExtraRows(
                s.loomcraft().tenantId(), "loom", s.loomcraftShopper().userId());
        seedPhase7EExportRow(s.kitroom().tenantId(), s.kitroomOwner().userId(), "kit");
        seedPhase7EExportRow(s.loomcraft().tenantId(), s.loomcraftOwner().userId(), "loom");
        seedPhase10D2BillingOpRow(s.kitroom().tenantId(), s.kitroomOwner().userId(), "kit");
        seedPhase10D2BillingOpRow(s.loomcraft().tenantId(), s.loomcraftOwner().userId(), "loom");
        seedPhase10D4BillingInvoiceRow(s.kitroom().tenantId(), "kit");
        seedPhase10D4BillingInvoiceRow(s.loomcraft().tenantId(), "loom");
        seedPhase10E2UsageCounterRow(s.kitroom().tenantId());
        seedPhase10E2UsageCounterRow(s.loomcraft().tenantId());
    }

    private void seedPhase10E2UsageCounterRow(UUID tenantId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.usage_counters (
                                id, tenant_id, entitlement_key, period, used_value, updated_at
                            ) VALUES (
                                :id, :tid, 'max_products', 'LIFETIME', 1, now()
                            )
                            ON CONFLICT (tenant_id, entitlement_key, period) DO NOTHING
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .update();
            return null;
        });
    }

    private void seedPhase10D4BillingInvoiceRow(UUID tenantId, String prefix) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.billing_invoices (
                                id, tenant_id, subscription_id, invoice_number, fiscal_series,
                                external_invoice_id, provider, provider_payment_id, plan_code, plan_version,
                                billing_interval, period_start, period_end, currency,
                                base_amount_paise, tax_rate_bps, cgst_paise, sgst_paise, igst_paise,
                                tax_paise, total_amount_paise, supply_type,
                                merchant_legal_name, gst_provisional, state, snapshot_json,
                                issued_at, paid_at, created_at
                            ) VALUES (
                                :id, :tid, (SELECT id FROM public.subscriptions WHERE tenant_id = :tid LIMIT 1),
                                :invNum, 'FY26-27', :extInvId, 'RAZORPAY', 'pay_seed_rls', 'STARTER', 1,
                                'MONTHLY', now() - interval '30 days', now(), 'INR',
                                79900, 0, 0, 0, 0, 0, 79900, 'UNCONFIGURED_PROVISIONAL',
                                'Seed Merchant', true, 'PAID', '{}'::jsonb,
                                now(), now(), now()
                            )
                            ON CONFLICT (tenant_id, external_invoice_id) DO NOTHING
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("invNum", "COS-SEED-" + prefix.toUpperCase(java.util.Locale.ROOT) + "-00001")
                    .param("extInvId", "seed-inv-" + prefix)
                    .update();
            return null;
        });
    }

    private void seedPhase10D2BillingOpRow(UUID tenantId, UUID ownerId, String prefix) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.subscription_billing_operations (
                                id, tenant_id, subscription_id, operation_key, request_hash,
                                operation_kind, target_plan_id, target_plan_code, target_plan_version,
                                billing_interval, currency, unit_price_paise, pricing_provisional,
                                provider, provider_environment, provider_plan_id, status,
                                initiated_by_user_id, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, NULL, :opKey, repeat('d', 64),
                                'INITIATE_SUBSCRIPTION', 'a1000000-0000-0000-0000-000000000002', 'GROWTH', 1,
                                'MONTHLY', 'INR', 149900, true,
                                'RAZORPAY', 'TEST', 'plan_seed_rls', 'REJECTED',
                                :ownerId, 1, now(), now()
                            )
                            ON CONFLICT (tenant_id, operation_key) DO NOTHING
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("opKey", "seed-bop-" + prefix)
                    .param("ownerId", ownerId)
                    .update();
            return null;
        });
    }

    private void seedPhase7EExportRow(UUID tenantId, UUID requesterId, String prefix) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.export_jobs (
                                id, tenant_id, requester_id, type, filters, timezone,
                                range_start_date, range_end_date, status,
                                idempotency_key_hash, request_hash, attempt_count,
                                next_attempt_at, artifact_cleanup_status,
                                requested_at, updated_at, version
                            ) VALUES (
                                :id, :tid, :requesterId, 'SALES', '{}'::jsonb, 'Asia/Kolkata',
                                CURRENT_DATE, CURRENT_DATE, 'PENDING',
                                md5(:seedKey) || md5(:seedKey), repeat('c', 64), 0,
                                now(), 'NOT_APPLICABLE', now(), now(), 1
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("requesterId", requesterId)
                    .param("seedKey", "seed-exp-" + prefix)
                    .update();
            return null;
        });
    }

    private void seedTenantExtraRows(UUID tenantId, String prefix) {
        UUID guideId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID attrId = UUID.randomUUID();
        UUID valId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();

        seededSizeGuideIds.put(tenantId, guideId);
        seededProductIds.put(tenantId, productId);
        seededAttributeIds.put(tenantId, attrId);
        seededAttributeValueIds.put(tenantId, valId);
        seededVariantIds.put(tenantId, variantId);

        seedOutboxAndNotificationRow(tenantId, prefix);
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.size_guides (
                                id, tenant_id, code, title, unit_default, measurements,
                                active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, :title, 'CM',
                                '{"columns":[{"key":"chest","label":"Chest"}],"rows":[{"label":"M","values":{"chest":100}}]}'::jsonb,
                                true, 1, now(), now()
                            )
                            """)
                    .param("id", guideId)
                    .param("tid", tenantId)
                    .param("code", prefix + "-guide")
                    .param("title", prefix + " Guide")
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, country_of_origin,
                                cod_allowed, size_guide_id, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :title, :slug, 'DRAFT', 'STANDARD', 'IN',
                                true, :sgId, 1, now(), now()
                            )
                            """)
                    .param("id", productId)
                    .param("tid", tenantId)
                    .param("title", prefix + " Product")
                    .param("slug", prefix + "-product")
                    .param("sgId", guideId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.attributes (
                                id, tenant_id, code, label, type, filterable, variant_axis,
                                version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, :label, 'SELECT', true, true, 1, now(), now()
                            )
                            """)
                    .param("id", attrId)
                    .param("tid", tenantId)
                    .param("code", prefix + "_axis")
                    .param("label", prefix + " Axis")
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.attribute_values (
                                id, tenant_id, attribute_id, code, label, sort_order,
                                version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :attrId, 'std', 'Standard', 1, 1, now(), now()
                            )
                            """)
                    .param("id", valId)
                    .param("tid", tenantId)
                    .param("attrId", attrId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature,
                                price_paise, currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pid, :sku, :sig, 100000, 'INR', true, 200, 1, now(), now()
                            )
                            """)
                    .param("id", variantId)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("sku", prefix.toUpperCase(java.util.Locale.ROOT) + "-SKU-1")
                    .param("sig", attrId + "=" + valId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.variant_attribute_values (
                                id, tenant_id, variant_id, attribute_id, attribute_value_id,
                                is_variant_axis, created_at
                            ) VALUES (
                                :id, :tid, :vid, :aid, :avid, true, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", variantId)
                    .param("aid", attrId)
                    .param("avid", valId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_images (
                                id, tenant_id, product_id, variant_id, upload_id,
                                quarantine_key, alt_text, sort_order, status, active,
                                expected_content_type, expected_size_bytes, upload_expires_at,
                                version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pid, :vid, :uid,
                                :qkey, 'Seeded alt', 0, 'UPLOADING', true,
                                'image/jpeg', 1024, now() + interval '10 minutes',
                                1, now(), now()
                            )
                            """)
                    .param("id", mediaId)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("vid", variantId)
                    .param("uid", UUID.randomUUID())
                    .param("qkey", "quarantine/" + tenantId + "/" + mediaId + "/init")
                    .update();
            return null;
        });
        seedPhase3CTenantExtraRows(tenantId, prefix, productId);
    }

    private void seedPhase3CTenantExtraRows(UUID tenantId, String prefix, UUID productId) {
        UUID descAttrId = UUID.randomUUID();
        UUID descValId = UUID.randomUUID();
        UUID categoryId = UUID.randomUUID();
        UUID collectionId = UUID.randomUUID();
        UUID themeId = UUID.randomUUID();
        UUID pageId = UUID.randomUUID();

        seededDescAttributeIds.put(tenantId, descAttrId);
        seededDescAttributeValueIds.put(tenantId, descValId);
        seededCategoryIds.put(tenantId, categoryId);
        seededCollectionIds.put(tenantId, collectionId);
        seededThemeIds.put(tenantId, themeId);
        seededPageIds.put(tenantId, pageId);

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.attributes (
                                id, tenant_id, code, label, type, filterable, variant_axis,
                                version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, :label, 'SELECT', true, false, 1, now(), now()
                            )
                            """)
                    .param("id", descAttrId)
                    .param("tid", tenantId)
                    .param("code", prefix + "_desc")
                    .param("label", prefix + " Desc")
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.attribute_values (
                                id, tenant_id, attribute_id, code, label, sort_order,
                                version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :attrId, 'desc-val', 'Desc Val', 1, 1, now(), now()
                            )
                            """)
                    .param("id", descValId)
                    .param("tid", tenantId)
                    .param("attrId", descAttrId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_attribute_values (
                                id, tenant_id, product_id, attribute_id, attribute_value_id,
                                is_variant_axis, created_at
                            ) VALUES (
                                :id, :tid, :pid, :aid, :avid, false, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("aid", descAttrId)
                    .param("avid", descValId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.categories (
                                id, tenant_id, parent_id, title, slug, sort_order, active,
                                version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, NULL, :title, :slug, 0, true, 1, now(), now()
                            )
                            """)
                    .param("id", categoryId)
                    .param("tid", tenantId)
                    .param("title", prefix + " Category")
                    .param("slug", prefix + "-cat")
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_categories (
                                id, tenant_id, product_id, category_id, created_at
                            ) VALUES (
                                :id, :tid, :pid, :cid, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("cid", categoryId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.collections (
                                id, tenant_id, title, slug, status, revision, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :title, :slug, 'DRAFT', 1, 1, now(), now()
                            )
                            """)
                    .param("id", collectionId)
                    .param("tid", tenantId)
                    .param("title", prefix + " Collection")
                    .param("slug", prefix + "-coll")
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.collection_products (
                                id, tenant_id, collection_id, product_id, position, created_at
                            ) VALUES (
                                :id, :tid, :colId, :pid, 0, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("colId", collectionId)
                    .param("pid", productId)
                    .update();
            return null;
        });
        seedStorefrontExtraRows(tenantId, prefix, themeId, pageId);
        seedPhase3DTenantExtraRows(tenantId, prefix, productId);
        seedPhase4ATenantExtraRows(tenantId, prefix, seededVariantIds.get(tenantId));
    }

    private void seedPhase4ATenantExtraRows(UUID tenantId, String prefix, UUID variantId) {
        UUID locationId = UUID.randomUUID();
        UUID inventoryItemId = UUID.randomUUID();
        seededLocationIds.put(tenantId, locationId);
        seededInventoryItemIds.put(tenantId, inventoryItemId);
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_locations (
                                id, tenant_id, code, name, address_line1, city, state_code,
                                postal_code, country_code, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, :name, '10 Warehouse Way', 'Bengaluru', 'KA',
                                '560001', 'IN', true, 1, now(), now()
                            )
                            """)
                    .param("id", locationId)
                    .param("tid", tenantId)
                    .param("code", prefix + "-wh")
                    .param("name", prefix + " Warehouse")
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.inventory_items (
                                id, tenant_id, variant_id, location_id,
                                on_hand, reserved, allocated, quarantine, threshold,
                                version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :vid, :lid, 15, 2, 1, 0, 5, 1, now(), now()
                            )
                            """)
                    .param("id", inventoryItemId)
                    .param("tid", tenantId)
                    .param("vid", variantId)
                    .param("lid", locationId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_movements (
                                id, tenant_id, inventory_id, type,
                                delta_on_hand, delta_reserved, delta_allocated, delta_quarantine,
                                resulting_on_hand, resulting_reserved, resulting_allocated, resulting_quarantine,
                                reference_type, reference_id, actor_type, actor_id,
                                operation_key, reason, occurred_at
                            ) VALUES (
                                :id, :tid, :iid, 'INITIALIZE',
                                0, 0, 0, 0, 15, 2, 1, 0,
                                'RLS_SEED', :lid, 'SYSTEM', 'rls-test',
                                :opKey, 'RLS isolation seed', now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("iid", inventoryItemId)
                    .param("lid", locationId)
                    .param("opKey", "rls-seed-" + prefix + "-" + inventoryItemId)
                    .update();
            UUID movementId = UUID.randomUUID();
            seededInventoryMovementIds.put(tenantId, movementId);
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_movements (
                                id, tenant_id, inventory_id, type,
                                delta_on_hand, delta_reserved, delta_allocated, delta_quarantine,
                                resulting_on_hand, resulting_reserved, resulting_allocated, resulting_quarantine,
                                reference_type, reference_id, actor_type, actor_id,
                                operation_key, reason, occurred_at
                            ) VALUES (
                                :id, :tid, :iid, 'RESTOCK',
                                2, 0, 0, 0, 17, 2, 1, 0,
                                'INVENTORY_ADJUSTMENT', :adjRefId, 'MERCHANT_USER', 'rls-merchant',
                                :opKey, 'RLS adjustment seed movement', now()
                            )
                            """)
                    .param("id", movementId)
                    .param("tid", tenantId)
                    .param("iid", inventoryItemId)
                    .param("adjRefId", movementId)
                    .param("opKey", "rls-adj-mov-" + prefix + "-" + movementId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.inventory_adjustments (
                                id, tenant_id, inventory_id, movement_id, reason_code, operation_key,
                                request_hash, actor_id, inventory_version_after, threshold_after,
                                low_stock_alert_active, low_stock_alert_triggered, low_stock_event_id, created_at
                            ) VALUES (
                                :id, :tid, :iid, :mid, 'RESTOCK', :opKey,
                                repeat('a', 64), 'rls-merchant', 2, 5,
                                false, false, NULL, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("iid", inventoryItemId)
                    .param("mid", movementId)
                    .param("opKey", "rls-adj-" + prefix + "-" + movementId)
                    .update();
            UUID reservationGroupId = UUID.randomUUID();
            seededReservationGroupIds.put(tenantId, reservationGroupId);
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_reservation_groups (
                                id, tenant_id, operation_key, request_hash, order_id,
                                status, expires_at, resolved_at, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :opKey, repeat('a', 64), NULL,
                                'ACTIVE', now() + interval '15 minutes', NULL, now(), now()
                            )
                            """)
                    .param("id", reservationGroupId)
                    .param("tid", tenantId)
                    .param("opKey", "rls-res-grp-" + prefix + "-" + reservationGroupId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_reservations (
                                id, tenant_id, reservation_id, order_id, order_item_id, order_item_addon_id,
                                inventory_id, quantity, status, expires_at, operation_key, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :resId, NULL, NULL, NULL,
                                :iid, 2, 'ACTIVE', now() + interval '15 minutes', :opKey, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("resId", reservationGroupId)
                    .param("iid", inventoryItemId)
                    .param("opKey", reservationGroupId + ":" + inventoryItemId)
                    .update();
            return null;
        });
    }

    private void seedPhase3DTenantExtraRows(UUID tenantId, String prefix, UUID productId) {
        UUID addonId = UUID.randomUUID();
        seededAddonIds.put(tenantId, addonId);
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.addon_definitions (
                                id, tenant_id, code, type, label, price_paise, currency,
                                validation_schema, component_variant_id, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, 'TEXT', :label, 5000, 'INR',
                                '{}'::jsonb, NULL, true, 1, now(), now()
                            )
                            """)
                    .param("id", addonId)
                    .param("tid", tenantId)
                    .param("code", prefix + "_note")
                    .param("label", prefix + " Note")
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_addons (
                                id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at
                            ) VALUES (
                                :id, :tid, :pid, :aid, 'TEXT', '{"required":false}'::jsonb, 0, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("aid", addonId)
                    .update();
            return null;
        });
    }

    private void seedStorefrontExtraRows(UUID tenantId, String prefix, UUID themeId, UUID pageId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient.sql("""
                            INSERT INTO public.themes (
                                id, tenant_id, preset_code, revision, status, settings,
                                version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'EDITORIAL_DEFAULT', 2, 'DRAFT', '{}'::jsonb,
                                1, now(), now()
                            )
                            """).param("id", themeId).param("tid", tenantId).update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.pages (
                                id, tenant_id, slug, revision_id, title, seo, status,
                                version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :slug, :revId, :title, '{}'::jsonb, 'DRAFT',
                                1, now(), now()
                            )
                            """)
                    .param("id", pageId)
                    .param("tid", tenantId)
                    .param("slug", prefix + "-draft-page")
                    .param("revId", themeId)
                    .param("title", prefix + " Draft Page")
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.page_sections (
                                id, tenant_id, page_id, type, position, props, schema_version,
                                created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pageId, 'FOOTER', 0, '{"copyright":"Demo"}'::jsonb, 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("pageId", pageId)
                    .update();
            return null;
        });
    }

    private void seedPhase4DTenantExtraRows(UUID tenantId, String prefix, UUID shopperIdentityId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            UUID customerId = jdbcClient
                    .sql("SELECT id FROM public.customers WHERE tenant_id = :tid AND shopper_identity_id = :sid")
                    .param("tid", tenantId)
                    .param("sid", shopperIdentityId)
                    .query(UUID.class)
                    .single();
            seededCustomerIds.put(tenantId, customerId);
            jdbcClient
                    .sql("""
                            INSERT INTO public.customer_addresses (
                                id, tenant_id, customer_id, recipient_name, phone, line1, line2,
                                city, state_code, postal_code, country, default_flag, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :cid, :recipient, '9876543210', '10 MG Road', NULL,
                                'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("cid", customerId)
                    .param("recipient", prefix + " Customer")
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.privacy_requests (
                                id, tenant_id, customer_id, shopper_identity_id, requester_email, requester_ref_hash,
                                type, status, verification_method, operation_key, request_hash,
                                verified_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :cid, :sid, :email, repeat('a', 64),
                                'EXPORT', 'VERIFIED', 'AUTHENTICATED_SESSION', :opKey, repeat('b', 64),
                                now(), 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("cid", customerId)
                    .param("sid", shopperIdentityId)
                    .param("email", prefix + ".privacy@x.test")
                    .param("opKey", "rls-pr-" + prefix + "-" + UUID.randomUUID())
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.tax_rules (
                                id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                                gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'STANDARD', '61091000', 0, NULL,
                                1200, now() - interval '1 day', NULL, 'ACTIVE', 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .update();
            seedPhase5BCouponRows(tenantId, prefix, customerId);
            seedPhase5CCartRows(tenantId, customerId);
            seedPhase6AOrderRows(tenantId, prefix, customerId);
            seedPhase6BPaymentRows(tenantId, prefix, seededOrderIds.get(tenantId));
            seedPhase6DCodRows(tenantId, customerId);
            seedPhase7AFulfilmentAndInvoiceRows(
                    tenantId,
                    prefix,
                    seededOrderIds.get(tenantId),
                    seededOrderItemIds.get(tenantId),
                    seededLocationIds.get(tenantId));
            seedPhase7CCancellationRows(tenantId);
            return null;
        });
    }

    private void seedPhase7CCancellationRows(UUID tenantId) {
        jdbcClient
                .sql("""
                        INSERT INTO public.cancellation_requests (
                            id, tenant_id, order_id, requester_type, requester_id, reason, items_snapshot, status,
                            reviewed_by, reviewed_at, review_reason, resolved_at, idempotency_reference,
                            financial_recovery_reference, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :orderId, 'SHOPPER', 'rls-seed', 'RLS seed', '[]'::jsonb,
                            'PENDING_REVIEW', NULL, NULL, NULL, NULL, 'rls-seed', NULL, 1, now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("orderId", seededOrderIds.get(tenantId))
                .update();
    }

    private void seedPhase6AOrderRows(UUID tenantId, String prefix, UUID customerId) {
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        seededOrderIds.put(tenantId, orderId);
        seededOrderItemIds.put(tenantId, itemId);
        jdbcClient
                .sql("""
                        INSERT INTO public.sequence_counters (
                            id, tenant_id, series_type, fiscal_series, next_number, created_at, updated_at
                        ) VALUES (:id, :tid, 'ORDER', '2026', 2, now(), now())
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.orders (
                            id, tenant_id, display_number, customer_id, quote_id, cart_id,
                            payment_method, contact_snapshot, address_snapshot, policy_snapshot,
                            currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                            cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                            tax_paise, grand_total_paise, status, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :num, :cid, NULL, :cartId,
                            'PREPAID', '{"recipientName":"RLS"}'::jsonb, '{"postalCode":"560001"}'::jsonb, '{}'::jsonb,
                            'INR', 10000, 0, 0, 0, 0, 10000, 600, 600, 0, 0,
                            1200, 11200, 'PENDING_PAYMENT', 1, now(), now()
                        )
                        """)
                .param("id", orderId)
                .param("tid", tenantId)
                .param("num", "ORD-2026-00001")
                .param("cid", customerId)
                .param("cartId", seededCartIds.get(tenantId))
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.order_items (
                            id, tenant_id, order_id, product_id, variant_id, cart_line_id,
                            product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot,
                            options_snapshot, hsn_code, tax_class, gst_rate_bps, cod_allowed_snapshot,
                            ordered_qty, unit_price_paise, addon_unit_total_paise, configured_unit_price_paise,
                            addon_total_paise, line_subtotal_paise, discount_paise, taxable_paise,
                            cgst_paise, sgst_paise, utgst_paise, igst_paise, shipping_paise, line_total_paise,
                            has_addons, created_at
                        ) VALUES (
                            :id, :tid, :oid, :pid, :vid, 'line-1',
                            'rls-slug', 'RLS-SKU', 'RLS Item', 'DEFAULT',
                            '{}'::jsonb, '6109', 'STANDARD', 1200, false,
                            1, 10000, 0, 10000, 0, 10000, 0, 10000, 600, 600, 0, 0, 0, 11200, true, now()
                        )
                        """)
                .param("id", itemId)
                .param("tid", tenantId)
                .param("oid", orderId)
                .param("pid", seededProductIds.get(tenantId))
                .param("vid", seededVariantIds.get(tenantId))
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.order_item_addons (
                            id, tenant_id, order_item_id, addon_definition_id, addon_code_snapshot,
                            type, label_snapshot, input_value, configuration_hash_snapshot, quantity,
                            price_paise, tax_paise, component_variant_id_snapshot, component_units_per_item, created_at
                        ) VALUES (
                            :id, :tid, :iid, NULL, 'RLS_TEXT',
                            'TEXT', 'Label', 'VALUE', repeat('1', 64), 1,
                            0, 0, NULL, 0, now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("iid", itemId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.order_status_history (
                            id, tenant_id, order_id, prior_status, new_status, actor, actor_type, reason, occurred_at
                        ) VALUES (
                            :id, :tid, :oid, NULL, 'PENDING_PAYMENT', 'shopper:rls', 'SHOPPER', 'RLS seed', now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("oid", orderId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.idempotency_records (
                            id, tenant_id, actor_scope, operation, key_hash, request_hash,
                            resource_id, response_state, expires_at, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :scope, 'checkout.create_order', repeat('2', 64), repeat('3', 64),
                            :oid, 'COMPLETED', now() + interval '7 days', now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("scope", "customer:" + prefix + "-" + customerId)
                .param("oid", orderId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.commerce_events (
                            id, tenant_id, event_id, dedup_key, event_type, source_event_type,
                            schema_version, source_kind, aggregate_type, aggregate_id, order_id,
                            reference_id, payment_method, is_test, eligible_for_metrics, currency,
                            occurred_at, ingested_at, facts_payload
                        ) VALUES (
                            :id, :tid, :eid, :dedupKey, 'ORDER_CONFIRMED', 'orders.confirmed.v1',
                            1, 'DIRECT', 'Order', :oid::text, :oid,
                            :oid::text, 'PREPAID', false, true, 'INR',
                            now(), now(), '{}'::jsonb
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("eid", UUID.randomUUID())
                .param("dedupKey", "rls-ce-" + prefix + "-" + orderId)
                .param("oid", orderId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.daily_metrics (
                            id, tenant_id, metric_day, timezone, definition_version, currency,
                            last_aggregated_at, created_at, updated_at
                        ) VALUES (
                            :id, :tid, CURRENT_DATE, 'Asia/Kolkata', 1, 'INR',
                            now(), now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.analytics_bucket_watermarks (
                            id, tenant_id, metric_day, timezone, dirty_seq, aggregated_seq,
                            created_at, updated_at
                        ) VALUES (
                            :id, :tid, CURRENT_DATE, 'Asia/Kolkata', 1, 0, now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .update();
    }

    private void seedPhase6BPaymentRows(UUID tenantId, String prefix, UUID orderId) {
        UUID connectionId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        UUID webhookId = UUID.randomUUID();
        UUID txId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        seededPaymentConnectionIds.put(tenantId, connectionId);
        seededPaymentAttemptIds.put(tenantId, attemptId);
        seededPaymentTransactionIds.put(tenantId, txId);
        String connRef = "pconn_" + prefix + "_" + connectionId.toString().substring(0, 8);
        String acct = "acc_" + prefix + "_001";
        jdbcClient
                .sql("""
                        INSERT INTO public.payment_connections (
                            id, tenant_id, connection_ref, provider, mode, external_account_id,
                            key_id_masked, encrypted_credentials, encrypted_webhook_secret,
                            encryption_key_id, credential_version, status, validation_status,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :ref, 'RAZORPAY', 'TEST', :acct,
                            'rzp_test_****1234', 'env:v1:kek-v1:cipher', NULL,
                            'kek-v1', 1, 'ACTIVE', 'UNVERIFIED', 1, now(), now()
                        )
                        """)
                .param("id", connectionId)
                .param("tid", tenantId)
                .param("ref", "pconn_" + prefix + "_" + connectionId.toString().substring(0, 8))
                .param("acct", "acc_" + prefix + "_001")
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.payment_attempts (
                            id, tenant_id, order_id, connection_id, connection_ref, credential_version,
                            provider, mode, expected_external_account_id, attempt_number,
                            local_operation_key, request_hash, state, outcome_uncertainty,
                            expected_amount_paise, currency, expires_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :oid, :cid, :ref, 1,
                            'RAZORPAY', 'TEST', :acct, 1,
                            :opKey, repeat('a', 64), 'CREATED', 'NONE',
                            11200, 'INR', now() + interval '15 minutes', 1, now(), now()
                        )
                        """)
                .param("id", attemptId)
                .param("tid", tenantId)
                .param("oid", orderId)
                .param("cid", connectionId)
                .param("ref", "pconn_" + prefix + "_" + connectionId.toString().substring(0, 8))
                .param("acct", "acc_" + prefix + "_001")
                .param(
                        "opKey",
                        "rcp_" + prefix + "_"
                                + attemptId.toString().replace("-", "").substring(0, 16))
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.webhook_events (
                            id, tenant_id, connection_id, connection_ref, provider, mode,
                            external_account_id, provider_event_id, event_type,
                            provider_order_id, provider_payment_id, payload_hash,
                            encrypted_payload, encryption_key_id, signature_verified_version,
                            status, conflict_detected, conflict_count, attempts, max_attempts,
                            received_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :cid, :ref, 'RAZORPAY', 'TEST',
                            :acct, :evtId, 'payment.captured',
                            'order_rls_1', 'pay_rls_1', repeat('d', 64),
                            'env:v1:kek-v1:wh', 'kek-v1', 1,
                            'PROCESSED', false, 0, 1, 8,
                            now(), 1, now(), now()
                        )
                        """)
                .param("id", webhookId)
                .param("tid", tenantId)
                .param("cid", connectionId)
                .param("ref", connRef)
                .param("acct", acct)
                .param("evtId", "evt_rls_" + prefix + "_1")
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.payment_transactions (
                            id, tenant_id, order_id, attempt_id, connection_id,
                            expected_external_account_id, mode, provider, provider_order_id,
                            provider_payment_id, type, amount_paise, currency, provider_state,
                            signature_verified, authoritative_source, commercial_status,
                            occurred_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :oid, :aid, :cid,
                            :acct, 'TEST', 'RAZORPAY', 'order_rls_1',
                            'pay_rls_1', 'CAPTURE', 11200, 'INR', 'captured',
                            true, 'WEBHOOK', 'CONFIRMED_ORDER',
                            now(), 1, now(), now()
                        )
                        """)
                .param("id", txId)
                .param("tid", tenantId)
                .param("oid", orderId)
                .param("aid", attemptId)
                .param("cid", connectionId)
                .param("acct", acct)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.refunds (
                            id, tenant_id, order_id, payment_transaction_id, connection_id,
                            provider_payment_id, refund_channel, operation_key, amount_paise,
                            currency, status, reason_code, reason, initiated_by,
                            attempts, max_attempts, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :oid, :txId, :cid,
                            'pay_rls_1', 'GATEWAY', :opKey, 11200,
                            'INR', 'REQUESTED', 'RLS_SEED', 'RLS isolation seed', 'SYSTEM_CAPTURE_PROCESSOR',
                            0, 8, 1, now(), now()
                        )
                        """)
                .param("id", refundId)
                .param("tid", tenantId)
                .param("oid", orderId)
                .param("txId", txId)
                .param("cid", connectionId)
                .param("opKey", "ref-rls-" + refundId.toString().substring(0, 8))
                .update();
        seededRefundIds.put(tenantId, refundId);
        jdbcClient
                .sql("""
                        INSERT INTO public.refund_items (
                            id, tenant_id, refund_id, order_id, order_item_id,
                            return_item_id, return_resolution_obligation_id,
                            component_type, quantity, amount_paise, created_at
                        ) VALUES (
                            :id, :tid, :refId, :oid, NULL,
                            NULL, NULL,
                            'SHIPPING', 0, 1200, now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("refId", refundId)
                .param("oid", orderId)
                .update();
    }

    private void seedPhase6DCodRows(UUID tenantId, UUID customerId) {
        UUID codOrderId = UUID.randomUUID();
        UUID probeCodOrderId = UUID.randomUUID();
        UUID codCollectionId = UUID.randomUUID();
        seededCodOrderIds.put(tenantId, codOrderId);
        seededUnusedCodOrderIds.put(tenantId, probeCodOrderId);
        String orderInsertSql = """
                INSERT INTO public.orders (
                    id, tenant_id, display_number, customer_id, quote_id, cart_id,
                    payment_method, contact_snapshot, address_snapshot, policy_snapshot,
                    currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                    cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                    tax_paise, grand_total_paise, status, version, created_at, updated_at
                ) VALUES (
                    :id, :tid, :num, :cid, NULL, NULL,
                    'COD', '{"recipientName":"RLS COD"}'::jsonb, '{"postalCode":"560001"}'::jsonb, '{}'::jsonb,
                    'INR', 10000, 0, 0, 0, 500, 10500, 525, 525, 0, 0,
                    1050, 11550, 'CONFIRMED', 1, now(), now()
                )
                """;
        jdbcClient
                .sql(orderInsertSql)
                .param("id", codOrderId)
                .param("tid", tenantId)
                .param("num", "ORD-2026-00002")
                .param("cid", customerId)
                .update();
        jdbcClient
                .sql(orderInsertSql)
                .param("id", probeCodOrderId)
                .param("tid", tenantId)
                .param("num", "ORD-2026-00003")
                .param("cid", customerId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.cod_collections (
                            id, tenant_id, order_id, expected_amount_paise, collected_amount_paise,
                            currency, status, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :oid, 11550, NULL, 'INR', 'DUE', 1, now(), now()
                        )
                        """)
                .param("id", codCollectionId)
                .param("tid", tenantId)
                .param("oid", codOrderId)
                .update();
    }

    private void seedPhase7AFulfilmentAndInvoiceRows(
            UUID tenantId, String prefix, UUID orderId, UUID orderItemId, UUID locationId) {
        UUID shipmentId = UUID.randomUUID();
        UUID unusedShipmentId = UUID.randomUUID();
        UUID invoiceId = UUID.randomUUID();
        UUID unusedInvoiceId = UUID.randomUUID();
        seededShipmentIds.put(tenantId, shipmentId);
        seededUnusedShipmentIds.put(tenantId, unusedShipmentId);
        seededInvoiceIds.put(tenantId, invoiceId);
        seededUnusedInvoiceIds.put(tenantId, unusedInvoiceId);

        insertSeededShipment(tenantId, orderId, locationId, shipmentId, "rls-ship-" + prefix);
        insertSeededShipment(tenantId, orderId, locationId, unusedShipmentId, "rls-ship-probe-" + prefix);
        jdbcClient
                .sql("""
                        INSERT INTO public.shipment_items (
                            id, tenant_id, shipment_id, order_id, order_item_id, quantity, created_at
                        ) VALUES (:id, :tid, :sid, :oid, :oiId, 1, now())
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("sid", shipmentId)
                .param("oid", orderId)
                .param("oiId", orderItemId)
                .update();

        insertSeededInvoice(tenantId, orderId, shipmentId, invoiceId, "INV-2026-00001");
        insertSeededInvoice(tenantId, orderId, null, unusedInvoiceId, "INV-2026-00002");
        jdbcClient
                .sql("""
                        INSERT INTO public.invoice_items (
                            id, tenant_id, invoice_id, order_id, order_item_id, quantity,
                            sku_snapshot, title_snapshot, hsn_code, tax_class, gst_rate_bps,
                            subtotal_paise, discount_paise, taxable_paise, cgst_paise, sgst_paise,
                            utgst_paise, igst_paise, tax_paise, line_total_paise, created_at
                        ) VALUES (
                            :id, :tid, :invId, :oid, :oiId, 1,
                            'RLS-SKU', 'RLS Item', '6109', 'STANDARD', 1200,
                            10000, 0, 10000, 600, 600, 0, 0, 1200, 11200, now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("invId", invoiceId)
                .param("oid", orderId)
                .param("oiId", orderItemId)
                .update();
        UUID rlsCreditNoteId = UUID.randomUUID();
        jdbcClient
                .sql("""
                        INSERT INTO public.invoices (
                            id, tenant_id, order_id, shipment_id, type, document_kind, original_invoice_id,
                            fiscal_series, invoice_number, currency, subtotal_paise, discount_paise,
                            shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise,
                            cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise,
                            snapshot, issued_by, issued_at, pdf_status, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :oid, NULL, 'CREDIT_NOTE', 'CREDIT_NOTE', :origInvId,
                            '2026', 'CN-2026-00001', 'INR', 1000, 0, 0, 0, 0, 1000,
                            0, 0, 0, 0, 0, 1000,
                            '{}'::jsonb, 'rls-seed', now(), 'PENDING', 1, now(), now()
                        )
                        """)
                .param("id", rlsCreditNoteId)
                .param("tid", tenantId)
                .param("oid", orderId)
                .param("origInvId", invoiceId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.refund_credit_note_links (
                            id, tenant_id, refund_id, order_id, original_invoice_id, credit_note_id,
                            operation_key, allocated_subtotal_paise, allocated_discount_paise,
                            allocated_shipping_paise, allocated_shipping_discount_paise,
                            allocated_cod_fee_paise, allocated_taxable_paise, allocated_tax_paise,
                            allocated_total_paise, created_at
                        ) VALUES (
                            :id, :tid, :refId, :oid, :origInvId, :cnId,
                            :opKey, 1000, 0, 0, 0, 0, 1000, 0, 1000, now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("refId", seededRefundIds.get(tenantId))
                .param("oid", orderId)
                .param("origInvId", invoiceId)
                .param("cnId", rlsCreditNoteId)
                .param("opKey", "rls-cn-seed-" + prefix)
                .update();
        insertSeededShippingConnection(tenantId, shipmentId);
        insertSeededReturnRows(tenantId, prefix, orderId, orderItemId, shipmentId, locationId);
    }

    private void insertSeededReturnRows(
            UUID tenantId, String prefix, UUID orderId, UUID orderItemId, UUID shipmentId, UUID locationId) {
        UUID retReqId = UUID.randomUUID();
        UUID unusedRetReqId = UUID.randomUUID();
        UUID probeRetReqId = UUID.randomUUID();
        UUID retItemId = UUID.randomUUID();
        UUID unusedRetItemId = UUID.randomUUID();
        seededReturnRequestIds.put(tenantId, probeRetReqId);
        seededParentReturnRequestIds.put(tenantId, retReqId);
        seededUnusedReturnRequestIds.put(tenantId, unusedRetReqId);
        seededReturnItemIds.put(tenantId, retItemId);
        seededUnusedReturnItemIds.put(tenantId, unusedRetItemId);
        for (var entry : Map.of(retReqId, "rls-ret-1", unusedRetReqId, "rls-ret-2", probeRetReqId, "rls-ret-3")
                .entrySet()) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.return_requests (
                                id, tenant_id, order_id, requester_type, requester_id, reason, requested_resolution,
                                status, policy_snapshot, review_reason, reviewed_by, reviewed_at, received_by,
                                received_at, resolution_reference, idempotency_reference, version,
                                created_at, updated_at
                            ) VALUES (
                                :id, :tid, :oid, 'SHOPPER', 'rls-shopper', 'DEFECTIVE', 'REFUND',
                                'RECEIVED', '{"returnWindowDays":7}'::jsonb, 'Approved', 'rls-merch', now(),
                                'rls-merch', now(), NULL, :idem, 1, now(), now()
                            )
                            """)
                    .param("id", entry.getKey())
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("idem", entry.getValue() + "-" + prefix)
                    .update();
        }
        for (var item : List.of(Map.entry(retItemId, retReqId), Map.entry(unusedRetItemId, unusedRetReqId))) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.return_items (
                                id, tenant_id, return_request_id, order_id, order_item_id, shipment_id,
                                requested_qty, approved_qty, received_qty, inspected_qty, restock_qty,
                                quarantine_qty, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :reqId, :oid, :oiId, :sid,
                                1, 1, 1, 1, 1, 0, 1, now(), now()
                            )
                            """)
                    .param("id", item.getKey())
                    .param("tid", tenantId)
                    .param("reqId", item.getValue())
                    .param("oid", orderId)
                    .param("oiId", orderItemId)
                    .param("sid", shipmentId)
                    .update();
        }
        jdbcClient
                .sql("""
                        INSERT INTO public.return_receipts (
                            id, tenant_id, return_request_id, return_item_id, stock_location_id,
                            quantity, operation_key, received_by, received_at, created_at
                        ) VALUES (:id, :tid, :reqId, :riId, :locId, 1, :opKey, 'rls-merch', now(), now())
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("reqId", retReqId)
                .param("riId", retItemId)
                .param("locId", locationId)
                .param("opKey", "rls-ret-rcpt-" + prefix)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.return_inspections (
                            id, tenant_id, return_request_id, return_item_id, stock_location_id,
                            restock_qty, quarantine_qty, reason, operation_key, inspected_by, inspected_at, created_at
                        ) VALUES (:id, :tid, :reqId, :riId, :locId, 1, 0, 'Good', :opKey, 'rls-merch', now(), now())
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("reqId", retReqId)
                .param("riId", retItemId)
                .param("locId", locationId)
                .param("opKey", "rls-ret-insp-" + prefix)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.return_evidence (
                            id, tenant_id, return_request_id, object_key, sha256, content_type,
                            status, uploaded_by, created_at
                        ) VALUES (
                            :id, :tid, :reqId, :objKey, repeat('a', 64), 'image/jpeg', 'APPROVED', 'rls-shopper', now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("reqId", retReqId)
                .param("objKey", "return-evidence/approved/" + tenantId + "/" + retReqId)
                .update();
        UUID obligationId = UUID.randomUUID();
        seededReturnObligationIds.put(tenantId, obligationId);
        jdbcClient
                .sql("""
                        INSERT INTO public.return_resolution_obligations (
                            id, tenant_id, return_request_id, return_item_id, order_id, order_item_id,
                            requested_resolution, status, operation_key, resolution_snapshot, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :reqId, :riId, :oid, :oiId,
                            'EXCHANGE', 'PENDING', :opKey, '{"inspectedQuantity":1}'::jsonb, now(), now()
                        )
                        """)
                .param("id", obligationId)
                .param("tid", tenantId)
                .param("reqId", retReqId)
                .param("riId", retItemId)
                .param("oid", orderId)
                .param("oiId", orderItemId)
                .param("opKey", "rls-ret-res-" + prefix)
                .update();
        UUID variantId = seededVariantIds.get(tenantId);
        jdbcClient
                .sql("""
                        INSERT INTO public.exchanges (
                            id, tenant_id, return_request_id, return_item_id, return_resolution_obligation_id,
                            original_order_id, original_order_item_id, replacement_order_id,
                            source_variant_id, target_variant_id, quantity, status, operation_key, request_hash,
                            requested_by, requested_at, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :reqId, :riId, :oblId,
                            :oid, :oiId, NULL,
                            :varId, :varId, 1, 'CANCELLED', :opKey, repeat('a', 64),
                            'rls-shopper', now(), now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("reqId", retReqId)
                .param("riId", retItemId)
                .param("oblId", obligationId)
                .param("oid", orderId)
                .param("oiId", orderItemId)
                .param("varId", variantId)
                .param("opKey", "rls-exch-" + prefix)
                .update();
    }

    private void insertSeededShippingConnection(UUID tenantId, UUID shipmentId) {
        UUID shipConnId = UUID.randomUUID();
        seededShippingConnectionIds.put(tenantId, shipConnId);
        jdbcClient
                .sql("""
                        INSERT INTO public.shipping_connections (
                            id, tenant_id, connection_ref, provider, mode, external_account_id,
                            pickup_location_name, email_masked, encrypted_credentials,
                            encryption_key_id, credential_version, status, validation_status,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :ref, 'SHIPROCKET', 'TEST', 'sr_rls_seed',
                            'Primary', 'rl****@seed.in', 'env:v1:kek-v1:seed',
                            'kek-v1', 1, 'ACTIVE', 'UNVERIFIED',
                            1, now(), now()
                        )
                        """)
                .param("id", shipConnId)
                .param("tid", tenantId)
                .param("ref", "sconn_rls_" + shipConnId.toString().substring(0, 8))
                .update();
        UUID opId = UUID.randomUUID();
        jdbcClient
                .sql("""
                        INSERT INTO public.shipping_provider_operations (
                            id, tenant_id, shipment_id, connection_id, credential_version,
                            provider, mode, operation_type, local_operation_key, request_hash,
                            state, reconcile_attempts, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :sid, :cid, 1,
                            'SHIPROCKET', 'TEST', 'CANCEL_SHIPMENT', :opKey, repeat('e', 64),
                            'FAILED', 0, 1, now(), now()
                        )
                        """)
                .param("id", opId)
                .param("tid", tenantId)
                .param("sid", shipmentId)
                .param("cid", shipConnId)
                .param("opKey", "sr:rls:" + opId.toString().substring(0, 12))
                .update();
        UUID whId = UUID.randomUUID();
        jdbcClient
                .sql("""
                        INSERT INTO public.shipping_webhook_events (
                            id, tenant_id, connection_id, connection_ref, provider, mode, dedup_key,
                            event_type, payload_hash, encryption_key_id, signature_verified_version,
                            status, conflict_detected, conflict_count, attempts, max_attempts,
                            lease_generation, received_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :cid, :ref, 'SHIPROCKET', 'TEST', :dedup,
                            'tracking.shipped', repeat('b', 64), 'kek-v1', 1,
                            'PROCESSED', false, 0, 1, 8, 0, now(), 1, now(), now()
                        )
                        """)
                .param("id", whId)
                .param("tid", tenantId)
                .param("cid", shipConnId)
                .param("ref", "sconn_rls_" + shipConnId.toString().substring(0, 8))
                .param("dedup", "wh-rls-" + whId.toString().substring(0, 12))
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.shipping_tracking_events (
                            id, tenant_id, shipment_id, source, mapped_state, occurred_at, created_at
                        ) VALUES (
                            :id, :tid, :sid, 'WEBHOOK', 'SHIPPED', now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("sid", shipmentId)
                .update();
    }

    private void insertSeededShipment(UUID tenantId, UUID orderId, UUID locationId, UUID shipmentId, String opKey) {
        jdbcClient
                .sql("""
                        INSERT INTO public.shipments (
                            id, tenant_id, order_id, origin_location_id, carrier, tracking_number,
                            tracking_url, state, operation_key, address_snapshot, charge_paise,
                            created_by, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :oid, :locId, 'MANUAL', NULL,
                            NULL, 'DRAFT', :opKey, '{"postalCode":"560001"}'::jsonb, 0,
                            'rls-seed', 1, now(), now()
                        )
                        """)
                .param("id", shipmentId)
                .param("tid", tenantId)
                .param("oid", orderId)
                .param("locId", locationId)
                .param("opKey", opKey)
                .update();
    }

    private void insertSeededInvoice(
            UUID tenantId, UUID orderId, UUID shipmentId, UUID invoiceId, String invoiceNumber) {
        jdbcClient
                .sql("""
                        INSERT INTO public.invoices (
                            id, tenant_id, order_id, shipment_id, type, document_kind,
                            original_invoice_id, fiscal_series, invoice_number, currency,
                            subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                            cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise,
                            igst_paise, tax_paise, grand_total_paise, snapshot, issued_by,
                            issued_at, pdf_status, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :oid, :sid, 'INVOICE', 'TAX_INVOICE',
                            NULL, '2026', :invNum, 'INR',
                            10000, 0, 0, 0,
                            0, 10000, 600, 600, 0,
                            0, 1200, 11200, '{"rls":true}'::jsonb, 'rls-seed',
                            now(), 'PENDING', 1, now(), now()
                        )
                        """)
                .param("id", invoiceId)
                .param("tid", tenantId)
                .param("oid", orderId)
                .param("sid", shipmentId)
                .param("invNum", invoiceNumber)
                .update();
    }

    private void seedPhase5CCartRows(UUID tenantId, UUID customerId) {
        UUID cartId = UUID.randomUUID();
        seededCartIds.put(tenantId, cartId);
        jdbcClient
                .sql("""
                        INSERT INTO public.carts (
                            id, tenant_id, customer_id, guest_token_hash, status, applied_coupon_code,
                            merged_into_cart_id, merged_at, anonymized_at, expires_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :cid, NULL, 'ACTIVE', NULL,
                            NULL, NULL, NULL, now() + interval '30 days', 1, now(), now()
                        )
                        """)
                .param("id", cartId)
                .param("tid", tenantId)
                .param("cid", customerId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.cart_items (
                            id, tenant_id, cart_id, product_id, variant_id, configuration, configuration_hash,
                            quantity, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :cartId, :pid, :vid, '[]'::jsonb, repeat('0', 64),
                            1, 1, now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("cartId", cartId)
                .param("pid", seededProductIds.get(tenantId))
                .param("vid", seededVariantIds.get(tenantId))
                .update();
    }

    private void seedPhase5BCouponRows(UUID tenantId, String prefix, UUID customerId) {
        UUID couponId = UUID.randomUUID();
        seededCouponIds.put(tenantId, couponId);
        jdbcClient
                .sql("""
                        INSERT INTO public.coupons (
                            id, tenant_id, normalized_code, name, discount_type, discount_amount_paise,
                            currency, valid_from, applies_to_all, verified_customer_required, status,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :code, :name, 'FIXED', 5000,
                            'INR', now() - interval '1 day', false, false, 'ACTIVE',
                            1, now(), now()
                        )
                        """)
                .param("id", couponId)
                .param("tid", tenantId)
                .param("code", prefix.toUpperCase() + "SEED10")
                .param("name", prefix + " Seed Coupon")
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.promotion_rules (
                            id, tenant_id, coupon_id, rule_type, product_id, collection_id, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :cid, 'INCLUDE_PRODUCT', :pid, NULL, now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("cid", couponId)
                .param("pid", seededProductIds.get(tenantId))
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.coupon_counters (
                            id, tenant_id, coupon_id, counter_scope, verified_customer_key,
                            reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :cid, 'GLOBAL', NULL, 1, 0, 0, 1, now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("cid", couponId)
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.coupon_redemptions (
                            id, tenant_id, coupon_id, customer_id, verified_customer_key, order_id,
                            operation_key, request_hash, coupon_code_snapshot, coupon_version_snapshot,
                            discount_type_snapshot, eligible_basis_paise, discount_amount_paise, currency,
                            state, overage_flag, reserved_at, expires_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :cid, :custId, :custKey, NULL,
                            :opKey, repeat('c', 64), :code, 1,
                            'FIXED', 50000, 5000, 'INR',
                            'RESERVED', false, now(), now() + interval '15 minutes', 1, now(), now()
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("cid", couponId)
                .param("custId", customerId)
                .param("custKey", "CUST:" + customerId)
                .param("opKey", "rls-cr-" + prefix + "-" + UUID.randomUUID())
                .param("code", prefix.toUpperCase() + "SEED10")
                .update();
    }

    private void insertSyntheticRow(Connection conn, TenantRlsTable table, DualTenantScenario s, UUID targetTenantId)
            throws SQLException {
        UUID rowId = UUID.randomUUID();
        String sql = switch (table) {
            case ATTRIBUTES,
                    ATTRIBUTE_VALUES,
                    PRODUCT_VARIANTS,
                    VARIANT_ATTRIBUTE_VALUES,
                    PRODUCT_IMAGES,
                    PRODUCT_ATTRIBUTE_VALUES,
                    CATEGORIES,
                    PRODUCT_CATEGORIES,
                    COLLECTIONS,
                    COLLECTION_PRODUCTS,
                    ADDON_DEFINITIONS,
                    PRODUCT_ADDONS -> buildCatalogSyntheticSql(table, s, targetTenantId, rowId);
            case STOCK_LOCATIONS,
                    INVENTORY_ITEMS,
                    STOCK_MOVEMENTS,
                    INVENTORY_ADJUSTMENTS,
                    STOCK_RESERVATION_GROUPS,
                    STOCK_RESERVATIONS ->
                buildInventorySyntheticSql(table, s.loomcraft().tenantId(), targetTenantId, rowId);
            case THEMES, PAGES, PAGE_SECTIONS -> buildStorefrontSyntheticSql(table, s, targetTenantId, rowId);
            case CUSTOMERS, CUSTOMER_ADDRESSES, PRIVACY_REQUESTS ->
                buildCustomerSyntheticSql(table, s, targetTenantId, rowId);
            case TAX_RULES ->
                "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise, gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId
                        + "', 'REDUCED', NULL, 0, NULL, 500, now(), NULL, 'DRAFT', 1, now(), now())";
            case COUPONS, PROMOTION_RULES, COUPON_COUNTERS, COUPON_REDEMPTIONS ->
                buildCouponSyntheticSql(table, s, targetTenantId, rowId);
            case CARTS, CART_ITEMS -> buildCartSyntheticSql(table, s.loomcraft().tenantId(), targetTenantId, rowId);
            case SEQUENCE_COUNTERS,
                    ORDERS,
                    ORDER_ITEMS,
                    ORDER_ITEM_ADDONS,
                    ORDER_STATUS_HISTORY,
                    CANCELLATION_REQUESTS,
                    IDEMPOTENCY_RECORDS,
                    SHIPMENTS,
                    SHIPMENT_ITEMS,
                    INVOICES,
                    INVOICE_ITEMS -> buildOrderSyntheticSql(table, s.loomcraft().tenantId(), targetTenantId, rowId);
            case SHIPPING_CONNECTIONS,
                    SHIPPING_PROVIDER_OPERATIONS,
                    SHIPPING_WEBHOOK_EVENTS,
                    SHIPPING_TRACKING_EVENTS,
                    NOTIFICATION_LOGS,
                    OUTBOX_REPLAY_HISTORY,
                    COMMERCE_EVENTS,
                    DAILY_METRICS,
                    ANALYTICS_BUCKET_WATERMARKS,
                    EXPORT_JOBS,
                    SUBSCRIPTIONS,
                    SUBSCRIPTION_TERMS_HISTORY,
                    SUBSCRIPTION_BILLING_OPERATIONS,
                    BILLING_INVOICES,
                    USAGE_COUNTERS ->
                buildShippingSyntheticSql(table, s.loomcraft().tenantId(), targetTenantId, rowId);
            case RETURN_REQUESTS,
                    RETURN_ITEMS,
                    RETURN_RECEIPTS,
                    RETURN_INSPECTIONS,
                    RETURN_EVIDENCE,
                    RETURN_RESOLUTION_OBLIGATIONS,
                    EXCHANGES -> buildReturnSyntheticSql(table, s.loomcraft().tenantId(), targetTenantId, rowId);
            case PAYMENT_CONNECTIONS,
                    PAYMENT_ATTEMPTS,
                    WEBHOOK_EVENTS,
                    PAYMENT_TRANSACTIONS,
                    REFUNDS,
                    REFUND_ITEMS,
                    REFUND_CREDIT_NOTE_LINKS,
                    COD_COLLECTIONS ->
                buildPaymentSyntheticSql(table, s.loomcraft().tenantId(), targetTenantId, rowId);
            default -> buildCoreSyntheticSql(table, s, targetTenantId, rowId);
        };
        execSql(conn, sql);
    }

    private String buildNotificationSyntheticSql(UUID targetTenantId, UUID rowId) {
        return "INSERT INTO public.notification_logs (id, tenant_id, event_id, event_type, schema_version, channel, "
                + "template_key, template_version, dedup_key, recipient_ref, status, attempt_count, max_attempts, "
                + "outcome_certainty, created_at, updated_at) "
                + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + UUID.randomUUID()
                + "', 'orders.confirmed.v1', 1, 'EMAIL', 'order.confirmed', 1, 'prb-" + rowId
                + "', 'email-hmac:probe', 'PENDING', 0, 5, 'NONE', now(), now())";
    }

    private String buildOutboxReplayHistorySyntheticSql(UUID loomId, UUID targetTenantId, UUID rowId) {
        return "INSERT INTO public.outbox_replay_history (id, tenant_id, outbox_event_id, notification_log_id, "
                + "target_consumer, actor_id, reason, prior_state, prior_attempts, scheduled_state, created_at) "
                + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOutboxIds.get(loomId) + "', '"
                + seededNotificationIds.get(loomId)
                + "', 'NOTIFICATION', 'probe-actor', 'rls probe replay', 'DEAD_LETTER', 5, 'PENDING', now())";
    }

    private void seedOutboxAndNotificationRow(UUID tenantId, String prefix) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            UUID outboxId = UUID.randomUUID();
            UUID outboxEventId = UUID.randomUUID();
            UUID notificationId = UUID.randomUUID();
            seededOutboxIds.put(tenantId, outboxId);
            seededNotificationIds.put(tenantId, notificationId);
            jdbcClient
                    .sql("""
                            INSERT INTO public.outbox_events (
                                id, tenant_id, event_id, aggregate_type, aggregate_id,
                                aggregate_version, type, schema_version, safe_payload,
                                created_at, available_at, state, attempts, max_attempts
                            ) VALUES (
                                :id, :tid, :eid, 'Test', :agg, 1, :evtType,
                                1, '{}'::jsonb, now(), now(), 'PENDING', 0, 3
                            )
                            """)
                    .param("id", outboxId)
                    .param("tid", tenantId)
                    .param("eid", outboxEventId)
                    .param("agg", "agg-" + prefix)
                    .param("evtType", "test." + prefix)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.notification_logs (
                                id, tenant_id, event_id, source_outbox_id, event_type, schema_version,
                                channel, template_key, template_version, dedup_key, recipient_ref,
                                status, attempt_count, max_attempts, outcome_certainty, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :eid, :outboxId, 'orders.confirmed.v1', 1,
                                'EMAIL', 'order.confirmed', 1, :dedupKey, :rcptRef,
                                'PENDING', 0, 5, 'NONE', now(), now()
                            )
                            """)
                    .param("id", notificationId)
                    .param("tid", tenantId)
                    .param("eid", outboxEventId)
                    .param("outboxId", outboxId)
                    .param("dedupKey", "rls-notif-" + prefix)
                    .param("rcptRef", "email-hmac:" + prefix)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.outbox_replay_history (
                                id, tenant_id, outbox_event_id, notification_log_id, target_consumer,
                                actor_id, reason, prior_state, prior_attempts, scheduled_state, created_at
                            ) VALUES (
                                :id, :tid, :outboxId, :notifId, 'NOTIFICATION',
                                :actorId, 'seed rls isolation replay', 'DEAD_LETTER', 3, 'PENDING', now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("outboxId", outboxId)
                    .param("notifId", notificationId)
                    .param("actorId", "seed-" + prefix)
                    .update();
            return null;
        });
    }

    private String buildPaymentSyntheticSql(TenantRlsTable table, UUID loomId, UUID targetTenantId, UUID rowId) {
        return switch (table) {
            case PAYMENT_CONNECTIONS ->
                "INSERT INTO public.payment_connections (id, tenant_id, connection_ref, provider, mode, "
                        + "external_account_id, key_id_masked, encrypted_credentials, encryption_key_id, "
                        + "credential_version, status, validation_status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'pconn_prb_"
                        + rowId.toString().substring(0, 8) + "', 'RAZORPAY', 'LIVE', 'acc_prb_1', "
                        + "'rzp_live_****9999', 'env:v1:kek-v1:prb', 'kek-v1', 1, 'ACTIVE', 'UNVERIFIED', 1, now(), now())";
            case PAYMENT_ATTEMPTS ->
                "INSERT INTO public.payment_attempts (id, tenant_id, order_id, connection_id, connection_ref, "
                        + "credential_version, provider, mode, expected_external_account_id, attempt_number, "
                        + "local_operation_key, request_hash, state, outcome_uncertainty, expected_amount_paise, "
                        + "currency, expires_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderIds.get(loomId)
                        + "', '" + seededPaymentConnectionIds.get(loomId) + "', 'pconn_prb', 1, "
                        + "'RAZORPAY', 'TEST', 'acc_loom_001', 2, 'rcp_prb_"
                        + rowId.toString().replace("-", "").substring(0, 16)
                        + "', repeat('b', 64), 'FAILED', 'NONE', 11200, 'INR', now() + interval '15 minutes', 1, now(), now())";
            case WEBHOOK_EVENTS ->
                "INSERT INTO public.webhook_events (id, tenant_id, connection_id, connection_ref, provider, mode, "
                        + "external_account_id, provider_event_id, event_type, provider_order_id, provider_payment_id, "
                        + "payload_hash, encrypted_payload, encryption_key_id, signature_verified_version, status, "
                        + "conflict_detected, conflict_count, attempts, max_attempts, received_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededPaymentConnectionIds.get(loomId)
                        + "', 'pconn_prb', 'RAZORPAY', 'TEST', 'acc_loom_001', 'evt_prb_"
                        + rowId.toString().substring(0, 8)
                        + "', 'payment.captured', 'order_prb_1', 'pay_prb_1', repeat('e', 64), 'env:v1:kek-v1:prb', "
                        + "'kek-v1', 1, 'RECEIVED', false, 0, 0, 8, now(), 1, now(), now())";
            case PAYMENT_TRANSACTIONS ->
                "INSERT INTO public.payment_transactions (id, tenant_id, order_id, attempt_id, connection_id, "
                        + "expected_external_account_id, mode, provider, provider_order_id, provider_payment_id, type, "
                        + "amount_paise, currency, provider_state, signature_verified, authoritative_source, "
                        + "commercial_status, occurred_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderIds.get(loomId)
                        + "', '" + seededPaymentAttemptIds.get(loomId) + "', '" + seededPaymentConnectionIds.get(loomId)
                        + "', 'acc_loom_001', 'TEST', 'RAZORPAY', 'order_prb_1', 'pay_prb_"
                        + rowId.toString().substring(0, 8)
                        + "', 'CAPTURE', 11200, 'INR', 'captured', true, 'WEBHOOK', 'REFUND_REQUIRED', now(), 1, now(), now())";
            case REFUNDS ->
                "INSERT INTO public.refunds (id, tenant_id, order_id, payment_transaction_id, connection_id, "
                        + "provider_payment_id, refund_channel, operation_key, amount_paise, currency, status, "
                        + "reason_code, reason, initiated_by, attempts, max_attempts, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderIds.get(loomId)
                        + "', '" + seededPaymentTransactionIds.get(loomId) + "', '"
                        + seededPaymentConnectionIds.get(loomId) + "', 'pay_prb_1', 'GATEWAY', 'ref_prb_"
                        + rowId.toString().substring(0, 8)
                        + "', 11200, 'INR', 'REQUESTED', 'PROBE', 'Probe refund', 'PROBE_TEST', 0, 8, 1, now(), now())";
            case COD_COLLECTIONS ->
                "INSERT INTO public.cod_collections (id, tenant_id, order_id, expected_amount_paise, "
                        + "collected_amount_paise, currency, status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededUnusedCodOrderIds.get(loomId)
                        + "', 11550, NULL, 'INR', 'DUE', 1, now(), now())";
            case REFUND_ITEMS ->
                "INSERT INTO public.refund_items (id, tenant_id, refund_id, order_id, order_item_id, "
                        + "component_type, quantity, amount_paise, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededRefundIds.get(loomId)
                        + "', '" + seededOrderIds.get(loomId) + "', NULL, 'SHIPPING', 0, 500, now())";
            case REFUND_CREDIT_NOTE_LINKS ->
                "INSERT INTO public.refund_credit_note_links (id, tenant_id, refund_id, order_id, "
                        + "original_invoice_id, credit_note_id, operation_key, allocated_subtotal_paise, "
                        + "allocated_discount_paise, allocated_shipping_paise, allocated_shipping_discount_paise, "
                        + "allocated_cod_fee_paise, allocated_taxable_paise, allocated_tax_paise, "
                        + "allocated_total_paise, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededRefundIds.get(loomId)
                        + "', '" + seededOrderIds.get(loomId) + "', '" + seededUnusedInvoiceIds.get(loomId)
                        + "', '" + seededUnusedInvoiceIds.get(loomId) + "', 'synth-cn-"
                        + rowId.toString().substring(0, 8) + "', 500, 0, 0, 0, 0, 500, 0, 500, now())";
            default -> throw new IllegalStateException("Unexpected payment table: " + table);
        };
    }

    private String buildOrderSyntheticSql(TenantRlsTable table, UUID loomId, UUID targetTenantId, UUID rowId) {
        return switch (table) {
            case SEQUENCE_COUNTERS ->
                "INSERT INTO public.sequence_counters (id, tenant_id, series_type, fiscal_series, next_number, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'ORDER', '2027', 1, now(), now())";
            case ORDERS ->
                "INSERT INTO public.orders (id, tenant_id, display_number, customer_id, quote_id, cart_id, "
                        + "payment_method, contact_snapshot, address_snapshot, policy_snapshot, currency, "
                        + "subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise, "
                        + "taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise, "
                        + "status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'ORD-2026-9"
                        + rowId.toString().substring(0, 4).toUpperCase()
                        + "', NULL, NULL, NULL, 'PREPAID', '{\"recipientName\":\"Probe\"}'::jsonb, "
                        + "'{\"postalCode\":\"560001\"}'::jsonb, '{}'::jsonb, 'INR', 10000, 0, 0, 0, 0, "
                        + "10000, 600, 600, 0, 0, 1200, 11200, 'PENDING_PAYMENT', 1, now(), now())";
            case ORDER_ITEMS ->
                "INSERT INTO public.order_items (id, tenant_id, order_id, product_id, variant_id, cart_line_id, "
                        + "product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot, options_snapshot, "
                        + "tax_class, gst_rate_bps, cod_allowed_snapshot, ordered_qty, unit_price_paise, "
                        + "addon_unit_total_paise, configured_unit_price_paise, addon_total_paise, line_subtotal_paise, "
                        + "discount_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, shipping_paise, "
                        + "line_total_paise, has_addons, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderIds.get(loomId)
                        + "', '" + seededProductIds.get(loomId) + "', '" + seededVariantIds.get(loomId)
                        + "', 'probe-line', 'prb', 'PRB', 'Prb', 'DEF', '{}'::jsonb, 'STANDARD', 1200, false, "
                        + "1, 10000, 0, 10000, 0, 10000, 0, 10000, 600, 600, 0, 0, 0, 11200, false, now())";
            case ORDER_ITEM_ADDONS ->
                "INSERT INTO public.order_item_addons (id, tenant_id, order_item_id, addon_code_snapshot, type, "
                        + "label_snapshot, input_value, configuration_hash_snapshot, quantity, price_paise, tax_paise, "
                        + "component_units_per_item, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderItemIds.get(loomId)
                        + "', 'PRB_ADDON', 'TEXT', 'Prb', 'VAL', repeat('4', 64), 1, 0, 0, 0, now())";
            case ORDER_STATUS_HISTORY ->
                "INSERT INTO public.order_status_history (id, tenant_id, order_id, prior_status, new_status, actor, actor_type, reason, occurred_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderIds.get(loomId)
                        + "', NULL, 'PENDING_PAYMENT', 'shopper:probe', 'SHOPPER', 'Probe', now())";
            case CANCELLATION_REQUESTS ->
                "INSERT INTO public.cancellation_requests (id, tenant_id, order_id, requester_type, requester_id, reason, items_snapshot, status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderIds.get(loomId)
                        + "', 'SHOPPER', 'probe', 'Probe cancellation', '[]'::jsonb, 'PENDING_REVIEW', 1, now(), now())";
            case IDEMPOTENCY_RECORDS ->
                "INSERT INTO public.idempotency_records (id, tenant_id, actor_scope, operation, key_hash, request_hash, response_state, expires_at, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'guest:probe', 'checkout.create_order', '"
                        + rowId.toString().replace("-", "").repeat(2)
                        + "', repeat('5', 64), 'IN_PROGRESS', now() + interval '7 days', now(), now())";
            case SHIPMENTS ->
                "INSERT INTO public.shipments (id, tenant_id, order_id, origin_location_id, carrier, state, operation_key, "
                        + "address_snapshot, charge_paise, created_by, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderIds.get(loomId)
                        + "', '" + seededLocationIds.get(loomId) + "', 'MANUAL', 'DRAFT', 'ship-prb-" + rowId
                        + "', '{\"postalCode\":\"560001\"}'::jsonb, 0, 'probe', 1, now(), now())";
            case SHIPMENT_ITEMS ->
                "INSERT INTO public.shipment_items (id, tenant_id, shipment_id, order_id, order_item_id, quantity, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededUnusedShipmentIds.get(loomId)
                        + "', '" + seededOrderIds.get(loomId) + "', '" + seededOrderItemIds.get(loomId)
                        + "', 1, now())";
            case INVOICES ->
                "INSERT INTO public.invoices (id, tenant_id, order_id, shipment_id, type, document_kind, fiscal_series, "
                        + "invoice_number, currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, "
                        + "cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, "
                        + "grand_total_paise, snapshot, issued_by, issued_at, pdf_status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderIds.get(loomId)
                        + "', NULL, 'INVOICE', 'TAX_INVOICE', '2026', 'INV-PRB-"
                        + rowId.toString().substring(0, 8)
                        + "', 'INR', 10000, 0, 0, 0, 0, 10000, 600, 600, 0, 0, 1200, 11200, "
                        + "'{\"probe\":true}'::jsonb, 'probe', now(), 'PENDING', 1, now(), now())";
            case INVOICE_ITEMS ->
                "INSERT INTO public.invoice_items (id, tenant_id, invoice_id, order_id, order_item_id, quantity, "
                        + "sku_snapshot, title_snapshot, hsn_code, tax_class, gst_rate_bps, subtotal_paise, discount_paise, "
                        + "taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, line_total_paise, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededUnusedInvoiceIds.get(loomId)
                        + "', '" + seededOrderIds.get(loomId) + "', '" + seededOrderItemIds.get(loomId)
                        + "', 1, 'PRB', 'Probe Item', '6109', 'STANDARD', 1200, 10000, 0, 10000, 600, 600, 0, 0, 1200, 11200, now())";
            default -> throw new IllegalStateException("Unexpected order table: " + table);
        };
    }

    private String buildShippingSyntheticSql(TenantRlsTable table, UUID loomId, UUID targetTenantId, UUID rowId) {
        return switch (table) {
            case SHIPPING_CONNECTIONS ->
                "INSERT INTO public.shipping_connections (id, tenant_id, connection_ref, provider, mode, "
                        + "external_account_id, pickup_location_name, email_masked, encrypted_credentials, "
                        + "encryption_key_id, credential_version, status, validation_status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'sconn_prb_"
                        + rowId.toString().substring(0, 8) + "', 'SHIPROCKET', 'LIVE', 'acct_prb_1', 'Primary', "
                        + "'al****@probe.in', 'env:v1:kek-v1:prb', 'kek-v1', 1, 'ACTIVE', 'UNVERIFIED', 1, now(), now())";
            case SHIPPING_PROVIDER_OPERATIONS ->
                "INSERT INTO public.shipping_provider_operations (id, tenant_id, shipment_id, connection_id, "
                        + "credential_version, provider, mode, operation_type, local_operation_key, request_hash, "
                        + "state, reconcile_attempts, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededUnusedShipmentIds.get(loomId)
                        + "', '" + seededShippingConnectionIds.get(loomId)
                        + "', 1, 'SHIPROCKET', 'TEST', 'CANCEL_SHIPMENT', 'sr:prb:"
                        + rowId.toString().substring(0, 12) + "', repeat('f', 64), 'FAILED', 0, 1, now(), now())";
            case SHIPPING_WEBHOOK_EVENTS ->
                "INSERT INTO public.shipping_webhook_events (id, tenant_id, connection_id, connection_ref, provider, "
                        + "mode, dedup_key, event_type, payload_hash, encryption_key_id, signature_verified_version, "
                        + "status, conflict_detected, conflict_count, attempts, max_attempts, lease_generation, "
                        + "received_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededShippingConnectionIds.get(loomId)
                        + "', 'sconn_prb_" + rowId.toString().substring(0, 8)
                        + "', 'SHIPROCKET', 'TEST', 'prb-" + rowId.toString().substring(0, 12)
                        + "', 'tracking.shipped', repeat('c', 64), 'kek-v1', 1, 'PROCESSED', false, 0, 1, 8, 0, "
                        + "now(), 1, now(), now())";
            case SHIPPING_TRACKING_EVENTS ->
                "INSERT INTO public.shipping_tracking_events (id, tenant_id, shipment_id, source, mapped_state, "
                        + "occurred_at, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededUnusedShipmentIds.get(loomId)
                        + "', 'WEBHOOK', 'SHIPPED', now(), now())";
            case NOTIFICATION_LOGS -> buildNotificationSyntheticSql(targetTenantId, rowId);
            case OUTBOX_REPLAY_HISTORY -> buildOutboxReplayHistorySyntheticSql(loomId, targetTenantId, rowId);
            case COMMERCE_EVENTS ->
                "INSERT INTO public.commerce_events (id, tenant_id, event_id, dedup_key, event_type, "
                        + "source_event_type, schema_version, source_kind, aggregate_type, aggregate_id, order_id, "
                        + "reference_id, payment_method, is_test, eligible_for_metrics, currency, "
                        + "occurred_at, ingested_at, facts_payload) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + UUID.randomUUID()
                        + "', 'prb-ce-" + rowId + "', 'ORDER_CONFIRMED', 'orders.confirmed.v1', 1, 'DIRECT', "
                        + "'Order', '" + seededOrderIds.get(loomId) + "', '" + seededOrderIds.get(loomId)
                        + "', '" + rowId + "', 'PREPAID', false, true, 'INR', now(), now(), '{}'::jsonb)";
            case DAILY_METRICS ->
                "INSERT INTO public.daily_metrics (id, tenant_id, metric_day, timezone, definition_version, currency, "
                        + "last_aggregated_at, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId
                        + "', DATE '2026-12-16', 'UTC', 1, 'INR', now(), now(), now())";
            case ANALYTICS_BUCKET_WATERMARKS ->
                "INSERT INTO public.analytics_bucket_watermarks (id, tenant_id, metric_day, timezone, dirty_seq, "
                        + "aggregated_seq, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId
                        + "', DATE '2026-12-16', 'UTC', 1, 0, now(), now())";
            case EXPORT_JOBS ->
                "INSERT INTO public.export_jobs (id, tenant_id, requester_id, type, filters, timezone, "
                        + "range_start_date, range_end_date, status, idempotency_key_hash, request_hash, "
                        + "attempt_count, next_attempt_at, artifact_cleanup_status, requested_at, updated_at, version) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededOwnerUserIds.get(loomId)
                        + "', 'SALES', '{}'::jsonb, 'UTC', DATE '2026-12-16', DATE '2026-12-16', 'PENDING', "
                        + "md5('" + rowId + "') || md5('" + rowId + "'), repeat('d', 64), 0, now(), "
                        + "'NOT_APPLICABLE', now(), now(), 1)";
            default -> buildSubscriptionSyntheticSql(table, loomId, targetTenantId, rowId);
        };
    }

    private String buildSubscriptionSyntheticSql(TenantRlsTable table, UUID loomId, UUID targetTenantId, UUID rowId) {
        return switch (table) {
            case SUBSCRIPTIONS ->
                // Use CANCELLED probe row so partial unique index uk_subscriptions_single_effective_per_tenant
                // preserves the tenant's auto-initialized TRIALING subscription from TrialProvisioningInitializer.
                "INSERT INTO public.subscriptions (id, tenant_id, plan_id, state, external_subscription_id, "
                        + "period_start, period_end, trial_end, grace_end, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', "
                        + "'a1000000-0000-0000-0000-000000000001', 'CANCELLED', NULL, "
                        + "now() - interval '30 days', now() - interval '16 days', now() - interval '16 days', NULL, 1, "
                        + "now(), now())";
            case SUBSCRIPTION_TERMS_HISTORY ->
                "INSERT INTO public.subscription_terms_history (id, tenant_id, subscription_id, event_kind, "
                        + "plan_id, plan_code, plan_version, billing_interval, currency, base_amount_paise, "
                        + "pricing_provisional, period_start, period_end, previous_state, new_state, "
                        + "actor_type, actor_id, reason, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', "
                        + "(SELECT id FROM public.subscriptions WHERE tenant_id = '" + loomId + "' LIMIT 1), "
                        + "'TRIAL_STARTED', 'a1000000-0000-0000-0000-000000000001', 'STARTER', 1, 'MONTHLY', 'INR', "
                        + "79900, true, now() - interval '14 days', now(), NULL, 'TRIALING', 'SYSTEM', 'probe', "
                        + "'rls-probe', now())";
            case SUBSCRIPTION_BILLING_OPERATIONS ->
                "INSERT INTO public.subscription_billing_operations (id, tenant_id, subscription_id, operation_key, "
                        + "request_hash, operation_kind, target_plan_id, target_plan_code, target_plan_version, "
                        + "billing_interval, currency, unit_price_paise, pricing_provisional, provider, "
                        + "provider_environment, provider_plan_id, status, initiated_by_user_id, version, "
                        + "created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', NULL, 'rls-op-" + rowId + "', "
                        + "repeat('f', 64), 'INITIATE_SUBSCRIPTION', 'a1000000-0000-0000-0000-000000000002', "
                        + "'GROWTH', 1, 'MONTHLY', 'INR', 149900, true, 'RAZORPAY', 'TEST', 'plan_rls_probe', "
                        + "'REJECTED', '" + seededOwnerUserIds.get(loomId) + "', 1, now(), now())";
            case BILLING_INVOICES ->
                "INSERT INTO public.billing_invoices (id, tenant_id, subscription_id, invoice_number, fiscal_series, "
                        + "external_invoice_id, provider, plan_code, plan_version, billing_interval, period_start, "
                        + "period_end, currency, base_amount_paise, tax_rate_bps, cgst_paise, sgst_paise, igst_paise, "
                        + "tax_paise, total_amount_paise, supply_type, merchant_legal_name, gst_provisional, state, "
                        + "snapshot_json, issued_at, paid_at, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', "
                        + "(SELECT id FROM public.subscriptions WHERE tenant_id = '" + loomId + "' LIMIT 1), "
                        + "'COS-RLS-" + rowId.toString().substring(0, 8) + "', 'FY26-27', 'rls-inv-" + rowId + "', "
                        + "'RAZORPAY', 'STARTER', 1, 'MONTHLY', now() - interval '60 days', now() - interval '30 days', "
                        + "'INR', 79900, 0, 0, 0, 0, 0, 79900, 'UNCONFIGURED_PROVISIONAL', 'RLS Probe', true, 'PAID', "
                        + "'{}'::jsonb, now(), now(), now())";
            case USAGE_COUNTERS ->
                "INSERT INTO public.usage_counters (id, tenant_id, entitlement_key, period, used_value, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId
                        + "', 'max_monthly_orders', '2099-12', 1, now())";
            default -> throw new IllegalStateException("Unexpected subscription table: " + table);
        };
    }

    private String buildReturnSyntheticSql(TenantRlsTable table, UUID loomId, UUID targetTenantId, UUID rowId) {
        return switch (table) {
            case RETURN_REQUESTS ->
                "INSERT INTO public.return_requests (id, tenant_id, order_id, requester_type, requester_id, reason, "
                        + "requested_resolution, status, policy_snapshot, idempotency_reference, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededOrderIds.get(loomId)
                        + "', 'SHOPPER', 'probe', 'DEFECTIVE', 'REFUND', 'REQUESTED', '{\"returnWindowDays\":7}'::jsonb, "
                        + "'ret-prb-" + rowId + "', 1, now(), now())";
            case RETURN_ITEMS ->
                "INSERT INTO public.return_items (id, tenant_id, return_request_id, order_id, order_item_id, shipment_id, "
                        + "requested_qty, approved_qty, received_qty, inspected_qty, restock_qty, quarantine_qty, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededReturnRequestIds.get(loomId)
                        + "', '" + seededOrderIds.get(loomId) + "', '" + seededOrderItemIds.get(loomId)
                        + "', '" + seededShipmentIds.get(loomId) + "', 1, 1, 1, 0, 0, 0, 1, now(), now())";
            case RETURN_RECEIPTS ->
                "INSERT INTO public.return_receipts (id, tenant_id, return_request_id, return_item_id, stock_location_id, "
                        + "quantity, operation_key, received_by, received_at, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededParentReturnRequestIds.get(loomId) + "', '" + seededReturnItemIds.get(loomId)
                        + "', '" + seededLocationIds.get(loomId) + "', 1, 'rcpt-prb-" + rowId
                        + "', 'probe', now(), now())";
            case RETURN_INSPECTIONS ->
                "INSERT INTO public.return_inspections (id, tenant_id, return_request_id, return_item_id, stock_location_id, "
                        + "restock_qty, quarantine_qty, reason, operation_key, inspected_by, inspected_at, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededParentReturnRequestIds.get(loomId) + "', '" + seededReturnItemIds.get(loomId)
                        + "', '" + seededLocationIds.get(loomId) + "', 1, 0, 'Probe', 'insp-prb-" + rowId
                        + "', 'probe', now(), now())";
            case RETURN_EVIDENCE ->
                "INSERT INTO public.return_evidence (id, tenant_id, return_request_id, object_key, sha256, content_type, status, uploaded_by, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededParentReturnRequestIds.get(loomId) + "', 'return-evidence/prb/" + rowId
                        + "', repeat('b', 64), 'image/jpeg', 'APPROVED', 'probe', now())";
            case RETURN_RESOLUTION_OBLIGATIONS ->
                "INSERT INTO public.return_resolution_obligations (id, tenant_id, return_request_id, return_item_id, "
                        + "order_id, order_item_id, requested_resolution, status, operation_key, resolution_snapshot, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededUnusedReturnRequestIds.get(loomId) + "', '" + seededUnusedReturnItemIds.get(loomId)
                        + "', '" + seededOrderIds.get(loomId) + "', '" + seededOrderItemIds.get(loomId)
                        + "', 'REFUND', 'PENDING', 'res-prb-" + rowId
                        + "', '{\"inspectedQuantity\":1}'::jsonb, now(), now())";
            case EXCHANGES ->
                "INSERT INTO public.exchanges (id, tenant_id, return_request_id, return_item_id, "
                        + "return_resolution_obligation_id, original_order_id, original_order_item_id, "
                        + "replacement_order_id, source_variant_id, target_variant_id, quantity, status, "
                        + "operation_key, request_hash, requested_by, requested_at, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededParentReturnRequestIds.get(loomId) + "', '" + seededReturnItemIds.get(loomId)
                        + "', '" + seededReturnObligationIds.get(loomId) + "', '"
                        + seededOrderIds.get(loomId) + "', '" + seededOrderItemIds.get(loomId)
                        + "', NULL, '" + seededVariantIds.get(loomId) + "', '" + seededVariantIds.get(loomId)
                        + "', 1, 'CANCELLED', 'exch-prb-" + rowId + "', repeat('b', 64), 'probe', now(), now(), now())";
            default -> throw new IllegalStateException("Unexpected return table: " + table);
        };
    }

    private String buildCouponSyntheticSql(
            TenantRlsTable table, DualTenantScenario s, UUID targetTenantId, UUID rowId) {
        UUID loomId = s.loomcraft().tenantId();
        return switch (table) {
            case COUPONS ->
                "INSERT INTO public.coupons (id, tenant_id, normalized_code, name, discount_type, discount_amount_paise, currency, valid_from, applies_to_all, verified_customer_required, status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'PRB"
                        + rowId.toString().replace("-", "").substring(0, 8).toUpperCase()
                        + "', 'Probe Coupon', 'FIXED', 1000, 'INR', now(), true, false, 'DRAFT', 1, now(), now())";
            case PROMOTION_RULES ->
                "INSERT INTO public.promotion_rules (id, tenant_id, coupon_id, rule_type, product_id, collection_id, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededCouponIds.get(loomId)
                        + "', 'EXCLUDE_COLLECTION', NULL, '" + seededCollectionIds.get(loomId)
                        + "', now(), now())";
            case COUPON_COUNTERS ->
                "INSERT INTO public.coupon_counters (id, tenant_id, coupon_id, counter_scope, verified_customer_key, reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededCouponIds.get(loomId)
                        + "', 'CUSTOMER', 'CUST:" + rowId + "', 0, 0, 0, 1, now(), now())";
            case COUPON_REDEMPTIONS ->
                "INSERT INTO public.coupon_redemptions (id, tenant_id, coupon_id, customer_id, verified_customer_key, order_id, operation_key, request_hash, coupon_code_snapshot, coupon_version_snapshot, discount_type_snapshot, eligible_basis_paise, discount_amount_paise, currency, state, overage_flag, reserved_at, expires_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededCouponIds.get(loomId)
                        + "', NULL, NULL, NULL, 'probe-cr-" + rowId
                        + "', repeat('d', 64), 'LOOMSEED10', 1, 'FIXED', 50000, 1000, 'INR', 'RESERVED', false, now(), now() + interval '15 minutes', 1, now(), now())";
            default -> throw new IllegalStateException("Unexpected coupon table: " + table);
        };
    }

    private String buildCartSyntheticSql(TenantRlsTable table, UUID loomId, UUID targetTenantId, UUID rowId) {
        return switch (table) {
            case CARTS ->
                "INSERT INTO public.carts (id, tenant_id, customer_id, guest_token_hash, status, expires_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', NULL, '"
                        + rowId.toString().replace("-", "").repeat(2)
                        + "', 'ACTIVE', now() + interval '30 days', 1, now(), now())";
            case CART_ITEMS ->
                "INSERT INTO public.cart_items (id, tenant_id, cart_id, product_id, variant_id, configuration, configuration_hash, quantity, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededCartIds.get(loomId)
                        + "', '" + seededProductIds.get(loomId) + "', '" + seededVariantIds.get(loomId)
                        + "', '[]'::jsonb, '"
                        + rowId.toString().replace("-", "").repeat(2)
                        + "', 1, 1, now(), now())";
            default -> throw new IllegalStateException("Unexpected cart table: " + table);
        };
    }

    private String buildCustomerSyntheticSql(
            TenantRlsTable table, DualTenantScenario s, UUID targetTenantId, UUID rowId) {
        UUID loomId = s.loomcraft().tenantId();
        return switch (table) {
            case CUSTOMERS ->
                "INSERT INTO public.customers (id, tenant_id, shopper_identity_id, normalized_email, display_name, status, marketing_consent, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', NULL, 'probe-"
                        + rowId.toString().substring(0, 8)
                        + "@x.test', 'Probe Customer', 'ACTIVE', false, 1, now(), now())";
            case CUSTOMER_ADDRESSES ->
                "INSERT INTO public.customer_addresses (id, tenant_id, customer_id, recipient_name, phone, line1, city, state_code, postal_code, country, default_flag, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededCustomerIds.get(loomId)
                        + "', 'Probe Addr', '9876543211', 'Line 1', 'Bengaluru', 'KA', '560001', 'IN', false, 1, now(), now())";
            case PRIVACY_REQUESTS ->
                "INSERT INTO public.privacy_requests (id, tenant_id, customer_id, requester_ref_hash, type, status, verification_method, operation_key, request_hash, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededCustomerIds.get(loomId)
                        + "', repeat('a', 64), 'ACCESS', 'VERIFIED', 'AUTHENTICATED_SESSION', 'probe-pr-"
                        + rowId + "', repeat('b', 64), 1, now(), now())";
            default -> throw new IllegalStateException("Unexpected customer table: " + table);
        };
    }

    private String buildCoreSyntheticSql(TenantRlsTable table, DualTenantScenario s, UUID targetTenantId, UUID rowId) {
        return switch (table) {
            case TENANT_SETTINGS ->
                "INSERT INTO public.tenant_settings (id, tenant_id, created_at, updated_at) VALUES ('" + rowId + "', '"
                        + targetTenantId + "', now(), now())";
            case ONBOARDING_STATES ->
                "INSERT INTO public.onboarding_states (id, tenant_id, created_at, updated_at) VALUES ('" + rowId
                        + "', '" + targetTenantId + "', now(), now())";
            case SHOPPER_IDENTITIES ->
                "INSERT INTO public.shopper_identities (id, tenant_id, normalized_email, password_hash, display_name, status, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'probe-" + rowId
                        + "@x.test', '$argon2id$probe', 'Probe', 'ACTIVE', now(), now())";
            case SHOPPER_SESSIONS ->
                "INSERT INTO public.shopper_sessions (id, tenant_id, shopper_identity_id, token_hash, csrf_token_hash, auth_state, last_seen_at, expires_at, absolute_expires_at, rotation_family, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + s.loomcraftShopper().userId()
                        + "', repeat('a', 64), repeat('b', 64), 'AUTHENTICATED', now(), now() + interval '1 hour', now() + interval '2 hour', '"
                        + rowId + "', now(), now())";
            case SHOPPER_VERIFICATION_TOKENS ->
                "INSERT INTO public.shopper_verification_tokens (id, tenant_id, shopper_identity_id, normalized_email, purpose, token_hash, expires_at, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + s.loomcraftShopper().userId()
                        + "', 'tok@x.test', 'VERIFY_EMAIL', repeat('c', 64), now() + interval '1 hour', now())";
            case AUDIT_LOGS ->
                "INSERT INTO public.audit_logs (id, tenant_id, actor_id, actor_type, action, resource, result, safe_diff, occurred_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId
                        + "', 'actor', 'SYSTEM', 'ACT', 'res', 'SUCCESS', '{}'::jsonb, now())";
            case OUTBOX_EVENTS ->
                "INSERT INTO public.outbox_events (id, tenant_id, event_id, aggregate_type, aggregate_id, type, safe_payload, created_at, available_at, state) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + UUID.randomUUID()
                        + "', 'Agg', '1', 'evt', '{}'::jsonb, now(), now(), 'PENDING')";
            case MEMBERSHIPS ->
                "INSERT INTO public.memberships (id, tenant_id, merchant_user_id, system_role, status, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + s.kitroomSupport().userId()
                        + "', 'CATALOG', 'ACTIVE', now(), now())";
            case STAFF_INVITATIONS ->
                "INSERT INTO public.staff_invitations (id, tenant_id, normalized_email, system_role, invited_by, invited_by_membership_id, token_hash, status, expires_at, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'inv-" + rowId
                        + "@x.test', 'CATALOG', '" + s.loomcraftOwner().userId() + "', '"
                        + s.sharedLoomcraftMembershipId()
                        + "', repeat('d', 64), 'PENDING', now() + interval '1 hour', now(), now())";
            case SIZE_GUIDES ->
                "INSERT INTO public.size_guides (id, tenant_id, code, title, unit_default, measurements, active, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'probe-"
                        + rowId.toString().substring(0, 8)
                        + "', 'Probe Guide', 'CM', '{\"columns\":[{\"key\":\"w\",\"label\":\"W\"}],\"rows\":[{\"label\":\"S\",\"values\":{\"w\":10}}]}'::jsonb, true, 1, now(), now())";
            case PRODUCTS ->
                "INSERT INTO public.products (id, tenant_id, title, slug, status, cod_allowed, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'Probe Product', 'probe-"
                        + rowId.toString().substring(0, 8)
                        + "', 'DRAFT', false, 1, now(), now())";
            default -> throw new IllegalStateException("Unexpected core table: " + table);
        };
    }

    private String buildCatalogSyntheticSql(
            TenantRlsTable table, DualTenantScenario s, UUID targetTenantId, UUID rowId) {
        UUID loomId = s.loomcraft().tenantId();
        return switch (table) {
            case ATTRIBUTES ->
                "INSERT INTO public.attributes (id, tenant_id, code, label, type, filterable, variant_axis, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'probe_"
                        + rowId.toString().substring(0, 8) + "', 'Probe Attr', 'SELECT', false, true, 1, now(), now())";
            case ATTRIBUTE_VALUES ->
                "INSERT INTO public.attribute_values (id, tenant_id, attribute_id, code, label, sort_order, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededAttributeIds.get(loomId)
                        + "', 'pv-" + rowId.toString().substring(0, 8) + "', 'Probe Val', 1, 1, now(), now())";
            case PRODUCT_VARIANTS ->
                "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, price_paise, currency, active, weight_g, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededProductIds.get(loomId)
                        + "', 'PSKU-" + rowId.toString().substring(0, 8) + "', 'SIG-" + rowId
                        + "', 1000, 'INR', true, 100, 1, now(), now())";
            case VARIANT_ATTRIBUTE_VALUES ->
                "INSERT INTO public.variant_attribute_values (id, tenant_id, variant_id, attribute_id, attribute_value_id, is_variant_axis, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededVariantIds.get(loomId)
                        + "', '" + seededAttributeIds.get(loomId) + "', '" + seededAttributeValueIds.get(loomId)
                        + "', true, now())";
            case PRODUCT_IMAGES ->
                "INSERT INTO public.product_images (id, tenant_id, product_id, upload_id, quarantine_key, alt_text, sort_order, status, active, expected_content_type, expected_size_bytes, upload_expires_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededProductIds.get(loomId)
                        + "', '" + UUID.randomUUID() + "', 'quarantine/" + targetTenantId + "/" + rowId
                        + "/u1', 'Probe alt', 0, 'UPLOADING', true, 'image/jpeg', 1024, now() + interval '10 minutes', 1, now(), now())";
            case PRODUCT_ATTRIBUTE_VALUES ->
                "INSERT INTO public.product_attribute_values (id, tenant_id, product_id, attribute_id, attribute_value_id, is_variant_axis, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededProductIds.get(loomId)
                        + "', '" + seededDescAttributeIds.get(loomId) + "', '" + seededDescAttributeValueIds.get(loomId)
                        + "', false, now())";
            case CATEGORIES ->
                "INSERT INTO public.categories (id, tenant_id, parent_id, title, slug, sort_order, active, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', NULL, 'Probe Cat', 'probe-cat-"
                        + rowId.toString().substring(0, 8) + "', 1, true, 1, now(), now())";
            case PRODUCT_CATEGORIES ->
                "INSERT INTO public.product_categories (id, tenant_id, product_id, category_id, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededProductIds.get(loomId)
                        + "', '" + seededCategoryIds.get(loomId) + "', now())";
            case COLLECTIONS ->
                "INSERT INTO public.collections (id, tenant_id, title, slug, status, revision, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'Probe Coll', 'probe-coll-"
                        + rowId.toString().substring(0, 8) + "', 'DRAFT', 1, 1, now(), now())";
            case COLLECTION_PRODUCTS ->
                "INSERT INTO public.collection_products (id, tenant_id, collection_id, product_id, position, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededCollectionIds.get(loomId)
                        + "', '" + seededProductIds.get(loomId) + "', 9, now())";
            case ADDON_DEFINITIONS, PRODUCT_ADDONS -> buildAddonSyntheticSql(table, loomId, targetTenantId, rowId);
            default -> throw new IllegalStateException("Unexpected catalog table: " + table);
        };
    }

    private String buildInventorySyntheticSql(TenantRlsTable table, UUID loomId, UUID targetTenantId, UUID rowId) {
        return switch (table) {
            case STOCK_LOCATIONS ->
                "INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, state_code, postal_code, country_code, active, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'probe-"
                        + rowId.toString().substring(0, 8)
                        + "', 'Probe WH', 'Line 1', 'Mumbai', 'MH', '400001', 'IN', false, 1, now(), now())";
            case INVENTORY_ITEMS ->
                "INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, allocated, quarantine, threshold, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededVariantIds.get(loomId)
                        + "', '" + seededLocationIds.get(loomId) + "', 5, 0, 0, 0, 1, 1, now(), now())";
            case STOCK_MOVEMENTS ->
                "INSERT INTO public.stock_movements (id, tenant_id, inventory_id, type, delta_on_hand, delta_reserved, delta_allocated, delta_quarantine, resulting_on_hand, resulting_reserved, resulting_allocated, resulting_quarantine, reference_type, actor_type, actor_id, operation_key, reason, occurred_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededInventoryItemIds.get(loomId)
                        + "', 'RESTOCK', 1, 0, 0, 0, 16, 2, 1, 0, 'PROBE', 'SYSTEM', 'probe', 'probe-" + rowId
                        + "', 'Probe adjustment', now())";
            case INVENTORY_ADJUSTMENTS ->
                "INSERT INTO public.inventory_adjustments (id, tenant_id, inventory_id, movement_id, reason_code, operation_key, request_hash, actor_id, inventory_version_after, threshold_after, low_stock_alert_active, low_stock_alert_triggered, low_stock_event_id, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededInventoryItemIds.get(loomId)
                        + "', '" + seededInventoryMovementIds.get(loomId) + "', 'RESTOCK', 'probe-adj-" + rowId
                        + "', repeat('c', 64), 'probe-actor', 2, 5, false, false, NULL, now())";
            case STOCK_RESERVATION_GROUPS ->
                "INSERT INTO public.stock_reservation_groups (id, tenant_id, operation_key, request_hash, order_id, status, expires_at, resolved_at, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'probe-res-grp-" + rowId
                        + "', repeat('b', 64), NULL, 'ACTIVE', now() + interval '15 minutes', NULL, now(), now())";
            case STOCK_RESERVATIONS ->
                "INSERT INTO public.stock_reservations (id, tenant_id, reservation_id, inventory_id, quantity, status, expires_at, operation_key, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '"
                        + seededReservationGroupIds.get(loomId) + "', '" + seededInventoryItemIds.get(loomId)
                        + "', 1, 'ACTIVE', now() + interval '15 minutes', 'probe-res-" + rowId + "', now(), now())";
            default -> throw new IllegalStateException("Unexpected inventory table: " + table);
        };
    }

    private String buildAddonSyntheticSql(TenantRlsTable table, UUID loomId, UUID targetTenantId, UUID rowId) {
        return switch (table) {
            case ADDON_DEFINITIONS ->
                "INSERT INTO public.addon_definitions (id, tenant_id, code, type, label, price_paise, currency, validation_schema, active, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'probe_"
                        + rowId.toString().substring(0, 8)
                        + "', 'TEXT', 'Probe Addon', 0, 'INR', '{}'::jsonb, true, 1, now(), now())";
            case PRODUCT_ADDONS ->
                "INSERT INTO public.product_addons (id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededProductIds.get(loomId)
                        + "', '" + seededAddonIds.get(loomId) + "', 'TEXT', '{}'::jsonb, 1, now())";
            default -> throw new IllegalStateException("Unexpected add-on table: " + table);
        };
    }

    private String buildStorefrontSyntheticSql(
            TenantRlsTable table, DualTenantScenario s, UUID targetTenantId, UUID rowId) {
        UUID loomId = s.loomcraft().tenantId();
        return switch (table) {
            case THEMES ->
                "INSERT INTO public.themes (id, tenant_id, preset_code, revision, status, settings, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId
                        + "', 'EDITORIAL_DEFAULT', 99, 'DRAFT', '{}'::jsonb, 1, now(), now())";
            case PAGES ->
                "INSERT INTO public.pages (id, tenant_id, slug, revision_id, title, seo, status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', 'probe-pg-"
                        + rowId.toString().substring(0, 8) + "', '" + seededThemeIds.get(loomId)
                        + "', 'Probe Page', '{}'::jsonb, 'DRAFT', 1, now(), now())";
            case PAGE_SECTIONS ->
                "INSERT INTO public.page_sections (id, tenant_id, page_id, type, position, props, schema_version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + targetTenantId + "', '" + seededPageIds.get(loomId)
                        + "', 'FOOTER', 9, '{\"copyright\":\"Probe\"}'::jsonb, 1, now(), now())";
            default -> throw new IllegalStateException("Unexpected storefront table: " + table);
        };
    }

    private void insertCrossTenantCompositeFkViolation(Connection conn, TenantRlsTable table, DualTenantScenario s)
            throws SQLException {
        UUID loomId = s.loomcraft().tenantId();
        UUID kitId = s.kitroom().tenantId();
        UUID rowId = UUID.randomUUID();
        String sql = switch (table) {
            case SHOPPER_SESSIONS,
                    SHOPPER_VERIFICATION_TOKENS,
                    STAFF_INVITATIONS,
                    AUDIT_LOGS,
                    NOTIFICATION_LOGS,
                    OUTBOX_REPLAY_HISTORY,
                    COMMERCE_EVENTS,
                    EXPORT_JOBS -> buildCoreCrossTenantFkSql(table, s, loomId, kitId, rowId);
            case CUSTOMERS, CUSTOMER_ADDRESSES, PRIVACY_REQUESTS ->
                buildCustomerCrossTenantFkSql(table, s, loomId, kitId, rowId);
            case PROMOTION_RULES, COUPON_COUNTERS, COUPON_REDEMPTIONS ->
                buildCouponCrossTenantFkSql(table, loomId, kitId, rowId);
            case CARTS, CART_ITEMS -> buildCartCrossTenantFkSql(table, loomId, kitId, rowId);
            case ORDERS,
                    ORDER_ITEMS,
                    ORDER_ITEM_ADDONS,
                    ORDER_STATUS_HISTORY,
                    CANCELLATION_REQUESTS,
                    SHIPMENTS,
                    SHIPMENT_ITEMS,
                    INVOICES,
                    INVOICE_ITEMS -> buildOrderCrossTenantFkSql(table, loomId, kitId, rowId);
            case SHIPPING_PROVIDER_OPERATIONS, SHIPPING_WEBHOOK_EVENTS, SHIPPING_TRACKING_EVENTS ->
                buildShippingCrossTenantFkSql(table, loomId, kitId, rowId);
            case RETURN_REQUESTS,
                    RETURN_ITEMS,
                    RETURN_RECEIPTS,
                    RETURN_INSPECTIONS,
                    RETURN_EVIDENCE,
                    RETURN_RESOLUTION_OBLIGATIONS,
                    EXCHANGES -> buildReturnCrossTenantFkSql(table, loomId, kitId, rowId);
            case PAYMENT_ATTEMPTS,
                    WEBHOOK_EVENTS,
                    PAYMENT_TRANSACTIONS,
                    REFUNDS,
                    REFUND_ITEMS,
                    REFUND_CREDIT_NOTE_LINKS,
                    COD_COLLECTIONS -> buildPaymentCrossTenantFkSql(table, loomId, kitId, rowId);
            default -> buildCatalogAndStorefrontCrossTenantFkSql(table, loomId, kitId, rowId);
        };
        execSql(conn, sql);
    }

    private String buildPaymentCrossTenantFkSql(TenantRlsTable table, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case PAYMENT_ATTEMPTS ->
                "INSERT INTO public.payment_attempts (id, tenant_id, order_id, connection_id, connection_ref, "
                        + "credential_version, provider, mode, expected_external_account_id, attempt_number, "
                        + "local_operation_key, request_hash, state, outcome_uncertainty, expected_amount_paise, "
                        + "currency, expires_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderIds.get(kitId)
                        + "', '" + seededPaymentConnectionIds.get(loomId) + "', 'pconn_fk', 1, "
                        + "'RAZORPAY', 'TEST', 'acc_fk_001', 3, 'rcp_fk_"
                        + rowId.toString().replace("-", "").substring(0, 16)
                        + "', repeat('c', 64), 'FAILED', 'NONE', 11200, 'INR', now() + interval '15 minutes', 1, now(), now())";
            case WEBHOOK_EVENTS ->
                "INSERT INTO public.webhook_events (id, tenant_id, connection_id, connection_ref, provider, mode, "
                        + "external_account_id, provider_event_id, event_type, provider_order_id, provider_payment_id, "
                        + "payload_hash, encrypted_payload, encryption_key_id, signature_verified_version, status, "
                        + "conflict_detected, conflict_count, attempts, max_attempts, received_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededPaymentConnectionIds.get(kitId)
                        + "', 'pconn_fk', 'RAZORPAY', 'TEST', 'acc_fk_001', 'evt_fk_"
                        + rowId.toString().substring(0, 8)
                        + "', 'payment.captured', 'order_fk_1', 'pay_fk_1', repeat('e', 64), 'env:v1:kek-v1:fk', "
                        + "'kek-v1', 1, 'RECEIVED', false, 0, 0, 8, now(), 1, now(), now())";
            case PAYMENT_TRANSACTIONS ->
                "INSERT INTO public.payment_transactions (id, tenant_id, order_id, attempt_id, connection_id, "
                        + "expected_external_account_id, mode, provider, provider_order_id, provider_payment_id, type, "
                        + "amount_paise, currency, provider_state, signature_verified, authoritative_source, "
                        + "commercial_status, occurred_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderIds.get(kitId)
                        + "', '" + seededPaymentAttemptIds.get(loomId) + "', '" + seededPaymentConnectionIds.get(loomId)
                        + "', 'acc_fk_001', 'TEST', 'RAZORPAY', 'order_fk_1', 'pay_fk_"
                        + rowId.toString().substring(0, 8)
                        + "', 'CAPTURE', 11200, 'INR', 'captured', true, 'WEBHOOK', 'REFUND_REQUIRED', now(), 1, now(), now())";
            case REFUNDS ->
                "INSERT INTO public.refunds (id, tenant_id, order_id, payment_transaction_id, connection_id, "
                        + "provider_payment_id, refund_channel, operation_key, amount_paise, currency, status, "
                        + "reason_code, reason, initiated_by, attempts, max_attempts, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderIds.get(kitId)
                        + "', '" + seededPaymentTransactionIds.get(loomId) + "', '"
                        + seededPaymentConnectionIds.get(loomId) + "', 'pay_fk_1', 'GATEWAY', 'ref_fk_"
                        + rowId.toString().substring(0, 8)
                        + "', 11200, 'INR', 'REQUESTED', 'FK_PROBE', 'Cross-tenant FK', 'PROBE_TEST', 0, 8, 1, now(), now())";
            case COD_COLLECTIONS ->
                "INSERT INTO public.cod_collections (id, tenant_id, order_id, expected_amount_paise, "
                        + "collected_amount_paise, currency, status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCodOrderIds.get(kitId)
                        + "', 11550, NULL, 'INR', 'DUE', 1, now(), now())";
            case REFUND_ITEMS ->
                "INSERT INTO public.refund_items (id, tenant_id, refund_id, order_id, order_item_id, "
                        + "component_type, quantity, amount_paise, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededRefundIds.get(kitId)
                        + "', '" + seededOrderIds.get(kitId) + "', NULL, 'SHIPPING', 0, 500, now())";
            case REFUND_CREDIT_NOTE_LINKS ->
                "INSERT INTO public.refund_credit_note_links (id, tenant_id, refund_id, order_id, "
                        + "original_invoice_id, credit_note_id, operation_key, allocated_subtotal_paise, "
                        + "allocated_discount_paise, allocated_shipping_paise, allocated_shipping_discount_paise, "
                        + "allocated_cod_fee_paise, allocated_taxable_paise, allocated_tax_paise, "
                        + "allocated_total_paise, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededRefundIds.get(kitId)
                        + "', '" + seededOrderIds.get(kitId) + "', '" + seededUnusedInvoiceIds.get(kitId)
                        + "', '" + seededUnusedInvoiceIds.get(kitId) + "', 'fk-cn-"
                        + rowId.toString().substring(0, 8) + "', 500, 0, 0, 0, 0, 500, 0, 500, now())";
            default -> throw new IllegalStateException("Unexpected payment FK table: " + table);
        };
    }

    private String buildOrderCrossTenantFkSql(TenantRlsTable table, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case ORDERS ->
                "INSERT INTO public.orders (id, tenant_id, display_number, customer_id, quote_id, cart_id, "
                        + "payment_method, contact_snapshot, address_snapshot, policy_snapshot, currency, "
                        + "subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise, "
                        + "taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise, "
                        + "status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', 'ORD-2026-88888', '"
                        + seededCustomerIds.get(kitId)
                        + "', NULL, NULL, 'PREPAID', '{\"recipientName\":\"FK\"}'::jsonb, "
                        + "'{\"postalCode\":\"560001\"}'::jsonb, '{}'::jsonb, 'INR', 10000, 0, 0, 0, 0, "
                        + "10000, 600, 600, 0, 0, 1200, 11200, 'PENDING_PAYMENT', 1, now(), now())";
            case ORDER_ITEMS ->
                "INSERT INTO public.order_items (id, tenant_id, order_id, product_id, variant_id, cart_line_id, "
                        + "product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot, options_snapshot, "
                        + "tax_class, gst_rate_bps, cod_allowed_snapshot, ordered_qty, unit_price_paise, "
                        + "addon_unit_total_paise, configured_unit_price_paise, addon_total_paise, line_subtotal_paise, "
                        + "discount_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, shipping_paise, "
                        + "line_total_paise, has_addons, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderIds.get(kitId)
                        + "', '" + seededProductIds.get(loomId) + "', '" + seededVariantIds.get(loomId)
                        + "', 'fk-line', 'fk', 'FK', 'Fk', 'DEF', '{}'::jsonb, 'STANDARD', 1200, false, "
                        + "1, 10000, 0, 10000, 0, 10000, 0, 10000, 600, 600, 0, 0, 0, 11200, false, now())";
            case ORDER_ITEM_ADDONS ->
                "INSERT INTO public.order_item_addons (id, tenant_id, order_item_id, addon_code_snapshot, type, "
                        + "label_snapshot, input_value, configuration_hash_snapshot, quantity, price_paise, tax_paise, "
                        + "component_units_per_item, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderItemIds.get(kitId)
                        + "', 'FK_ADDON', 'TEXT', 'Fk', 'VAL', repeat('6', 64), 1, 0, 0, 0, now())";
            case ORDER_STATUS_HISTORY ->
                "INSERT INTO public.order_status_history (id, tenant_id, order_id, prior_status, new_status, actor, actor_type, reason, occurred_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderIds.get(kitId)
                        + "', NULL, 'PENDING_PAYMENT', 'shopper:fk', 'SHOPPER', 'FK', now())";
            case CANCELLATION_REQUESTS ->
                "INSERT INTO public.cancellation_requests (id, tenant_id, order_id, requester_type, requester_id, reason, items_snapshot, status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderIds.get(kitId)
                        + "', 'SHOPPER', 'probe', 'Cross-tenant cancellation', '[]'::jsonb, 'PENDING_REVIEW', 1, now(), now())";
            case SHIPMENTS ->
                "INSERT INTO public.shipments (id, tenant_id, order_id, origin_location_id, carrier, state, operation_key, "
                        + "address_snapshot, charge_paise, created_by, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderIds.get(kitId)
                        + "', '" + seededLocationIds.get(loomId) + "', 'MANUAL', 'DRAFT', 'ship-fk-" + rowId
                        + "', '{\"postalCode\":\"560001\"}'::jsonb, 0, 'fk', 1, now(), now())";
            case SHIPMENT_ITEMS ->
                "INSERT INTO public.shipment_items (id, tenant_id, shipment_id, order_id, order_item_id, quantity, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededShipmentIds.get(kitId)
                        + "', '" + seededOrderIds.get(kitId) + "', '" + seededOrderItemIds.get(kitId)
                        + "', 1, now())";
            case INVOICES ->
                "INSERT INTO public.invoices (id, tenant_id, order_id, shipment_id, type, document_kind, fiscal_series, "
                        + "invoice_number, currency, subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, "
                        + "cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, "
                        + "grand_total_paise, snapshot, issued_by, issued_at, pdf_status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderIds.get(kitId)
                        + "', NULL, 'INVOICE', 'TAX_INVOICE', '2026', 'INV-FK-"
                        + rowId.toString().substring(0, 8)
                        + "', 'INR', 10000, 0, 0, 0, 0, 10000, 600, 600, 0, 0, 1200, 11200, "
                        + "'{\"fk\":true}'::jsonb, 'fk', now(), 'PENDING', 1, now(), now())";
            case INVOICE_ITEMS ->
                "INSERT INTO public.invoice_items (id, tenant_id, invoice_id, order_id, order_item_id, quantity, "
                        + "sku_snapshot, title_snapshot, hsn_code, tax_class, gst_rate_bps, subtotal_paise, discount_paise, "
                        + "taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, line_total_paise, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededInvoiceIds.get(kitId)
                        + "', '" + seededOrderIds.get(kitId) + "', '" + seededOrderItemIds.get(kitId)
                        + "', 1, 'FK', 'FK Item', '6109', 'STANDARD', 1200, 10000, 0, 10000, 600, 600, 0, 0, 1200, 11200, now())";
            default -> throw new IllegalStateException("Unexpected order FK table: " + table);
        };
    }

    private String buildShippingCrossTenantFkSql(TenantRlsTable table, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case SHIPPING_PROVIDER_OPERATIONS ->
                "INSERT INTO public.shipping_provider_operations (id, tenant_id, shipment_id, connection_id, "
                        + "credential_version, provider, mode, operation_type, local_operation_key, request_hash, "
                        + "state, reconcile_attempts, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededShipmentIds.get(kitId)
                        + "', '" + seededShippingConnectionIds.get(kitId)
                        + "', 1, 'SHIPROCKET', 'TEST', 'CANCEL_SHIPMENT', 'sr:fk:"
                        + rowId.toString().substring(0, 12) + "', repeat('a', 64), 'FAILED', 0, 1, now(), now())";
            case SHIPPING_WEBHOOK_EVENTS ->
                "INSERT INTO public.shipping_webhook_events (id, tenant_id, connection_id, connection_ref, provider, "
                        + "mode, dedup_key, event_type, payload_hash, encryption_key_id, signature_verified_version, "
                        + "status, conflict_detected, conflict_count, attempts, max_attempts, lease_generation, "
                        + "received_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededShippingConnectionIds.get(kitId)
                        + "', 'sconn_fk_" + rowId.toString().substring(0, 8)
                        + "', 'SHIPROCKET', 'TEST', 'fk-" + rowId.toString().substring(0, 12)
                        + "', 'tracking.shipped', repeat('d', 64), 'kek-v1', 1, 'PROCESSED', false, 0, 1, 8, 0, "
                        + "now(), 1, now(), now())";
            case SHIPPING_TRACKING_EVENTS ->
                "INSERT INTO public.shipping_tracking_events (id, tenant_id, shipment_id, source, mapped_state, "
                        + "occurred_at, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededShipmentIds.get(kitId)
                        + "', 'WEBHOOK', 'SHIPPED', now(), now())";
            default -> throw new IllegalStateException("Unexpected shipping FK table: " + table);
        };
    }

    private String buildReturnCrossTenantFkSql(TenantRlsTable table, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case RETURN_REQUESTS ->
                "INSERT INTO public.return_requests (id, tenant_id, order_id, requester_type, requester_id, reason, "
                        + "requested_resolution, status, policy_snapshot, idempotency_reference, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOrderIds.get(kitId)
                        + "', 'SHOPPER', 'fk', 'DEFECTIVE', 'REFUND', 'REQUESTED', '{\"returnWindowDays\":7}'::jsonb, "
                        + "'ret-fk-" + rowId + "', 1, now(), now())";
            case RETURN_ITEMS ->
                "INSERT INTO public.return_items (id, tenant_id, return_request_id, order_id, order_item_id, shipment_id, "
                        + "requested_qty, approved_qty, received_qty, inspected_qty, restock_qty, quarantine_qty, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededReturnRequestIds.get(kitId)
                        + "', '" + seededOrderIds.get(kitId) + "', '" + seededOrderItemIds.get(kitId)
                        + "', '" + seededShipmentIds.get(kitId) + "', 1, 1, 1, 0, 0, 0, 1, now(), now())";
            case RETURN_RECEIPTS ->
                "INSERT INTO public.return_receipts (id, tenant_id, return_request_id, return_item_id, stock_location_id, "
                        + "quantity, operation_key, received_by, received_at, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededParentReturnRequestIds.get(kitId)
                        + "', '" + seededReturnItemIds.get(kitId) + "', '" + seededLocationIds.get(loomId)
                        + "', 1, 'rcpt-fk-" + rowId + "', 'fk', now(), now())";
            case RETURN_INSPECTIONS ->
                "INSERT INTO public.return_inspections (id, tenant_id, return_request_id, return_item_id, stock_location_id, "
                        + "restock_qty, quarantine_qty, reason, operation_key, inspected_by, inspected_at, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededParentReturnRequestIds.get(kitId)
                        + "', '" + seededReturnItemIds.get(kitId) + "', '" + seededLocationIds.get(loomId)
                        + "', 1, 0, 'FK', 'insp-fk-" + rowId + "', 'fk', now(), now())";
            case RETURN_EVIDENCE ->
                "INSERT INTO public.return_evidence (id, tenant_id, return_request_id, object_key, sha256, content_type, status, uploaded_by, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededParentReturnRequestIds.get(kitId)
                        + "', 'return-evidence/fk/" + rowId
                        + "', repeat('c', 64), 'image/jpeg', 'APPROVED', 'fk', now())";
            case RETURN_RESOLUTION_OBLIGATIONS ->
                "INSERT INTO public.return_resolution_obligations (id, tenant_id, return_request_id, return_item_id, "
                        + "order_id, order_item_id, requested_resolution, status, operation_key, resolution_snapshot, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededUnusedReturnRequestIds.get(kitId)
                        + "', '" + seededUnusedReturnItemIds.get(kitId) + "', '" + seededOrderIds.get(kitId)
                        + "', '" + seededOrderItemIds.get(kitId) + "', 'REFUND', 'PENDING', 'res-fk-" + rowId
                        + "', '{\"inspectedQuantity\":1}'::jsonb, now(), now())";
            case EXCHANGES ->
                "INSERT INTO public.exchanges (id, tenant_id, return_request_id, return_item_id, "
                        + "return_resolution_obligation_id, original_order_id, original_order_item_id, "
                        + "replacement_order_id, source_variant_id, target_variant_id, quantity, status, "
                        + "operation_key, request_hash, requested_by, requested_at, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '"
                        + seededParentReturnRequestIds.get(kitId) + "', '" + seededReturnItemIds.get(kitId)
                        + "', '" + seededReturnObligationIds.get(kitId) + "', '"
                        + seededOrderIds.get(kitId) + "', '" + seededOrderItemIds.get(kitId)
                        + "', NULL, '" + seededVariantIds.get(kitId) + "', '" + seededVariantIds.get(kitId)
                        + "', 1, 'CANCELLED', 'exch-fk-" + rowId + "', repeat('c', 64), 'fk', now(), now(), now())";
            default -> throw new IllegalStateException("Unexpected return FK table: " + table);
        };
    }

    private String buildCouponCrossTenantFkSql(TenantRlsTable table, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case PROMOTION_RULES ->
                "INSERT INTO public.promotion_rules (id, tenant_id, coupon_id, rule_type, product_id, collection_id, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCouponIds.get(kitId)
                        + "', 'INCLUDE_PRODUCT', '" + seededProductIds.get(loomId)
                        + "', NULL, now(), now())";
            case COUPON_COUNTERS ->
                "INSERT INTO public.coupon_counters (id, tenant_id, coupon_id, counter_scope, verified_customer_key, reserved_count, redeemed_count, overage_redeemed_count, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCouponIds.get(kitId)
                        + "', 'CUSTOMER', 'CUST:" + rowId + "', 0, 0, 0, 1, now(), now())";
            case COUPON_REDEMPTIONS ->
                "INSERT INTO public.coupon_redemptions (id, tenant_id, coupon_id, customer_id, verified_customer_key, order_id, operation_key, request_hash, coupon_code_snapshot, coupon_version_snapshot, discount_type_snapshot, eligible_basis_paise, discount_amount_paise, currency, state, overage_flag, reserved_at, expires_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCouponIds.get(kitId)
                        + "', NULL, NULL, NULL, 'fk-cr-" + rowId
                        + "', repeat('e', 64), 'KITSEED10', 1, 'FIXED', 50000, 1000, 'INR', 'RESERVED', false, now(), now() + interval '15 minutes', 1, now(), now())";
            default -> throw new IllegalStateException("Unexpected coupon FK table: " + table);
        };
    }

    private String buildCartCrossTenantFkSql(TenantRlsTable table, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case CARTS ->
                "INSERT INTO public.carts (id, tenant_id, customer_id, guest_token_hash, status, expires_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCustomerIds.get(kitId)
                        + "', NULL, 'ACTIVE', now() + interval '30 days', 1, now(), now())";
            case CART_ITEMS ->
                "INSERT INTO public.cart_items (id, tenant_id, cart_id, product_id, variant_id, configuration, configuration_hash, quantity, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCartIds.get(kitId)
                        + "', '" + seededProductIds.get(loomId) + "', '" + seededVariantIds.get(loomId)
                        + "', '[]'::jsonb, repeat('f', 64), 1, 1, now(), now())";
            default -> throw new IllegalStateException("Unexpected cart FK table: " + table);
        };
    }

    private String buildCustomerCrossTenantFkSql(
            TenantRlsTable table, DualTenantScenario s, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case CUSTOMERS ->
                "INSERT INTO public.customers (id, tenant_id, shopper_identity_id, normalized_email, display_name, status, marketing_consent, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '"
                        + s.kitroomShopper().userId()
                        + "', 'fk-" + rowId.toString().substring(0, 8)
                        + "@x.test', 'FK Customer', 'ACTIVE', false, 1, now(), now())";
            case CUSTOMER_ADDRESSES ->
                "INSERT INTO public.customer_addresses (id, tenant_id, customer_id, recipient_name, phone, line1, city, state_code, postal_code, country, default_flag, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCustomerIds.get(kitId)
                        + "', 'FK Addr', '9876543211', 'Line 1', 'Bengaluru', 'KA', '560001', 'IN', false, 1, now(), now())";
            case PRIVACY_REQUESTS ->
                "INSERT INTO public.privacy_requests (id, tenant_id, customer_id, requester_ref_hash, type, status, verification_method, operation_key, request_hash, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCustomerIds.get(kitId)
                        + "', repeat('a', 64), 'DELETE', 'VERIFIED', 'AUTHENTICATED_SESSION', 'fk-pr-"
                        + rowId + "', repeat('b', 64), 1, now(), now())";
            default -> throw new IllegalStateException("Unexpected customer FK table: " + table);
        };
    }

    private String buildCoreCrossTenantFkSql(
            TenantRlsTable table, DualTenantScenario s, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case SHOPPER_SESSIONS ->
                "INSERT INTO public.shopper_sessions (id, tenant_id, shopper_identity_id, token_hash, csrf_token_hash, auth_state, last_seen_at, expires_at, absolute_expires_at, rotation_family, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '"
                        + s.kitroomShopper().userId()
                        + "', repeat('e', 64), repeat('f', 64), 'AUTHENTICATED', now(), now() + interval '1 hour', now() + interval '2 hour', '"
                        + rowId + "', now(), now())";
            case SHOPPER_VERIFICATION_TOKENS ->
                "INSERT INTO public.shopper_verification_tokens (id, tenant_id, shopper_identity_id, normalized_email, purpose, token_hash, expires_at, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '"
                        + s.kitroomShopper().userId()
                        + "', 'fk@x.test', 'VERIFY_EMAIL', repeat('1', 64), now() + interval '1 hour', now())";
            case STAFF_INVITATIONS ->
                "INSERT INTO public.staff_invitations (id, tenant_id, normalized_email, system_role, invited_by, invited_by_membership_id, token_hash, status, expires_at, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', 'fk-" + rowId + "@x.test', 'CATALOG', '"
                        + s.kitroomOwner().userId() + "', '" + s.sharedKitroomMembershipId()
                        + "', repeat('2', 64), 'PENDING', now() + interval '1 hour', now(), now())";
            case AUDIT_LOGS ->
                "INSERT INTO public.audit_logs (id, tenant_id, actor_id, actor_type, support_grant_id, action, resource, result, safe_diff, occurred_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '"
                        + s.platformRequester().userId()
                        + "', 'PLATFORM_USER', '" + s.kitroomGrantId()
                        + "', 'CROSS_GRANT_FK', 'res', 'DENIED', '{}'::jsonb, now())";
            case NOTIFICATION_LOGS ->
                "INSERT INTO public.notification_logs (id, tenant_id, event_id, source_outbox_id, event_type, "
                        + "schema_version, channel, template_key, template_version, dedup_key, recipient_ref, status, "
                        + "attempt_count, max_attempts, outcome_certainty, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + UUID.randomUUID() + "', '"
                        + seededOutboxIds.get(kitId) + "', 'orders.confirmed.v1', 1, 'EMAIL', 'order.confirmed', 1, "
                        + "'fk-" + rowId + "', 'email-hmac:fk', 'PENDING', 0, 5, 'NONE', now(), now())";
            case OUTBOX_REPLAY_HISTORY ->
                "INSERT INTO public.outbox_replay_history (id, tenant_id, outbox_event_id, notification_log_id, "
                        + "target_consumer, actor_id, reason, prior_state, prior_attempts, scheduled_state, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededOutboxIds.get(kitId)
                        + "', NULL, 'NOTIFICATION', 'fk-actor', 'cross-tenant fk test', 'DEAD_LETTER', 5, 'PENDING', now())";
            case COMMERCE_EVENTS ->
                "INSERT INTO public.commerce_events (id, tenant_id, event_id, dedup_key, event_type, "
                        + "source_event_type, schema_version, source_kind, aggregate_type, aggregate_id, order_id, "
                        + "reference_id, payment_method, is_test, eligible_for_metrics, currency, "
                        + "occurred_at, ingested_at, facts_payload) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + UUID.randomUUID()
                        + "', 'fk-ce-" + rowId + "', 'ORDER_CONFIRMED', 'orders.confirmed.v1', 1, 'DIRECT', "
                        + "'Order', '" + seededOrderIds.get(kitId) + "', '" + seededOrderIds.get(kitId)
                        + "', '" + rowId + "', 'PREPAID', false, true, 'INR', now(), now(), '{}'::jsonb)";
            case EXPORT_JOBS ->
                "INSERT INTO public.export_jobs (id, tenant_id, requester_id, type, filters, timezone, "
                        + "range_start_date, range_end_date, status, idempotency_key_hash, request_hash, "
                        + "attempt_count, next_attempt_at, artifact_cleanup_status, requested_at, updated_at, version) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '"
                        + s.kitroomOwner().userId()
                        + "', 'SALES', '{}'::jsonb, 'UTC', DATE '2026-12-16', DATE '2026-12-16', 'PENDING', "
                        + "md5('fk-" + rowId + "') || md5('fk-" + rowId + "'), repeat('e', 64), 0, now(), "
                        + "'NOT_APPLICABLE', now(), now(), 1)";
            default -> throw new IllegalStateException("Unexpected core FK table: " + table);
        };
    }

    private String buildCatalogAndStorefrontCrossTenantFkSql(
            TenantRlsTable table, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case PRODUCTS ->
                "INSERT INTO public.products (id, tenant_id, title, slug, status, cod_allowed, size_guide_id, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', 'Cross SG FK', 'cross-sg-"
                        + rowId.toString().substring(0, 8) + "', 'DRAFT', false, '"
                        + seededSizeGuideIds.get(kitId) + "', 1, now(), now())";
            case ATTRIBUTE_VALUES ->
                "INSERT INTO public.attribute_values (id, tenant_id, attribute_id, code, label, sort_order, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededAttributeIds.get(kitId)
                        + "', 'fk-val', 'FK Val', 1, 1, now(), now())";
            case PRODUCT_VARIANTS ->
                "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, price_paise, currency, active, weight_g, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededProductIds.get(kitId)
                        + "', 'FK-SKU-" + rowId.toString().substring(0, 8)
                        + "', 'DEFAULT', 1000, 'INR', true, 100, 1, now(), now())";
            case VARIANT_ATTRIBUTE_VALUES ->
                "INSERT INTO public.variant_attribute_values (id, tenant_id, variant_id, attribute_id, attribute_value_id, is_variant_axis, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededVariantIds.get(loomId)
                        + "', '" + seededAttributeIds.get(kitId) + "', '" + seededAttributeValueIds.get(kitId)
                        + "', true, now())";
            case PRODUCT_IMAGES ->
                "INSERT INTO public.product_images (id, tenant_id, product_id, upload_id, quarantine_key, alt_text, sort_order, status, active, expected_content_type, expected_size_bytes, upload_expires_at, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededProductIds.get(kitId)
                        + "', '" + UUID.randomUUID() + "', 'quarantine/" + loomId + "/" + rowId
                        + "/u1', 'FK alt', 0, 'UPLOADING', true, 'image/jpeg', 1024, now() + interval '10 minutes', 1, now(), now())";
            case PRODUCT_ATTRIBUTE_VALUES ->
                "INSERT INTO public.product_attribute_values (id, tenant_id, product_id, attribute_id, attribute_value_id, is_variant_axis, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededProductIds.get(loomId)
                        + "', '" + seededDescAttributeIds.get(kitId) + "', '" + seededDescAttributeValueIds.get(kitId)
                        + "', false, now())";
            case CATEGORIES ->
                "INSERT INTO public.categories (id, tenant_id, parent_id, title, slug, sort_order, active, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCategoryIds.get(kitId)
                        + "', 'Cross Cat FK', 'cross-cat-" + rowId.toString().substring(0, 8)
                        + "', 1, true, 1, now(), now())";
            case PRODUCT_CATEGORIES ->
                "INSERT INTO public.product_categories (id, tenant_id, product_id, category_id, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededProductIds.get(loomId)
                        + "', '" + seededCategoryIds.get(kitId) + "', now())";
            case COLLECTION_PRODUCTS ->
                "INSERT INTO public.collection_products (id, tenant_id, collection_id, product_id, position, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededCollectionIds.get(kitId)
                        + "', '" + seededProductIds.get(loomId) + "', 2, now())";
            case ADDON_DEFINITIONS,
                    PRODUCT_ADDONS,
                    INVENTORY_ITEMS,
                    STOCK_MOVEMENTS,
                    INVENTORY_ADJUSTMENTS,
                    STOCK_RESERVATIONS,
                    PAGES,
                    PAGE_SECTIONS -> buildAddonAndStorefrontCrossTenantFkSql(table, loomId, kitId, rowId);
            default -> throw new IllegalStateException("Unexpected table: " + table);
        };
    }

    private String buildAddonAndStorefrontCrossTenantFkSql(TenantRlsTable table, UUID loomId, UUID kitId, UUID rowId) {
        return switch (table) {
            case ADDON_DEFINITIONS ->
                "INSERT INTO public.addon_definitions (id, tenant_id, code, type, label, price_paise, currency, validation_schema, component_variant_id, active, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', 'fk_comp_"
                        + rowId.toString().substring(0, 8)
                        + "', 'OPTION_COMPONENT', 'Cross Comp', 1000, 'INR', '{}'::jsonb, '"
                        + seededVariantIds.get(kitId) + "', true, 1, now(), now())";
            case PRODUCT_ADDONS ->
                "INSERT INTO public.product_addons (id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededProductIds.get(loomId)
                        + "', '" + seededAddonIds.get(kitId) + "', 'TEXT', '{}'::jsonb, 2, now())";
            case INVENTORY_ITEMS ->
                "INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, allocated, quarantine, threshold, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededVariantIds.get(kitId)
                        + "', '" + seededLocationIds.get(loomId) + "', 5, 0, 0, 0, 1, 1, now(), now())";
            case STOCK_MOVEMENTS ->
                "INSERT INTO public.stock_movements (id, tenant_id, inventory_id, type, delta_on_hand, delta_reserved, delta_allocated, delta_quarantine, resulting_on_hand, resulting_reserved, resulting_allocated, resulting_quarantine, reference_type, actor_type, actor_id, operation_key, reason, occurred_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededInventoryItemIds.get(kitId)
                        + "', 'RESTOCK', 1, 0, 0, 0, 16, 2, 1, 0, 'FK_PROBE', 'SYSTEM', 'fk-probe', 'fk-" + rowId
                        + "', 'Cross-tenant FK probe', now())";
            case INVENTORY_ADJUSTMENTS ->
                "INSERT INTO public.inventory_adjustments (id, tenant_id, inventory_id, movement_id, reason_code, operation_key, request_hash, actor_id, inventory_version_after, threshold_after, low_stock_alert_active, low_stock_alert_triggered, low_stock_event_id, created_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededInventoryItemIds.get(kitId)
                        + "', '" + seededInventoryMovementIds.get(kitId) + "', 'RESTOCK', 'fk-adj-" + rowId
                        + "', repeat('d', 64), 'fk-probe', 2, 5, false, false, NULL, now())";
            case STOCK_RESERVATIONS ->
                "INSERT INTO public.stock_reservations (id, tenant_id, reservation_id, inventory_id, quantity, status, expires_at, operation_key, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '"
                        + seededReservationGroupIds.get(kitId) + "', '" + seededInventoryItemIds.get(loomId)
                        + "', 1, 'ACTIVE', now() + interval '15 minutes', 'fk-res-" + rowId + "', now(), now())";
            case PAGES ->
                "INSERT INTO public.pages (id, tenant_id, slug, revision_id, title, seo, status, version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', 'cross-pg-"
                        + rowId.toString().substring(0, 8) + "', '" + seededThemeIds.get(kitId)
                        + "', 'Cross Page FK', '{}'::jsonb, 'DRAFT', 1, now(), now())";
            case PAGE_SECTIONS ->
                "INSERT INTO public.page_sections (id, tenant_id, page_id, type, position, props, schema_version, created_at, updated_at) "
                        + "VALUES ('" + rowId + "', '" + loomId + "', '" + seededPageIds.get(kitId)
                        + "', 'FOOTER', 2, '{\"copyright\":\"Cross\"}'::jsonb, 1, now(), now())";
            default -> throw new IllegalStateException("Unexpected add-on FK table: " + table);
        };
    }

    private void verifyUpdateAndReassignmentIsolation(Connection conn, TenantRlsTable table, UUID kitId, UUID loomId)
            throws SQLException {
        if (!table.runtimeUpdateAllowed) {
            assertSqlThrowsUnderSavepoint(
                    conn, () -> execSql(conn, "UPDATE public." + table.tableName + " SET id = id"));
            return;
        }
        try (PreparedStatement ps =
                conn.prepareStatement("UPDATE public." + table.tableName + " SET id = id WHERE tenant_id = ?")) {
            ps.setObject(1, loomId);
            assertThat(ps.executeUpdate()).isZero();
        }
        assertSqlThrowsUnderSavepoint(conn, () -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE public." + table.tableName + " SET tenant_id = ? WHERE tenant_id = ?")) {
                ps.setObject(1, loomId);
                ps.setObject(2, kitId);
                ps.executeUpdate();
            }
        });
    }

    private void assertDeleteTruncateIsolation(Connection conn, TenantRlsTable table, UUID loomId) throws SQLException {
        if (table == TenantRlsTable.VARIANT_ATTRIBUTE_VALUES
                || table == TenantRlsTable.PRODUCT_ATTRIBUTE_VALUES
                || table == TenantRlsTable.PRODUCT_CATEGORIES
                || table == TenantRlsTable.COLLECTION_PRODUCTS
                || table == TenantRlsTable.PRODUCT_ADDONS
                || table == TenantRlsTable.CUSTOMER_ADDRESSES
                || table == TenantRlsTable.PROMOTION_RULES
                || table == TenantRlsTable.CART_ITEMS) {
            // Link and address tables grant DELETE under FORCE RLS; cross-tenant DELETE deletes 0 rows.
            try (PreparedStatement ps =
                    conn.prepareStatement("DELETE FROM public." + table.tableName + " WHERE tenant_id = ?")) {
                ps.setObject(1, loomId);
                assertThat(ps.executeUpdate()).isZero();
            }
        } else {
            assertSqlThrowsUnderSavepoint(conn, () -> execSql(conn, "DELETE FROM public." + table.tableName));
        }
        assertSqlThrowsUnderSavepoint(conn, () -> execSql(conn, "TRUNCATE TABLE public." + table.tableName));
    }

    @FunctionalInterface
    private interface SqlAction {
        void run() throws SQLException;
    }

    private static void assertSqlThrowsUnderSavepoint(Connection conn, SqlAction action) throws SQLException {
        Savepoint sp = conn.setSavepoint();
        boolean threw = false;
        try {
            action.run();
        } catch (SQLException ex) {
            threw = true;
            conn.rollback(sp);
        }
        if (!threw) {
            conn.releaseSavepoint(sp);
        }
        assertThat(threw).isTrue();
    }

    private static void execSql(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static int countSql(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static int countSqlParam(Connection conn, String sql, UUID param) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getInt(1);
            }
        }
    }
}
