package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.platformops.internal.analytics.AnalyticsAggregationCoordinator;
import com.commerceos.platformops.internal.analytics.AnalyticsAggregationCoordinator.AnalyticsCycleOutcome;
import com.commerceos.platformops.internal.analytics.AnalyticsTimezone;
import com.commerceos.platformops.internal.analytics.CommerceAnalyticsIngestionService;
import com.commerceos.platformops.internal.analytics.CommerceEventJdbcRepository;
import com.commerceos.platformops.internal.analytics.CommerceEventRecord;
import com.commerceos.platformops.internal.analytics.CommerceEventType;
import com.commerceos.platformops.internal.analytics.DailyMetricRecord;
import com.commerceos.platformops.internal.analytics.DailyMetricsJdbcRepository;
import com.commerceos.platformops.internal.analytics.DailyMetricsJdbcRepository.BucketFreshness;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
class DailyMetricsAggregationAndReconciliationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7e2A9v2p";
    private static final String MIGRATION_PW = "TestMigPw_7e2C5k8r";
    private static final String RUNTIME_PW = "TestAppPw_7e2M4x6w";
    private static final String MFA_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CTRL_TOKEN = IsolationTestSupport.randomSecretBase64();
    private static final UUID CASE_1_PREPAID_ID = UUID.fromString("10000000-0000-4000-8000-000000000001");

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("commerceos.auth.mfa-encryption-key", () -> MFA_KEY);
        registry.add("commerceos.auth.csrf-hmac-key", () -> CSRF_KEY);
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_KEY);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CTRL_TOKEN);
    }

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private CommerceAnalyticsIngestionService ingestionService;

    @Autowired
    private CommerceEventJdbcRepository commerceEventRepository;

    @Autowired
    private DailyMetricsJdbcRepository dailyMetricsRepository;

    @Autowired
    private AnalyticsAggregationCoordinator coordinator;

    @Autowired
    private JdbcClient jdbcClient;

    private UUID alphaTenantId;
    private UUID betaTenantId;
    private UUID alphaProductId;
    private UUID alphaVariantId;
    private UUID betaProductId;
    private UUID betaVariantId;
    private UUID alphaConnId;
    private String alphaConnRef;

    @BeforeEach
    void resetDatabase() throws Exception {
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        alphaTenantId = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "7e2a-" + suffix,
                        "alpha7e2-" + suffix,
                        "Alpha Analytics",
                        "Asia/Kolkata",
                        "support@alpha7e2.example",
                        "Alpha"))
                .tenantId();
        betaTenantId = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "7e2b-" + suffix,
                        "beta7e2-" + suffix,
                        "Beta Analytics",
                        "Asia/Kolkata",
                        "support@beta7e2.example",
                        "Beta"))
                .tenantId();

        try (Connection mig =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            mig.setAutoCommit(false);
            bindTenant(mig, alphaTenantId);
            alphaProductId = insertCatalogProduct(mig, alphaTenantId, "alpha-prod-" + suffix);
            alphaVariantId = insertCatalogVariant(mig, alphaTenantId, alphaProductId, "SKU-ALPHA-" + suffix);
            alphaConnId = insertPaymentConnection(mig, alphaTenantId, "pconn_a_" + suffix);
            alphaConnRef = "pconn_a_" + suffix;
            bindTenant(mig, betaTenantId);
            betaProductId = insertCatalogProduct(mig, betaTenantId, "beta-prod-" + suffix);
            betaVariantId = insertCatalogVariant(mig, betaTenantId, betaProductId, "SKU-BETA-" + suffix);
            mig.commit();
        }
    }

    @Test
    void goldenEighteenCaseReconciliationAndLateArrivalAcrossUtcAndIst() throws Exception {
        UUID case1TxId = seedAlphaEighteenCaseFixture();

        AnalyticsCycleOutcome firstCycle = coordinator.runBoundedCycle();
        assertThat(firstCycle.executed()).isTrue();
        assertThat(firstCycle.tenantFailures()).isZero();
        assertThat(firstCycle.totalBuckets()).isGreaterThan(0);

        verifyDec16UtcBeforeLateRefund();
        verifyDec16AndDec17IstBeforeLateRefund();
        verifyDec17UtcNegativeRefundDay();
        verifyYearBoundaryRollover();

        BucketFreshness utcFresh = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                alphaTenantId, () -> dailyMetricsRepository.findFreshness(alphaTenantId, AnalyticsTimezone.UTC));
        assertThat(utcFresh.pendingDirtyBuckets()).isZero();
        assertThat(utcFresh.lastAggregatedAt()).isNotNull();

        // Case 17: Duplicate outbox delivery suppressed + late-arriving refund on 2026-12-16T19:30:00Z
        OutboxClaim dupClaim = outboxClaim(
                alphaTenantId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "orders.confirmed.v1",
                "{\"orderId\":\"" + CASE_1_PREPAID_ID + "\"}",
                Instant.parse("2026-12-16T18:30:00Z"));
        assertThat(ingestionService.ingestOutboxClaim(dupClaim)).isZero();

        Instant lateRefundAt = Instant.parse("2026-12-16T19:30:00Z"); // Dec 16 UTC, Dec 17 IST
        UUID lateRefundId =
                seedLateGatewayItemRefund(alphaTenantId, CASE_1_PREPAID_ID, case1TxId, 50_000L, 1, lateRefundAt);
        OutboxClaim lateClaim = outboxClaim(
                alphaTenantId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "payments.refund_succeeded.v1",
                "{\"refundId\":\"" + lateRefundId + "\",\"orderId\":\"" + CASE_1_PREPAID_ID + "\"}",
                lateRefundAt);
        assertThat(ingestionService.ingestOutboxClaim(lateClaim)).isEqualTo(1);

        AnalyticsCycleOutcome secondCycle = coordinator.runBoundedCycle();
        assertThat(secondCycle.utcBucketsAggregated()).isEqualTo(1);
        assertThat(secondCycle.istBucketsAggregated()).isEqualTo(1);

        DailyMetricRecord dec16UtcUpdated =
                findBucket(alphaTenantId, AnalyticsTimezone.UTC, LocalDate.of(2026, 12, 16));
        assertThat(dec16UtcUpdated.version()).isEqualTo(2L);
        assertThat(dec16UtcUpdated.refundCount()).isEqualTo(6);
        assertThat(dec16UtcUpdated.successfulRefundPaise()).isEqualTo(148_000L + 50_000L);
        assertThat(dec16UtcUpdated.recognizedProductRefundPaise()).isEqualTo(125_424L + 42_373L);
        assertThat(dec16UtcUpdated.netSalesPaise()).isEqualTo(436_187L - (125_424L + 42_373L) - 15_000L);

        DailyMetricRecord dec17IstUpdated =
                findBucket(alphaTenantId, AnalyticsTimezone.ASIA_KOLKATA, LocalDate.of(2026, 12, 17));
        assertThat(dec17IstUpdated.version()).isEqualTo(2L);
        assertThat(dec17IstUpdated.refundCount()).isEqualTo(2);
        assertThat(dec17IstUpdated.recognizedProductRefundPaise()).isEqualTo(9_524L + 42_373L);
        assertThat(dec17IstUpdated.netSalesPaise()).isEqualTo(245_763L - (9_524L + 42_373L));
    }

    @Test
    void concurrentWorkersRollbackIsolationAndPrivilegeBoundariesHoldOnPostgres() throws Exception {
        UUID orderAlpha = UUID.randomUUID();
        UUID orderBeta = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-16T10:00:00Z");

        try (Connection mig =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            mig.setAutoCommit(false);
            bindTenant(mig, alphaTenantId);
            insertOrder(
                    mig,
                    alphaTenantId,
                    orderAlpha,
                    "ORD-2026-10001",
                    "CONFIRMED",
                    "PREPAID",
                    false,
                    50_000L,
                    0L,
                    0L,
                    0L,
                    42_373L,
                    7_627L,
                    50_000L,
                    now,
                    null,
                    null);
            insertOrderItem(
                    mig, alphaTenantId, orderAlpha, alphaProductId, alphaVariantId, 2, 25_000L, 42_373L, 7_627L, now);
            bindTenant(mig, betaTenantId);
            insertOrder(
                    mig,
                    betaTenantId,
                    orderBeta,
                    "ORD-2026-10002",
                    "CONFIRMED",
                    "COD",
                    false,
                    20_000L,
                    0L,
                    0L,
                    0L,
                    16_949L,
                    3_051L,
                    20_000L,
                    now,
                    null,
                    null);
            insertOrderItem(
                    mig, betaTenantId, orderBeta, betaProductId, betaVariantId, 1, 20_000L, 16_949L, 3_051L, now);
            mig.commit();
        }

        ingestDirectConfirmed(alphaTenantId, orderAlpha, now, 42_373L, 7_627L, 50_000L, 2, "PREPAID");
        ingestDirectConfirmed(betaTenantId, orderBeta, now, 16_949L, 3_051L, 20_000L, 1, "COD");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<?> f1 = pool.submit(() -> runConcurrentTask(ready, go));
            Future<?> f2 = pool.submit(() -> runConcurrentTask(ready, go));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        DailyMetricRecord alphaDec16 = findBucket(alphaTenantId, AnalyticsTimezone.UTC, LocalDate.of(2026, 12, 16));
        DailyMetricRecord betaDec16 = findBucket(betaTenantId, AnalyticsTimezone.UTC, LocalDate.of(2026, 12, 16));
        assertThat(alphaDec16.netSalesPaise()).isEqualTo(42_373L);
        assertThat(alphaDec16.eligibleOrderCount()).isEqualTo(1);
        assertThat(betaDec16.netSalesPaise()).isEqualTo(16_949L);
        assertThat(betaDec16.codOrderCount()).isEqualTo(1);

        verifyRollbackRlsAndRuntimePrivileges(Instant.parse("2026-12-17T10:00:00Z"));
    }

    private Void runConcurrentTask(CountDownLatch ready, CountDownLatch go) throws InterruptedException {
        ready.countDown();
        go.await(10, TimeUnit.SECONDS);
        coordinator.runForTenant(alphaTenantId);
        coordinator.runForTenant(betaTenantId);
        return null;
    }

    private void verifyRollbackRlsAndRuntimePrivileges(Instant day2) throws Exception {
        UUID rollbackOrder = UUID.randomUUID();
        try (Connection mig =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            mig.setAutoCommit(false);
            bindTenant(mig, alphaTenantId);
            insertOrder(
                    mig,
                    alphaTenantId,
                    rollbackOrder,
                    "ORD-2026-10099",
                    "CONFIRMED",
                    "PREPAID",
                    false,
                    11_800L,
                    0L,
                    0L,
                    0L,
                    10_000L,
                    1_800L,
                    11_800L,
                    day2,
                    null,
                    null);
            mig.commit();
        }
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(alphaTenantId, () -> {
                    commerceEventRepository.insertIdempotent(directConfirmedEvent(
                            alphaTenantId, rollbackOrder, day2, 10_000L, 1_800L, 11_800L, 1, "PREPAID"));
                    dailyMetricsRepository.recomputeBucket(
                            alphaTenantId, LocalDate.of(2026, 12, 17), AnalyticsTimezone.UTC, 1, "INR", day2);
                    throw new IllegalStateException("forced rollback");
                }))
                .isInstanceOf(IllegalStateException.class);

        LocalDate dec17 = LocalDate.of(2026, 12, 17);
        assertThat(tenantTxExecutor.executeInTenantReadOnlyTransaction(
                        alphaTenantId,
                        () -> dailyMetricsRepository.findDailyMetrics(
                                alphaTenantId, AnalyticsTimezone.UTC, dec17, dec17, 1, "INR")))
                .isEmpty();

        tenantTxExecutor.executeInTenantReadOnlyTransaction(betaTenantId, () -> {
            LocalDate dec16 = LocalDate.of(2026, 12, 16);
            assertThat(dailyMetricsRepository.findDailyMetrics(
                            betaTenantId, AnalyticsTimezone.UTC, dec16, dec16, 1, "INR"))
                    .hasSize(1);
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.daily_metrics WHERE tenant_id = :other")
                            .param("other", alphaTenantId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.analytics_bucket_watermarks WHERE tenant_id = :other")
                            .param("other", alphaTenantId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            return null;
        });

        try (Connection rt = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW);
                Statement st = rt.createStatement()) {
            assertThatThrownBy(() -> st.execute("DELETE FROM public.daily_metrics"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> st.execute("DELETE FROM public.analytics_bucket_watermarks"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> st.execute("TRUNCATE TABLE public.daily_metrics"))
                    .isInstanceOf(SQLException.class);
        }
    }

    private UUID seedAlphaEighteenCaseFixture() throws Exception {
        Instant t1830 = Instant.parse("2026-12-16T18:30:00Z"); // Dec 16 UTC, Dec 17 IST
        Instant t1000 = Instant.parse("2026-12-16T10:00:00Z"); // Dec 16 UTC & IST
        Instant t1702 = Instant.parse("2026-12-17T02:00:00Z"); // Dec 17 UTC & IST
        Instant tYear = Instant.parse("2026-12-31T18:30:00Z"); // Dec 31 UTC, Jan 01 2027 IST

        List<UUID> orderIds = new java.util.ArrayList<>();
        List<UUID> codCollectedOrderIds = new java.util.ArrayList<>();
        List<UUID> cancellationIds = new java.util.ArrayList<>();
        List<UUID> refundIds = new java.util.ArrayList<>();

        try (Connection mig =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            mig.setAutoCommit(false);
            bindTenant(mig, alphaTenantId);
            UUID c1Tx = seedEveningFixtureCases(mig, t1830, orderIds, codCollectedOrderIds);
            UUID creditNoteOrderId = seedMorningAndRolloverFixtureCases(
                    mig, t1000, t1702, tYear, c1Tx, orderIds, codCollectedOrderIds, cancellationIds, refundIds);
            mig.commit();

            ingestSeededFixture(
                    orderIds, codCollectedOrderIds, cancellationIds, refundIds, creditNoteOrderId, t1000, t1830);
            return c1Tx;
        }
    }

    private UUID seedEveningFixtureCases(
            Connection mig, Instant t1830, List<UUID> orderIds, List<UUID> codCollectedOrderIds) throws SQLException {
        // Case 1 (18:30Z): Prepaid 2 units (sub 100k, taxable 84_746, tax 15_254, ship 5_000, grand 105_000)
        UUID c1Tx = seedPrimaryPrepaid(
                mig, CASE_1_PREPAID_ID, "ORD-2026-20001", 2, 100_000L, 0L, 5_000L, 84_746L, 15_254L, 105_000L, t1830);
        // Case 2 (18:35Z): COD DUE 1 unit (sub 50k, taxable 42_373, tax 7_627, codFee 2_500, grand 52_500)
        UUID c2 = UUID.randomUUID();
        seedPrimaryCod(
                mig,
                c2,
                "ORD-2026-20002",
                1,
                50_000L,
                0L,
                2_500L,
                42_373L,
                7_627L,
                52_500L,
                t1830.plusSeconds(300),
                "DUE");
        // Case 3 (18:40Z): COD COLLECTED 1 unit (sub 60k, taxable 50_847, tax 9_153, codFee 2_000, grand 62_000)
        UUID c3 = UUID.randomUUID();
        seedPrimaryCod(
                mig,
                c3,
                "ORD-2026-20003",
                1,
                60_000L,
                0L,
                2_000L,
                50_847L,
                9_153L,
                62_000L,
                t1830.plusSeconds(600),
                "COLLECTED");
        // Case 4 (18:45Z): PENDING_PAYMENT (excluded)
        UUID c4 = UUID.randomUUID();
        insertOrder(
                mig,
                alphaTenantId,
                c4,
                "ORD-2026-20004",
                "PENDING_PAYMENT",
                "PREPAID",
                false,
                80_000L,
                0L,
                0L,
                0L,
                80_000L,
                0L,
                80_000L,
                t1830.plusSeconds(900),
                null,
                null);
        // Case 5 (18:50Z): EXPIRED (excluded)
        UUID c5 = UUID.randomUUID();
        insertOrder(
                mig,
                alphaTenantId,
                c5,
                "ORD-2026-20005",
                "EXPIRED",
                "PREPAID",
                false,
                70_000L,
                0L,
                0L,
                0L,
                70_000L,
                0L,
                70_000L,
                t1830.plusSeconds(1200),
                null,
                null);
        // Case 6 (18:55Z): is_test order + capture + refund + test replacement (excluded)
        UUID c6 = UUID.randomUUID();
        seedTestOrderGraph(mig, c6, t1830.plusSeconds(1500));
        // Case 7 (19:00Z): Discounted prepaid 1 unit (sub 100k, disc 20k, taxable 67_797, tax 12_203, grand 80_000)
        UUID c7 = UUID.randomUUID();
        seedPrimaryPrepaid(
                mig,
                c7,
                "ORD-2026-20007",
                1,
                100_000L,
                20_000L,
                0L,
                67_797L,
                12_203L,
                80_000L,
                t1830.plusSeconds(1800));
        orderIds.addAll(List.of(CASE_1_PREPAID_ID, c2, c3, c4, c5, c6, c7));
        codCollectedOrderIds.add(c3);
        return c1Tx;
    }

    private UUID seedMorningAndRolloverFixtureCases(
            Connection mig,
            Instant t1000,
            Instant t1702,
            Instant tYear,
            UUID c1Tx,
            List<UUID> orderIds,
            List<UUID> codCollectedOrderIds,
            List<UUID> cancellationIds,
            List<UUID> refundIds)
            throws SQLException {
        // Case 8 (+ Case 13 Credit Note guard, 10:00Z): Full prepaid cancel + refund 30_000 / ex-tax 25_424
        UUID c8 = UUID.randomUUID();
        UUID c8Tx = seedPrimaryPrepaid(mig, c8, "ORD-2026-20008", 1, 30_000L, 0L, 0L, 25_424L, 4_576L, 30_000L, t1000);
        markOrderCancelled(mig, c8, t1000.plusSeconds(900));
        UUID c8Item = fetchSingleOrderItemId(mig, c8);
        UUID c8Refund = insertGatewayRefund(
                mig,
                alphaTenantId,
                c8,
                c8Tx,
                "SUCCEEDED",
                "SYSTEM_CANCELLATION",
                30_000L,
                c8Item,
                1,
                t1000.plusSeconds(960));
        UUID c8Cancel =
                insertCancellation(mig, alphaTenantId, c8, "APPLIED", c8Refund, c8Item, 1, t1000.plusSeconds(900));

        // Case 9 (11:00Z): Partial cancel + refund (2 units 40k taxable / 47.2k grand, 1 unit 23.6k / 20k ex-tax)
        UUID c9 = UUID.randomUUID();
        UUID c9Tx = seedPrimaryPrepaid(
                mig, c9, "ORD-2026-20009", 2, 40_000L, 0L, 0L, 40_000L, 7_200L, 47_200L, t1000.plusSeconds(3600));
        UUID c9Item = fetchSingleOrderItemId(mig, c9);
        UUID c9Refund = insertGatewayRefund(
                mig,
                alphaTenantId,
                c9,
                c9Tx,
                "SUCCEEDED",
                "SYSTEM_CANCELLATION",
                23_600L,
                c9Item,
                1,
                t1000.plusSeconds(4260));
        UUID c9Cancel =
                insertCancellation(mig, alphaTenantId, c9, "APPLIED", c9Refund, c9Item, 1, t1000.plusSeconds(4200));

        // Case 10 (12:00Z): COD uncollected cancel without refund recovery (15k taxable / 17.7k grand)
        UUID c10 = UUID.randomUUID();
        seedPrimaryCod(
                mig,
                c10,
                "ORD-2026-20010",
                1,
                15_000L,
                0L,
                0L,
                15_000L,
                2_700L,
                17_700L,
                t1000.plusSeconds(7200),
                "DUE");
        markOrderCancelled(mig, c10, t1000.plusSeconds(8400));
        UUID c10Item = fetchSingleOrderItemId(mig, c10);
        UUID c10Cancel =
                insertCancellation(mig, alphaTenantId, c10, "APPLIED", null, c10Item, 1, t1000.plusSeconds(8400));

        // Case 11 (13:00Z): 2 partial refunds + pending + failed (3 units 90k taxable / 106.2k grand)
        UUID c11 = UUID.randomUUID();
        UUID c11Tx = seedPrimaryPrepaid(
                mig, c11, "ORD-2026-20011", 3, 90_000L, 0L, 0L, 90_000L, 16_200L, 106_200L, t1000.plusSeconds(10800));
        UUID c11Item = fetchSingleOrderItemId(mig, c11);
        UUID c11R1 = insertGatewayRefund(
                mig,
                alphaTenantId,
                c11,
                c11Tx,
                "SUCCEEDED",
                "RETURN_OBLIGATION",
                35_400L,
                c11Item,
                1,
                t1000.plusSeconds(12600));
        UUID c11R2 = insertGatewayRefund(
                mig,
                alphaTenantId,
                c11,
                c11Tx,
                "SUCCEEDED",
                "RETURN_OBLIGATION",
                35_400L,
                c11Item,
                1,
                t1000.plusSeconds(12700));
        UUID c11Pending = insertGatewayRefund(
                mig,
                alphaTenantId,
                c11,
                c11Tx,
                "SUBMITTED",
                "RETURN_OBLIGATION",
                35_400L,
                c11Item,
                1,
                t1000.plusSeconds(12800));
        UUID c11Failed = insertGatewayRefund(
                mig,
                alphaTenantId,
                c11,
                c11Tx,
                "FAILED",
                "RETURN_OBLIGATION",
                35_400L,
                c11Item,
                1,
                t1000.plusSeconds(12900));

        seedAfternoonAndRolloverCases(
                mig,
                t1000,
                t1702,
                tYear,
                c1Tx,
                List.of(c8, c9, c10, c11),
                List.of(c8Cancel, c9Cancel, c10Cancel),
                List.of(c8Refund, c9Refund, c11R1, c11R2, c11Pending, c11Failed),
                orderIds,
                codCollectedOrderIds,
                cancellationIds,
                refundIds);
        return c8;
    }

    private void seedAfternoonAndRolloverCases(
            Connection mig,
            Instant t1000,
            Instant t1702,
            Instant tYear,
            UUID c1Tx,
            List<UUID> morningOrderIds,
            List<UUID> morningCancelIds,
            List<UUID> morningRefundIds,
            List<UUID> orderIds,
            List<UUID> codCollectedOrderIds,
            List<UUID> cancellationIds,
            List<UUID> refundIds)
            throws SQLException {
        // Case 12 (14:00Z): Offline COD collected + offline BANK_TRANSFER refund (20k taxable / 23.6k grand)
        UUID c12 = UUID.randomUUID();
        UUID c12CodId = seedPrimaryCod(
                mig,
                c12,
                "ORD-2026-20012",
                1,
                20_000L,
                0L,
                0L,
                20_000L,
                3_600L,
                23_600L,
                t1000.plusSeconds(14400),
                "COLLECTED");
        UUID c12Item = fetchSingleOrderItemId(mig, c12);
        UUID c12Refund = insertOfflineCodRefund(
                mig, alphaTenantId, c12, c12CodId, 23_600L, c12Item, 1, t1000.plusSeconds(15000));

        // Case 14 (15:00Z): Equal-price replacement order (0 revenue, 0 units, +1 replacement count)
        UUID c14Rep = UUID.randomUUID();
        insertOrder(
                mig,
                alphaTenantId,
                c14Rep,
                "ORD-2026-20014",
                "CONFIRMED",
                "PREPAID",
                false,
                50_000L,
                0L,
                0L,
                0L,
                42_373L,
                7_627L,
                50_000L,
                t1000.plusSeconds(18000),
                UUID.randomUUID(),
                c12);

        // Case 15 (2026-12-17T02:00:00Z): Exchange fallback ORDER_ADJUSTMENT refund on Case 1 (11_800 -> 9_524)
        UUID c15Refund = insertOrderAdjustmentRefund(mig, alphaTenantId, CASE_1_PREPAID_ID, c1Tx, 11_800L, t1702);

        // Case 16 (2026-12-31T18:30:00Z): Year boundary (Dec 31 UTC, Jan 01 2027 IST)
        UUID c16 = UUID.randomUUID();
        seedPrimaryPrepaid(mig, c16, "ORD-2026-20016", 1, 10_000L, 0L, 0L, 10_000L, 1_800L, 11_800L, tYear);

        orderIds.addAll(morningOrderIds);
        orderIds.addAll(List.of(c12, c14Rep, c16));
        codCollectedOrderIds.add(c12);
        cancellationIds.addAll(morningCancelIds);
        refundIds.addAll(morningRefundIds);
        refundIds.addAll(List.of(c12Refund, c15Refund));
    }

    private void ingestSeededFixture(
            List<UUID> orderIds,
            List<UUID> codCollectedOrderIds,
            List<UUID> cancellationIds,
            List<UUID> refundIds,
            UUID creditNoteOrderId,
            Instant t1000,
            Instant t1830) {
        for (UUID oid : orderIds) {
            ingestOutbox("orders.confirmed.v1", "{\"orderId\":\"" + oid + "\"}", t1000);
        }
        List<UUID> txIds = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                alphaTenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.payment_transactions WHERE tenant_id = :tid")
                        .param("tid", alphaTenantId)
                        .query(UUID.class)
                        .list());
        for (UUID txId : txIds) {
            ingestOutbox("payments.captured.v1", "{\"paymentTransactionId\":\"" + txId + "\"}", t1830);
        }
        for (UUID codOid : codCollectedOrderIds) {
            ingestOutbox("payments.cod.collected.v1", "{\"orderId\":\"" + codOid + "\"}", t1000);
        }
        for (UUID cid : cancellationIds) {
            ingestOutbox("orders.cancellation_applied.v1", "{\"cancellationRequestId\":\"" + cid + "\"}", t1000);
        }
        ingestOutbox(
                "orders.credit_note_issued.v1",
                "{\"orderId\":\"" + creditNoteOrderId + "\",\"creditNoteId\":\"" + UUID.randomUUID() + "\"}",
                t1000);
        for (UUID rid : refundIds) {
            ingestOutbox("payments.refund_succeeded.v1", "{\"refundId\":\"" + rid + "\"}", t1000);
        }
    }

    private void verifyDec16UtcBeforeLateRefund() {
        DailyMetricRecord rec = findBucket(alphaTenantId, AnalyticsTimezone.UTC, LocalDate.of(2026, 12, 16));
        assertThat(rec.eligibleOrderCount()).isEqualTo(9);
        assertThat(rec.prepaidOrderCount()).isEqualTo(5);
        assertThat(rec.codOrderCount()).isEqualTo(4);
        assertThat(rec.replacementOrderCount()).isEqualTo(1);
        assertThat(rec.cancelledOrderCount()).isEqualTo(2);
        assertThat(rec.refundCount()).isEqualTo(5);
        assertThat(rec.unitsSold()).isEqualTo(13);
        assertThat(rec.grossMerchandiseValuePaise()).isEqualTo(505_000L);
        assertThat(rec.discountsPaise()).isEqualTo(20_000L);
        assertThat(rec.merchandiseTaxablePaise()).isEqualTo(436_187L);
        assertThat(rec.shippingPaise()).isEqualTo(5_000L);
        assertThat(rec.codFeePaise()).isEqualTo(4_500L);
        assertThat(rec.taxPaise()).isEqualTo(78_513L);
        assertThat(rec.grossSalesPaise()).isEqualTo(524_200L);
        assertThat(rec.capturedPaymentPaise()).isEqualTo(368_400L);
        assertThat(rec.codCollectedPaise()).isEqualTo(85_600L);
        assertThat(rec.successfulRefundPaise()).isEqualTo(148_000L);
        assertThat(rec.recognizedProductRefundPaise()).isEqualTo(125_424L);
        assertThat(rec.cancelledUnrefundedProductPaise()).isEqualTo(15_000L);
        assertThat(rec.netSalesPaise()).isEqualTo(436_187L - 125_424L - 15_000L);
    }

    private void verifyDec16AndDec17IstBeforeLateRefund() {
        DailyMetricRecord dec16Ist =
                findBucket(alphaTenantId, AnalyticsTimezone.ASIA_KOLKATA, LocalDate.of(2026, 12, 16));
        assertThat(dec16Ist.eligibleOrderCount()).isEqualTo(5);
        assertThat(dec16Ist.prepaidOrderCount()).isEqualTo(3);
        assertThat(dec16Ist.codOrderCount()).isEqualTo(2);
        assertThat(dec16Ist.replacementOrderCount()).isEqualTo(1);
        assertThat(dec16Ist.cancelledOrderCount()).isEqualTo(2);
        assertThat(dec16Ist.refundCount()).isEqualTo(5);
        assertThat(dec16Ist.merchandiseTaxablePaise()).isEqualTo(190_424L);
        assertThat(dec16Ist.recognizedProductRefundPaise()).isEqualTo(125_424L);
        assertThat(dec16Ist.cancelledUnrefundedProductPaise()).isEqualTo(15_000L);
        assertThat(dec16Ist.netSalesPaise()).isEqualTo(50_000L);

        DailyMetricRecord dec17Ist =
                findBucket(alphaTenantId, AnalyticsTimezone.ASIA_KOLKATA, LocalDate.of(2026, 12, 17));
        assertThat(dec17Ist.eligibleOrderCount()).isEqualTo(4);
        assertThat(dec17Ist.merchandiseTaxablePaise()).isEqualTo(245_763L);
        assertThat(dec17Ist.recognizedProductRefundPaise()).isEqualTo(9_524L);
        assertThat(dec17Ist.netSalesPaise()).isEqualTo(245_763L - 9_524L);
    }

    private void verifyDec17UtcNegativeRefundDay() {
        DailyMetricRecord dec17Utc = findBucket(alphaTenantId, AnalyticsTimezone.UTC, LocalDate.of(2026, 12, 17));
        assertThat(dec17Utc.eligibleOrderCount()).isZero();
        assertThat(dec17Utc.refundCount()).isEqualTo(1);
        assertThat(dec17Utc.recognizedProductRefundPaise()).isEqualTo(9_524L);
        assertThat(dec17Utc.netSalesPaise()).isEqualTo(-9_524L);
    }

    private void verifyYearBoundaryRollover() {
        DailyMetricRecord dec31Utc = findBucket(alphaTenantId, AnalyticsTimezone.UTC, LocalDate.of(2026, 12, 31));
        DailyMetricRecord jan01Ist =
                findBucket(alphaTenantId, AnalyticsTimezone.ASIA_KOLKATA, LocalDate.of(2027, 1, 1));
        assertThat(dec31Utc.eligibleOrderCount()).isEqualTo(1);
        assertThat(dec31Utc.netSalesPaise()).isEqualTo(10_000L);
        assertThat(jan01Ist.eligibleOrderCount()).isEqualTo(1);
        assertThat(jan01Ist.netSalesPaise()).isEqualTo(10_000L);
    }

    private DailyMetricRecord findBucket(UUID tenantId, AnalyticsTimezone tz, LocalDate day) {
        return tenantTxExecutor
                .executeInTenantReadOnlyTransaction(
                        tenantId, () -> dailyMetricsRepository.findDailyMetrics(tenantId, tz, day, day, 1, "INR"))
                .stream()
                .findFirst()
                .orElseThrow();
    }

    private void ingestOutbox(String eventType, String payloadJson, Instant now) {
        ingestionService.ingestOutboxClaim(
                outboxClaim(alphaTenantId, UUID.randomUUID(), UUID.randomUUID(), eventType, payloadJson, now));
    }

    private static OutboxClaim outboxClaim(
            UUID tenantId, UUID outboxId, UUID eventId, String eventType, String payloadJson, Instant createdAt) {
        return new OutboxClaim(
                outboxId,
                OutboxScope.TENANT,
                tenantId,
                eventId,
                "Analytics",
                outboxId.toString(),
                1L,
                eventType,
                1,
                payloadJson,
                0,
                5,
                UUID.randomUUID(),
                createdAt.plusSeconds(30),
                "ALL");
    }

    private void ingestDirectConfirmed(
            UUID tenantId,
            UUID orderId,
            Instant occurredAt,
            long taxable,
            long tax,
            long grandTotal,
            int units,
            String method) {
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            commerceEventRepository.insertIdempotent(
                    directConfirmedEvent(tenantId, orderId, occurredAt, taxable, tax, grandTotal, units, method));
            return null;
        });
    }

    private static CommerceEventRecord directConfirmedEvent(
            UUID tenantId,
            UUID orderId,
            Instant occurredAt,
            long taxable,
            long tax,
            long grandTotal,
            int units,
            String method) {
        return new CommerceEventRecord(
                UUID.randomUUID(),
                tenantId,
                UUID.randomUUID(),
                null,
                "ORDER_CONFIRMED:" + orderId,
                CommerceEventType.ORDER_CONFIRMED,
                "orders.confirmed.v1",
                1,
                "BACKFILL",
                "Order",
                orderId.toString(),
                orderId,
                orderId.toString(),
                method,
                false,
                true,
                null,
                "INR",
                taxable,
                0L,
                0L,
                0L,
                tax,
                taxable,
                grandTotal,
                0L,
                0L,
                0L,
                0L,
                0L,
                units,
                false,
                occurredAt,
                occurredAt,
                "{}");
    }

    private UUID seedPrimaryPrepaid(
            Connection c,
            UUID orderId,
            String displayNumber,
            int qty,
            long sub,
            long disc,
            long ship,
            long itemTaxable,
            long tax,
            long grand,
            Instant at)
            throws SQLException {
        long orderTaxable = grand - tax;
        insertOrder(
                c,
                alphaTenantId,
                orderId,
                displayNumber,
                "CONFIRMED",
                "PREPAID",
                false,
                sub,
                disc,
                ship,
                0L,
                orderTaxable,
                tax,
                grand,
                at,
                null,
                null);
        long unitPrice = qty > 0 ? sub / qty : sub;
        insertOrderItem(
                c, alphaTenantId, orderId, alphaProductId, alphaVariantId, qty, unitPrice, itemTaxable, tax, at);
        return insertPaymentCapture(c, alphaTenantId, orderId, grand, at);
    }

    private UUID seedPrimaryCod(
            Connection c,
            UUID orderId,
            String displayNumber,
            int qty,
            long sub,
            long disc,
            long codFee,
            long itemTaxable,
            long tax,
            long grand,
            Instant at,
            String codStatus)
            throws SQLException {
        long orderTaxable = grand - tax;
        insertOrder(
                c,
                alphaTenantId,
                orderId,
                displayNumber,
                "CONFIRMED",
                "COD",
                false,
                sub,
                disc,
                0L,
                codFee,
                orderTaxable,
                tax,
                grand,
                at,
                null,
                null);
        long unitPrice = qty > 0 ? sub / qty : sub;
        insertOrderItem(
                c, alphaTenantId, orderId, alphaProductId, alphaVariantId, qty, unitPrice, itemTaxable, tax, at);
        return insertCodCollection(c, alphaTenantId, orderId, grand, codStatus, at);
    }

    private void seedTestOrderGraph(Connection c, UUID testOrderId, Instant at) throws SQLException {
        UUID txId = seedPrimaryPrepaidTest(c, testOrderId, at);
        UUID itemId = fetchSingleOrderItemId(c, testOrderId);
        insertGatewayRefund(
                c,
                alphaTenantId,
                testOrderId,
                txId,
                "SUCCEEDED",
                "RETURN_OBLIGATION",
                50_000L,
                itemId,
                1,
                at.plusSeconds(60));
        UUID testRep = UUID.randomUUID();
        insertOrder(
                c,
                alphaTenantId,
                testRep,
                "ORD-2026-20999",
                "CONFIRMED",
                "PREPAID",
                true,
                50_000L,
                0L,
                0L,
                0L,
                42_373L,
                7_627L,
                50_000L,
                at.plusSeconds(120),
                UUID.randomUUID(),
                testOrderId);
    }

    private UUID seedPrimaryPrepaidTest(Connection c, UUID orderId, Instant at) throws SQLException {
        insertOrder(
                c,
                alphaTenantId,
                orderId,
                "ORD-2026-20006",
                "CONFIRMED",
                "PREPAID",
                true,
                50_000L,
                0L,
                0L,
                0L,
                42_373L,
                7_627L,
                50_000L,
                at,
                null,
                null);
        insertOrderItem(c, alphaTenantId, orderId, alphaProductId, alphaVariantId, 1, 50_000L, 42_373L, 7_627L, at);
        return insertPaymentCapture(c, alphaTenantId, orderId, 50_000L, at);
    }

    private UUID seedLateGatewayItemRefund(UUID tenantId, UUID orderId, UUID txId, long amount, int qty, Instant at)
            throws Exception {
        try (Connection mig =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            mig.setAutoCommit(false);
            bindTenant(mig, tenantId);
            UUID itemId = fetchSingleOrderItemId(mig, orderId);
            UUID refundId = insertGatewayRefund(
                    mig, tenantId, orderId, txId, "SUCCEEDED", "RETURN_OBLIGATION", amount, itemId, qty, at);
            mig.commit();
            return refundId;
        }
    }

    private static void bindTenant(Connection c, UUID tenantId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
            ps.setString(1, tenantId.toString());
            ps.execute();
        }
    }

    private UUID insertCatalogProduct(Connection c, UUID tid, String slug) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.products (
                    id, tenant_id, title, slug, status, cod_allowed,
                    published_at, version, created_at, updated_at
                ) VALUES (?, ?, 'Analytics Item', ?, 'PUBLISHED', true, now(), 1, now(), now())
                """)) {
            ps.setObject(1, id);
            ps.setObject(2, tid);
            ps.setString(3, slug);
            ps.executeUpdate();
        }
        return id;
    }

    private UUID insertCatalogVariant(Connection c, UUID tid, UUID pid, String sku) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.product_variants (
                    id, tenant_id, product_id, sku, option_signature, price_paise,
                    currency, active, weight_g, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'DEFAULT', 50000, 'INR', true, 200, 1, now(), now())
                """)) {
            ps.setObject(1, id);
            ps.setObject(2, tid);
            ps.setObject(3, pid);
            ps.setString(4, sku.toUpperCase(java.util.Locale.ROOT));
            ps.executeUpdate();
        }
        return id;
    }

    private UUID insertPaymentConnection(Connection c, UUID tid, String ref) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.payment_connections (
                    id, tenant_id, connection_ref, provider, mode, external_account_id,
                    key_id_masked, encrypted_credentials, encryption_key_id, credential_version,
                    status, validation_status, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, 'RAZORPAY', 'TEST', 'acc_7e2', 'rzp_test_****',
                    'env:v1:kek-v1:cipher', 'kek-v1', 1, 'ACTIVE', 'VERIFIED', 1, now(), now()
                )
                """)) {
            ps.setObject(1, id);
            ps.setObject(2, tid);
            ps.setString(3, ref);
            ps.executeUpdate();
        }
        return id;
    }

    private void insertOrder(
            Connection c,
            UUID tid,
            UUID oid,
            String displayNumber,
            String status,
            String method,
            boolean test,
            long sub,
            long disc,
            long ship,
            long codFee,
            long orderTaxable,
            long tax,
            long grand,
            Instant at,
            UUID exchangeId,
            UUID parentOrderId)
            throws SQLException {
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        boolean unconfirmed = "PENDING_PAYMENT".equals(status) || "EXPIRED".equals(status);
        String sql = """
                INSERT INTO public.orders (
                    id, tenant_id, display_number, parent_order_id, exchange_id, payment_method, is_test,
                    contact_snapshot, address_snapshot, policy_snapshot, currency,
                    subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise,
                    taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise,
                    status, confirmed_at, expired_at, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, '{"ok":true}'::jsonb, '{"stateCode":"KA"}'::jsonb, '{"ok":true}'::jsonb, 'INR',
                    ?, ?, ?, 0, ?, ?, 0, 0, 0, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, oid);
            ps.setObject(2, tid);
            ps.setString(3, displayNumber);
            ps.setObject(4, parentOrderId);
            ps.setObject(5, exchangeId);
            ps.setString(6, method);
            ps.setBoolean(7, test);
            ps.setLong(8, sub);
            ps.setLong(9, disc);
            ps.setLong(10, ship);
            ps.setLong(11, codFee);
            ps.setLong(12, orderTaxable);
            ps.setLong(13, tax);
            ps.setLong(14, tax);
            ps.setLong(15, grand);
            ps.setString(16, status);
            ps.setObject(17, unconfirmed ? null : ts);
            ps.setObject(18, "EXPIRED".equals(status) ? ts.plusMinutes(15) : null);
            ps.setObject(19, ts);
            ps.setObject(20, ts);
            ps.executeUpdate();
        }
    }

    private void insertOrderItem(
            Connection c,
            UUID tid,
            UUID oid,
            UUID pid,
            UUID vid,
            int qty,
            long unitPrice,
            long taxable,
            long tax,
            Instant at)
            throws SQLException {
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        long lineTotal = taxable + tax;
        String sql = """
                INSERT INTO public.order_items (
                    id, tenant_id, order_id, product_id, variant_id, cart_line_id, product_slug_snapshot,
                    sku_snapshot, title_snapshot, option_signature_snapshot, options_snapshot, tax_class,
                    gst_rate_bps, cod_allowed_snapshot, ordered_qty, unit_price_paise, addon_unit_total_paise,
                    configured_unit_price_paise, addon_total_paise, line_subtotal_paise, discount_paise,
                    taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, shipping_paise,
                    line_total_paise, has_addons, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, 'analytics-item', 'SKU-7E2', 'Analytics Item', 'default', '{}'::jsonb,
                    'STANDARD_GOODS', 1800, true, ?, ?, 0, ?, 0, ?, 0, ?, 0, 0, 0, ?, 0, ?, false, ?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, pid);
            ps.setObject(5, vid);
            ps.setString(6, "line-" + oid.toString().substring(0, 8));
            ps.setInt(7, qty);
            ps.setLong(8, unitPrice);
            ps.setLong(9, unitPrice);
            ps.setLong(10, unitPrice * qty);
            ps.setLong(11, taxable);
            ps.setLong(12, tax);
            ps.setLong(13, lineTotal);
            ps.setObject(14, ts);
            ps.executeUpdate();
        }
    }

    private UUID fetchSingleOrderItemId(Connection c, UUID orderId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM public.order_items WHERE order_id = ?")) {
            ps.setObject(1, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private UUID insertPaymentCapture(Connection c, UUID tid, UUID oid, long amount, Instant at) throws SQLException {
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        UUID attemptId = UUID.randomUUID();
        UUID txId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.payment_attempts (
                    id, tenant_id, order_id, connection_id, connection_ref, credential_version,
                    provider, mode, expected_external_account_id, attempt_number,
                    local_operation_key, request_hash, state, outcome_uncertainty,
                    expected_amount_paise, currency, expires_at, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, 1, 'RAZORPAY', 'TEST', 'acc_7e2', 1, ?, repeat('a', 64),
                    'CAPTURED', 'NONE', ?, 'INR', ?, 1, ?, ?)
                """)) {
            ps.setObject(1, attemptId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, alphaConnId);
            ps.setString(5, alphaConnRef);
            ps.setString(6, "op_" + attemptId.toString().substring(0, 12));
            ps.setLong(7, amount);
            ps.setObject(8, ts.plusMinutes(15));
            ps.setObject(9, ts);
            ps.setObject(10, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.payment_transactions (
                    id, tenant_id, order_id, attempt_id, connection_id, expected_external_account_id,
                    mode, provider, provider_order_id, provider_payment_id, type, amount_paise,
                    currency, provider_state, signature_verified, authoritative_source,
                    commercial_status, occurred_at, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, 'acc_7e2', 'TEST', 'RAZORPAY', ?, ?, 'CAPTURE', ?, 'INR',
                    'captured', true, 'WEBHOOK', 'CONFIRMED_ORDER', ?, 1, ?, ?)
                """)) {
            ps.setObject(1, txId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, attemptId);
            ps.setObject(5, alphaConnId);
            ps.setString(6, "order_" + oid.toString().substring(0, 8));
            ps.setString(7, "pay_" + txId.toString().substring(0, 8));
            ps.setLong(8, amount);
            ps.setObject(9, ts);
            ps.setObject(10, ts);
            ps.setObject(11, ts);
            ps.executeUpdate();
        }
        return txId;
    }

    private UUID insertCodCollection(Connection c, UUID tid, UUID oid, long amount, String status, Instant at)
            throws SQLException {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        boolean collected = "COLLECTED".equals(status);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.cod_collections (
                    id, tenant_id, order_id, payment_method, expected_amount_paise, collected_amount_paise,
                    currency, status, collection_source, collection_evidence, collected_at, collected_by,
                    version, created_at, updated_at
                ) VALUES (?, ?, ?, 'COD', ?, ?, 'INR', ?, ?, ?, ?, ?, 1, ?, ?)
                """)) {
            ps.setObject(1, id);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setLong(4, amount);
            ps.setObject(5, collected ? amount : null);
            ps.setString(6, status);
            ps.setString(7, collected ? "COURIER" : null);
            ps.setString(8, collected ? "POD-REF-" + oid.toString().substring(0, 6) : null);
            ps.setObject(9, collected ? ts : null);
            ps.setString(10, collected ? "merchant:1" : null);
            ps.setObject(11, ts);
            ps.setObject(12, ts);
            ps.executeUpdate();
        }
        return id;
    }

    private void markOrderCancelled(Connection c, UUID oid, Instant at) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE public.orders SET status = 'CANCELLED', cancelled_at = ?, updated_at = ? WHERE id = ?")) {
            OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
            ps.setObject(1, ts);
            ps.setObject(2, ts);
            ps.setObject(3, oid);
            ps.executeUpdate();
        }
    }

    private UUID insertCancellation(
            Connection c, UUID tid, UUID oid, String status, UUID recoveryRefundId, UUID itemId, int qty, Instant at)
            throws SQLException {
        UUID cancelId = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        String jsonLines = "[{\"orderItemId\":\"" + itemId + "\",\"quantity\":" + qty + "}]";
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.cancellation_requests (
                    id, tenant_id, order_id, requester_type, requester_id, reason, items_snapshot,
                    status, resolved_at, financial_recovery_reference, version, created_at, updated_at
                ) VALUES (?, ?, ?, 'SHOPPER', 'shopper:1', 'Analytics test cancel', cast(? as jsonb),
                    ?, ?, ?, 1, ?, ?)
                """)) {
            ps.setObject(1, cancelId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setString(4, jsonLines);
            ps.setString(5, status);
            ps.setObject(6, ts);
            ps.setObject(7, recoveryRefundId);
            ps.setObject(8, ts);
            ps.setObject(9, ts);
            ps.executeUpdate();
        }
        return cancelId;
    }

    private UUID insertGatewayRefund(
            Connection c,
            UUID tid,
            UUID oid,
            UUID txId,
            String status,
            String sourceType,
            long amount,
            UUID itemId,
            int qty,
            Instant at)
            throws SQLException {
        UUID refundId = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        String stage = "SUCCEEDED".equals(status)
                ? "COMPLETED"
                : ("FAILED".equals(status) ? "DEFINITIVELY_FAILED" : "PROVIDER_PENDING");
        String providerRef =
                "SUCCEEDED".equals(status) ? "rfnd_" + refundId.toString().substring(0, 12) : null;
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.refunds (
                    id, tenant_id, order_id, payment_transaction_id, refund_channel, refund_source_type,
                    operation_key, provider_refund_id, amount_paise, currency, status, execution_stage,
                    outcome_uncertainty, reason_code, reason, initiated_by, attempts, max_attempts,
                    resolved_at, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'GATEWAY', ?, ?, ?, ?, 'INR', ?, ?, 'NONE',
                    'RETURN', 'Analytics test', 'merchant:1', 1, 8, ?, 1, ?, ?)
                """)) {
            ps.setObject(1, refundId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, txId);
            ps.setString(5, sourceType);
            ps.setString(6, "op_" + refundId);
            ps.setString(7, providerRef);
            ps.setLong(8, amount);
            ps.setString(9, status);
            ps.setString(10, stage);
            ps.setObject(11, "SUCCEEDED".equals(status) || "FAILED".equals(status) ? ts : null);
            ps.setObject(12, ts);
            ps.setObject(13, ts);
            ps.executeUpdate();
        }
        insertRefundItemRow(c, tid, refundId, oid, itemId, "ITEM", qty, amount, ts);
        return refundId;
    }

    private UUID insertOfflineCodRefund(
            Connection c, UUID tid, UUID oid, UUID codId, long amount, UUID itemId, int qty, Instant at)
            throws SQLException {
        UUID refundId = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.refunds (
                    id, tenant_id, order_id, cod_collection_id, refund_channel, refund_source_type,
                    operation_key, amount_paise, currency, status, execution_stage, outcome_uncertainty,
                    reason_code, reason, initiated_by, attempts, max_attempts, offline_payout_ref,
                    offline_settled_at, resolved_at, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'BANK_TRANSFER', 'RETURN_OBLIGATION', ?, ?, 'INR', 'SUCCEEDED',
                    'COMPLETED', 'NONE', 'COD_RETURN', 'Offline COD refund', 'merchant:1', 1, 1,
                    'NEFT-7E2-1', ?, ?, 1, ?, ?)
                """)) {
            ps.setObject(1, refundId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, codId);
            ps.setString(5, "op_" + refundId);
            ps.setLong(6, amount);
            ps.setObject(7, ts);
            ps.setObject(8, ts);
            ps.setObject(9, ts);
            ps.setObject(10, ts);
            ps.executeUpdate();
        }
        insertRefundItemRow(c, tid, refundId, oid, itemId, "ITEM", qty, amount, ts);
        return refundId;
    }

    private UUID insertOrderAdjustmentRefund(Connection c, UUID tid, UUID oid, UUID txId, long amount, Instant at)
            throws SQLException {
        UUID refundId = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.refunds (
                    id, tenant_id, order_id, payment_transaction_id, refund_channel, refund_source_type,
                    operation_key, provider_refund_id, amount_paise, currency, status, execution_stage,
                    outcome_uncertainty, reason_code, reason, initiated_by, attempts, max_attempts,
                    resolved_at, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'GATEWAY', 'RETURN_FALLBACK', ?, ?, ?, 'INR', 'SUCCEEDED', 'COMPLETED',
                    'NONE', 'EXCHANGE_FALLBACK', 'Exchange fallback', 'merchant:1', 1, 8, ?, 1, ?, ?)
                """)) {
            ps.setObject(1, refundId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, txId);
            ps.setString(5, "op_" + refundId);
            ps.setString(6, "rfnd_" + refundId.toString().substring(0, 12));
            ps.setLong(7, amount);
            ps.setObject(8, ts);
            ps.setObject(9, ts);
            ps.setObject(10, ts);
            ps.executeUpdate();
        }
        insertRefundItemRow(c, tid, refundId, oid, null, "ORDER_ADJUSTMENT", 0, amount, ts);
        return refundId;
    }

    private void insertRefundItemRow(
            Connection c,
            UUID tid,
            UUID refundId,
            UUID oid,
            UUID itemId,
            String componentType,
            int qty,
            long amount,
            OffsetDateTime ts)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.refund_items (
                    id, tenant_id, refund_id, order_id, order_item_id, component_type,
                    quantity, amount_paise, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, tid);
            ps.setObject(3, refundId);
            ps.setObject(4, oid);
            ps.setObject(5, itemId);
            ps.setString(6, componentType);
            ps.setInt(7, qty);
            ps.setLong(8, amount);
            ps.setObject(9, ts);
            ps.executeUpdate();
        }
    }
}
