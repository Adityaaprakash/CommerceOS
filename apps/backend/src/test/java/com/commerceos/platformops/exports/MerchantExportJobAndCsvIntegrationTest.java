package com.commerceos.platformops.exports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.platformops.internal.analytics.AnalyticsAggregationCoordinator;
import com.commerceos.platformops.internal.analytics.CommerceAnalyticsIngestionService;
import com.commerceos.platformops.internal.exports.ExportCsvReportGenerator;
import com.commerceos.platformops.internal.exports.ExportJobJdbcRepository;
import com.commerceos.platformops.internal.exports.ExportJobProcessor;
import com.commerceos.platformops.internal.exports.ExportJobProcessor.SingleJobOutcome;
import com.commerceos.platformops.internal.exports.ExportJobProcessor.TenantExportBatchOutcome;
import com.commerceos.platformops.internal.exports.ExportJobRecord;
import com.commerceos.platformops.internal.exports.ExportJobStatus;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.ExportLimitExceededException;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hamcrest.Matchers;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Phase 7E.4 integration verification on real PostgreSQL + Redis + S3 ({@code pgsty/silo})
 * covering asynchronous merchant CSV export jobs, formula-safe CSV serialization across all
 * export-producing paths ({@code SALES}, {@code INVENTORY}, {@code TAX}), exact paise/decimal
 * financial reconciliation, worker concurrency &amp; stale-claim fencing, private S3 storage &amp;
 * orphan recovery, {@code FINANCE_EXPORT} + Step-Up MFA enforcement, RLS, and runtime privileges.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class MerchantExportJobAndCsvIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7E4_2mK9x";
    private static final String MIGRATION_PW = "TestMig7E4_5qL4v";
    private static final String RUNTIME_PW = "TestApp7E4_8tR3w";
    private static final String STAFF_PW = "StrongPass#Exp7E4";
    private static final String S3_ACCESS = "cos7e4s3accesskey";
    private static final String S3_SECRET = IsolationTestSupport.randomSecretBase64();
    private static final String EXPORTS_BUCKET = "commerceos-exports-private";
    private static final String QUARANTINE_BUCKET = "commerceos-quarantine";
    private static final String MEDIA_BUCKET = "commerceos-media";
    private static final String SECRET_CUSTOMER_EMAIL = "priya.private@shopper.example";
    private static final String SECRET_CUSTOMER_PHONE = "+919876500099";

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @Container
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    @Container
    static final GenericContainer<?> S3 = IsolationTestSupport.createS3Container(S3_ACCESS, S3_SECRET);

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        String s3Endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        IsolationTestSupport.ensurePrivateBucketsExist(
                s3Endpoint, S3_ACCESS, S3_SECRET, QUARANTINE_BUCKET, MEDIA_BUCKET, EXPORTS_BUCKET);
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
        registry.add("commerceos.exports.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.storage.endpoint", () -> s3Endpoint);
        registry.add("commerceos.storage.region", () -> "ap-south-1");
        registry.add("commerceos.storage.access-key", () -> S3_ACCESS);
        registry.add("commerceos.storage.secret-key", () -> S3_SECRET);
        registry.add("commerceos.storage.quarantine-bucket", () -> QUARANTINE_BUCKET);
        registry.add("commerceos.storage.media-bucket", () -> MEDIA_BUCKET);
        registry.add("commerceos.storage.exports-bucket", () -> EXPORTS_BUCKET);
        registry.add("commerceos.storage.path-style-access", () -> "true");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private ExportJobProcessor exportJobProcessor;

    @Autowired
    private ExportJobJdbcRepository exportJobRepository;

    @Autowired
    private ExportCsvReportGenerator reportGenerator;

    @Autowired
    private CommerceAnalyticsIngestionService ingestionService;

    @Autowired
    private AnalyticsAggregationCoordinator aggregationCoordinator;

    @Autowired
    private StoragePort storagePort;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        String s3Endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        IsolationTestSupport.clearS3Bucket(s3Endpoint, S3_ACCESS, S3_SECRET, EXPORTS_BUCKET);
    }

    @Test
    void generatesFormulaSafeSalesInventoryAndTaxExportsReconcilingFinancialsInPrivateStorage() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("exp.e2e@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();

        Instant day1Utc = Instant.parse("2026-12-15T10:00:00Z");
        Instant day2RefundUtc = Instant.parse("2026-12-16T11:00:00Z");
        seedSalesTaxAndAdversarialInventoryFixtures(kitId, day1Utc, day2RefundUtc);

        // 1. Schedule SALES, INVENTORY, and TAX export jobs asynchronously (202 Accepted, PENDING).
        suite.stepUpMerchant(kitOwner);
        UUID salesJobId = scheduleExport(
                kitOwner,
                kitId,
                "idemp-sales-1",
                Map.of(
                        "type", "SALES",
                        "startDate", "2026-12-15",
                        "endDate", "2026-12-17",
                        "timezone", "Asia/Kolkata"));
        // Idempotent replay returns identical job ID without duplicating rows; different payload -> 409.
        UUID replayedId = scheduleExport(
                kitOwner,
                kitId,
                "idemp-sales-1",
                Map.of(
                        "type", "SALES",
                        "startDate", "2026-12-15",
                        "endDate", "2026-12-17",
                        "timezone", "Asia/Kolkata"));
        assertThat(replayedId).isEqualTo(salesJobId);
        suite.mockMvc()
                .perform(merchantPost(
                                kitOwner,
                                kitId,
                                "/api/v1/merchant/exports",
                                Map.of("type", "INVENTORY", "timezone", "UTC"))
                        .header("Idempotency-Key", "idemp-sales-1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        UUID invJobId =
                scheduleExport(kitOwner, kitId, "idemp-inv-1", Map.of("type", "INVENTORY", "timezone", "Asia/Kolkata"));
        UUID taxJobId = scheduleExport(
                kitOwner,
                kitId,
                "idemp-tax-1",
                Map.of(
                        "type", "TAX",
                        "startDate", "2026-12-15",
                        "endDate", "2026-12-17",
                        "timezone", "Asia/Kolkata"));

        // Verify jobs start PENDING with no downloadable artifact before worker execution.
        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports/" + salesJobId))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.artifactAvailable").value(false))
                .andExpect(jsonPath("$.objectKey").doesNotExist());

        // 2. Worker claims and executes all three jobs outside HTTP request threads.
        TenantExportBatchOutcome batch = exportJobProcessor.processTenantBatch(kitId);
        assertThat(batch.jobsClaimed()).isEqualTo(3);
        assertThat(batch.jobsCompleted()).isEqualTo(3);
        assertThat(batch.jobsFailed()).isZero();

        verifySalesCsvReconcilesWithAnalyticsAndPreservesNegativeNetSales(kitOwner, kitId, salesJobId);
        verifyInventoryCsvNeutralizesAllMandatoryFormulaFixturesAndPreservesBoundaries(kitId, invJobId);
        verifyTaxCsvReconcilesInvoicesCreditNotesExcludesTestAndStripsPii(kitId, taxJobId);
        verifyKeysetPaginationAndFilterValidation(kitOwner, kitId);
    }

    @Test
    void enforcesConcurrentWorkerClaimFencingOrphanCleanupRetryLimitsAndImmediateSecurity() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("exp.sec@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();
        MerchantSessionFixture loomOwner = s.loomcraftOwner();

        verifyImmediateRbacStepUpMfaAndCrossTenantIsolation(s, kitOwner, loomOwner, kitId, loomId);
        verifyConcurrentWorkersAndStaleClaimOrphanCleanup(kitOwner, kitId);
        verifyLimitFailureRollbackAndRuntimePrivileges(kitOwner, kitId);
    }

    private void verifySalesCsvReconcilesWithAnalyticsAndPreservesNegativeNetSales(
            MerchantSessionFixture kitOwner, UUID kitId, UUID salesJobId) throws Exception {
        MvcResult jobRes = suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports/" + salesJobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.artifactAvailable").value(true))
                .andExpect(jsonPath("$.rowCount").value(2))
                .andExpect(jsonPath("$.contentType").value("text/csv; charset=utf-8"))
                .andReturn();
        assertThat(jobRes.getResponse().getContentAsString()).doesNotContain("exports/");

        ExportJobRecord job = findJobInTx(kitId, salesJobId);
        assertAnonymousS3AccessRejected(job.objectKey());

        List<List<String>> rows = readParsedCsvFromS3(job.objectKey());
        assertThat(rows).hasSize(3);
        int netPaiseIdx = rows.getFirst().indexOf("net_sales_paise");
        int netInrIdx = rows.getFirst().indexOf("net_sales_inr");
        int ordersIdx = rows.getFirst().indexOf("eligible_order_count");

        // Day 1 (2026-12-15): +100,000 taxable merchandise; Day 2 (2026-12-16): -25,000 refund-only negative day!
        assertThat(rows.get(1).get(0)).isEqualTo("2026-12-15");
        assertThat(rows.get(1).get(netPaiseIdx)).isEqualTo("100000");
        assertThat(rows.get(1).get(netInrIdx)).isEqualTo("1000.00");
        assertThat(rows.get(2).get(0)).isEqualTo("2026-12-16");
        assertThat(rows.get(2).get(netPaiseIdx)).isEqualTo("-25000");
        assertThat(rows.get(2).get(netInrIdx)).isEqualTo("-250.00");

        long csvNetSum = Long.parseLong(rows.get(1).get(netPaiseIdx))
                + Long.parseLong(rows.get(2).get(netPaiseIdx));
        int csvOrdersSum = Integer.parseInt(rows.get(1).get(ordersIdx))
                + Integer.parseInt(rows.get(2).get(ordersIdx));

        MvcResult analyticsRes = suite.mockMvc()
                .perform(merchantGet(
                        kitOwner,
                        kitId,
                        "/api/v1/merchant/analytics?startDate=2026-12-15&endDate=2026-12-17&timezone=Asia/Kolkata"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode summary = jsonMapper
                .readTree(analyticsRes.getResponse().getContentAsString())
                .path("summary");
        assertThat(csvNetSum).isEqualTo(summary.path("netSalesPaise").asLong()).isEqualTo(75_000L);
        assertThat(csvOrdersSum)
                .isEqualTo(summary.path("eligibleOrderCount").asInt())
                .isEqualTo(1);
    }

    private void verifyInventoryCsvNeutralizesAllMandatoryFormulaFixturesAndPreservesBoundaries(
            UUID kitId, UUID invJobId) {
        ExportJobRecord job = findJobInTx(kitId, invJobId);
        assertThat(job.status()).isEqualTo(ExportJobStatus.READY);
        List<List<String>> rows = readParsedCsvFromS3(job.objectKey());
        assertThat(rows.size()).isGreaterThanOrEqualTo(10);

        int titleIdx = rows.getFirst().indexOf("product_title");
        int skuIdx = rows.getFirst().indexOf("sku");
        int availIdx = rows.getFirst().indexOf("available");

        for (int i = 1; i < rows.size(); i++) {
            List<String> r = rows.get(i);
            assertThat(r).hasSize(18);
            assertThat(Integer.parseInt(r.get(availIdx))).isEqualTo(12);
        }

        List<String> exportedTitles =
                rows.subList(1, rows.size()).stream().map(r -> r.get(titleIdx)).toList();
        List<String> exportedSkus =
                rows.subList(1, rows.size()).stream().map(r -> r.get(skuIdx)).toList();

        assertThat(exportedTitles)
                .contains(
                        "'=SUM(1,2)",
                        "'+1+1",
                        "'-1+2",
                        "'@SUM(1,2)",
                        "'=HYPERLINK(\"https://example.com\",\"example\")",
                        "'  =SUM(1,2)",
                        "'\t+1+1",
                        "'\r\n-1+2, \"Injected\"",
                        "'\uFF1DSUM(1,2)",
                        "कांचीपुरम सिल्क, \"Festive\"\nEdition");
        assertThat(exportedSkus).anyMatch(sku -> sku.equals("SKU-FORMULA-1"));
    }

    private void verifyTaxCsvReconcilesInvoicesCreditNotesExcludesTestAndStripsPii(UUID kitId, UUID taxJobId) {
        ExportJobRecord job = findJobInTx(kitId, taxJobId);
        assertThat(job.status()).isEqualTo(ExportJobStatus.READY);
        byte[] rawBytes = storagePort.readBoundedBytes(
                new StoredObjectRef(StorageBucketPurpose.EXPORTS, job.objectKey()), 1024 * 1024);
        String rawCsv = new String(rawBytes, StandardCharsets.UTF_8);

        assertThat(rawCsv).doesNotContain(SECRET_CUSTOMER_EMAIL);
        assertThat(rawCsv).doesNotContain(SECRET_CUSTOMER_PHONE);
        assertThat(rawCsv).doesNotContain("INV-2627-000099");

        List<List<String>> rows = FormulaSafeCsvSerializer.parseRfc4180Records(rawCsv);
        // 1 merchandise line + 1 ancillary shipping line on INVOICE, plus 1 negative line on CREDIT_NOTE = 3 data rows
        assertThat(rows).hasSize(4);
        int titleIdx = rows.getFirst().indexOf("title");
        int taxableIdx = rows.getFirst().indexOf("signed_taxable_paise");
        int taxIdx = rows.getFirst().indexOf("signed_tax_paise");
        int totalIdx = rows.getFirst().indexOf("signed_total_paise");
        int origInvIdx = rows.getFirst().indexOf("original_invoice_number");

        long netTaxable = 0L;
        long netTax = 0L;
        long netTotal = 0L;
        for (int i = 1; i < rows.size(); i++) {
            List<String> r = rows.get(i);
            assertThat(r).hasSize(36);
            netTaxable += Long.parseLong(r.get(taxableIdx));
            netTax += Long.parseLong(r.get(taxIdx));
            netTotal += Long.parseLong(r.get(totalIdx));
        }
        // Invoice (100,000 + 5,000 taxable = 105,000; 18,000 + 900 tax = 18,900) minus Credit Note (-25,000; -4,500)
        assertThat(netTaxable).isEqualTo(80_000L);
        assertThat(netTax).isEqualTo(14_400L);
        assertThat(netTotal).isEqualTo(94_400L);
        assertThat(rows.get(1).get(titleIdx)).isEqualTo("'=HYPERLINK(\"https://example.com\",\"tax-item\")");
        assertThat(rows.get(3).get(origInvIdx)).isEqualTo("INV-2627-000001");
        assertThat(rows.get(3).get(taxableIdx)).isEqualTo("-25000");
    }

    private void verifyKeysetPaginationAndFilterValidation(MerchantSessionFixture kitOwner, UUID kitId)
            throws Exception {
        MvcResult page1 = suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports?limit=2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        String cursor = jsonMapper
                .readTree(page1.getResponse().getContentAsString())
                .path("nextCursor")
                .asString();
        assertThat(cursor).isNotBlank();

        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports?limit=2&cursor=" + cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false));

        // Cursor bound to unfiltered query cannot be replayed with ?type=SALES filter.
        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports?type=SALES&cursor=" + cursor))
                .andExpect(status().isBadRequest());

        suite.stepUpMerchant(kitOwner);
        // Unsupported type, invalid range, >93d range, unknown JSON field (caller objectKey injection) rejected.
        suite.mockMvc()
                .perform(merchantPost(kitOwner, kitId, "/api/v1/merchant/exports", Map.of("type", "RAW_SQL"))
                        .header("Idempotency-Key", "bad-type-1"))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantPost(
                                kitOwner,
                                kitId,
                                "/api/v1/merchant/exports",
                                Map.of("type", "SALES", "startDate", "2026-12-20", "endDate", "2026-12-10"))
                        .header("Idempotency-Key", "bad-range-1"))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantPost(
                                kitOwner,
                                kitId,
                                "/api/v1/merchant/exports",
                                Map.of("type", "SALES", "startDate", "2026-01-01", "endDate", "2026-06-01"))
                        .header("Idempotency-Key", "bad-range-2"))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantPost(
                                kitOwner,
                                kitId,
                                "/api/v1/merchant/exports",
                                Map.of("type", "INVENTORY", "objectKey", "tenants/evil/override.csv"))
                        .header("Idempotency-Key", "bad-field-1"))
                .andExpect(status().isBadRequest());
    }

    private void verifyImmediateRbacStepUpMfaAndCrossTenantIsolation(
            DualTenantScenario s,
            MerchantSessionFixture kitOwner,
            MerchantSessionFixture loomOwner,
            UUID kitId,
            UUID loomId)
            throws Exception {
        // Missing fresh step-up MFA on newly provisioned staff with FINANCE role -> 403 MFA_STEP_UP_REQUIRED.
        MerchantSessionFixture financeStaff =
                provisionStaffWithMfa(kitOwner, kitId, "fin.7e4@commerceos.test", SystemRole.FINANCE, List.of());
        MerchantSessionFixture plainManager =
                provisionStaffWithMfa(kitOwner, kitId, "mgr.7e4@commerceos.test", SystemRole.MANAGER, List.of());
        MerchantSessionFixture grantedManager = provisionStaffWithMfa(
                kitOwner, kitId, "mgr.fin.7e4@commerceos.test", SystemRole.MANAGER, List.of("FINANCE_EXPORT"));

        expireStepUpTimestamp(financeStaff.userId());
        suite.mockMvc()
                .perform(merchantPost(financeStaff, kitId, "/api/v1/merchant/exports", Map.of("type", "INVENTORY"))
                        .header("Idempotency-Key", "no-stepup-1"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        // Plain MANAGER without FINANCE_EXPORT rejected even AFTER completing fresh step-up MFA.
        suite.stepUpMerchant(plainManager);
        suite.mockMvc()
                .perform(merchantPost(plainManager, kitId, "/api/v1/merchant/exports", Map.of("type", "INVENTORY"))
                        .header("Idempotency-Key", "plain-mgr-1"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(plainManager, kitId, "/api/v1/merchant/exports"))
                .andExpect(status().isForbidden());

        // FINANCE and MANAGER+FINANCE_EXPORT succeed after fresh step-up MFA.
        suite.stepUpMerchant(financeStaff);
        UUID kitJobId = scheduleExport(financeStaff, kitId, "fin-ok-1", Map.of("type", "INVENTORY", "timezone", "UTC"));
        suite.stepUpMerchant(grantedManager);
        scheduleExport(grantedManager, kitId, "mgr-ok-1", Map.of("type", "INVENTORY", "timezone", "UTC"));

        // Cross-tenant IDOR: Loomcraft OWNER cannot view or list Kitroom export jobs.
        suite.mockMvc()
                .perform(merchantGet(loomOwner, loomId, "/api/v1/merchant/exports/" + kitJobId))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(merchantGet(loomOwner, kitId, "/api/v1/merchant/exports/" + kitJobId))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(loomOwner, loomId, "/api/v1/merchant/exports"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());

        // Shopper and unauthenticated callers rejected.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/exports")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString()))
                .andExpect(status().isUnauthorized());
        suite.mockMvc()
                .perform(get("/api/v1/merchant/exports")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .cookie(s.kitroomShopper().sessionCookie())
                        .header("X-Tenant-Id", kitId.toString()))
                .andExpect(status().isForbidden());
    }

    private void verifyConcurrentWorkersAndStaleClaimOrphanCleanup(MerchantSessionFixture kitOwner, UUID kitId)
            throws Exception {
        suite.stepUpMerchant(kitOwner);
        UUID j1 = scheduleExport(kitOwner, kitId, "conc-1", Map.of("type", "INVENTORY"));
        UUID j2 = scheduleExport(kitOwner, kitId, "conc-2", Map.of("type", "INVENTORY"));

        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<TenantExportBatchOutcome> workerTask = () -> {
                readyLatch.countDown();
                assertThat(startLatch.await(10, TimeUnit.SECONDS)).isTrue();
                return exportJobProcessor.processTenantBatch(kitId);
            };
            Future<TenantExportBatchOutcome> f1 = pool.submit(workerTask);
            Future<TenantExportBatchOutcome> f2 = pool.submit(workerTask);
            assertThat(readyLatch.await(10, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            int totalCompleted = f1.get(20, TimeUnit.SECONDS).jobsCompleted()
                    + f2.get(20, TimeUnit.SECONDS).jobsCompleted();
            // Includes two jobs scheduled earlier in this scenario (FINANCE and MANAGER grants).
            assertThat(totalCompleted).isEqualTo(4);
            assertThat(findJobInTx(kitId, j1).status()).isEqualTo(ExportJobStatus.READY);
            assertThat(findJobInTx(kitId, j2).status()).isEqualTo(ExportJobStatus.READY);
        } finally {
            pool.shutdownNow();
        }

        // Stale claim fencing: Worker A claims attempt-1, lease expires, Worker B claims attempt-2 & completes,
        // then delayed Worker A runs executeClaimedJob -> fenced out and cleans up its orphan attempt-1 object!
        UUID fencedJobId = scheduleExport(kitOwner, kitId, "stale-fence-1", Map.of("type", "INVENTORY"));
        Instant past = Instant.now().minusSeconds(120);
        tenantTxExecutor.executeInTenantTransaction(kitId, () -> {
            jdbcClient
                    .sql("UPDATE public.export_jobs SET next_attempt_at = now() - interval '10 minutes' WHERE id = :id")
                    .param("id", fencedJobId)
                    .update();
            return null;
        });
        ExportJobRecord staleClaim = tenantTxExecutor.executeInTenantTransaction(
                kitId,
                () -> exportJobRepository
                        .claimDueJobs(kitId, 3, 1, past.plusSeconds(10), past)
                        .getFirst());
        assertThat(staleClaim.attemptCount()).isEqualTo(1);

        TenantExportBatchOutcome reclaimed = exportJobProcessor.processTenantBatch(kitId);
        assertThat(reclaimed.jobsCompleted()).isEqualTo(1);
        ExportJobRecord afterWorkerB = findJobInTx(kitId, fencedJobId);
        assertThat(afterWorkerB.status()).isEqualTo(ExportJobStatus.READY);
        assertThat(afterWorkerB.attemptCount()).isEqualTo(2);
        assertThat(afterWorkerB.objectKey()).contains("/attempt-2/");

        SingleJobOutcome staleOutcome = exportJobProcessor.executeClaimedJob(staleClaim);
        assertThat(staleOutcome).isEqualTo(SingleJobOutcome.STALE_IGNORED);

        ExportJobRecord finalState = findJobInTx(kitId, fencedJobId);
        assertThat(finalState.objectKey()).isEqualTo(afterWorkerB.objectKey());
        assertThat(storagePort.headObject(new StoredObjectRef(StorageBucketPurpose.EXPORTS, finalState.objectKey())))
                .isPresent();
        String staleAttempt1Key = ExportJobProcessor.deriveAttemptScopedObjectKey(
                kitId, fencedJobId, 1, ExportJobProcessor.deriveSafeFileName(staleClaim));
        assertThat(storagePort.headObject(new StoredObjectRef(StorageBucketPurpose.EXPORTS, staleAttempt1Key)))
                .isEmpty();
    }

    private void verifyLimitFailureRollbackAndRuntimePrivileges(MerchantSessionFixture kitOwner, UUID kitId)
            throws Exception {
        // Seed 2 inventory rows and verify report generator row/size limit enforcement + RETRY_PENDING recovery.
        seedSingleInventoryRow(kitId, "SKU-LIM-1", "Limit Item 1", 5);
        seedSingleInventoryRow(kitId, "SKU-LIM-2", "Limit Item 2", 5);
        suite.stepUpMerchant(kitOwner);
        UUID limitJobId = scheduleExport(kitOwner, kitId, "lim-fail-1", Map.of("type", "INVENTORY"));
        ExportJobRecord pendingJob = findJobInTx(kitId, limitJobId);
        assertThatThrownBy(() -> reportGenerator.generate(pendingJob, Instant.now(), 1, 65_536L))
                .isInstanceOf(ExportLimitExceededException.class)
                .satisfies(ex -> assertThat(((ExportLimitExceededException) ex).errorCode())
                        .isEqualTo("ROW_LIMIT_EXCEEDED"));
        assertThatThrownBy(() -> reportGenerator.generate(pendingJob, Instant.now(), 100, 120L))
                .isInstanceOf(ExportLimitExceededException.class)
                .satisfies(ex -> assertThat(((ExportLimitExceededException) ex).errorCode())
                        .isEqualTo("SIZE_LIMIT_EXCEEDED"));

        // RETRY_PENDING job is claimed on retry window, clears transient safe_error, and reaches READY.
        UUID retryJobId = scheduleExport(kitOwner, kitId, "retry-ok-1", Map.of("type", "INVENTORY"));
        tenantTxExecutor.executeInTenantTransaction(kitId, () -> {
            jdbcClient.sql("""
                            UPDATE public.export_jobs
                            SET status = 'RETRY_PENDING', attempt_count = 1,
                                next_attempt_at = now() - interval '2 seconds', safe_error = 'STORAGE_UNAVAILABLE'
                            WHERE tenant_id = :tid AND id = :id
                            """).param("tid", kitId).param("id", retryJobId).update();
            return null;
        });
        // Hold limitJobId in future next_attempt_at so retryJobId runs alone first.
        tenantTxExecutor.executeInTenantTransaction(kitId, () -> {
            jdbcClient
                    .sql("UPDATE public.export_jobs SET next_attempt_at = now() + interval '1 hour' WHERE id = :id")
                    .param("id", limitJobId)
                    .update();
            return null;
        });
        assertThat(exportJobProcessor.processTenantBatch(kitId).jobsCompleted()).isEqualTo(1);
        ExportJobRecord recovered = findJobInTx(kitId, retryJobId);
        assertThat(recovered.status()).isEqualTo(ExportJobStatus.READY);
        assertThat(recovered.attemptCount()).isEqualTo(2);
        assertThat(recovered.safeError()).isNull();
        // Verify transaction rollback leaves zero persisted export job.
        UUID rolledBackId = UUID.randomUUID();
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(kitId, () -> {
                    jdbcClient
                            .sql("""
                                    INSERT INTO public.export_jobs (
                                        id, tenant_id, requester_id, type, filters, timezone, status,
                                        idempotency_key_hash, request_hash, attempt_count, next_attempt_at,
                                        artifact_cleanup_status, requested_at, updated_at, version
                                    ) VALUES (
                                        :id, :tid, :req, 'INVENTORY', '{}'::jsonb, 'UTC', 'PENDING',
                                        repeat('9', 64), repeat('8', 64), 0, now(), 'NOT_APPLICABLE', now(), now(), 1
                                    )
                                    """)
                            .param("id", rolledBackId)
                            .param("tid", kitId)
                            .param("req", kitOwner.userId())
                            .update();
                    throw new IllegalStateException("Simulated export TX rollback");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(tenantTxExecutor.executeInTenantReadOnlyTransaction(
                        kitId, () -> exportJobRepository.findById(kitId, rolledBackId)))
                .isEmpty();

        // Exhausted lease transitions cleanly to FAILED (LEASE_EXPIRED_MAX_ATTEMPTS) with artifactAvailable=false.
        Instant expiredLease = Instant.now().minusSeconds(60);
        tenantTxExecutor.executeInTenantTransaction(kitId, () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.export_jobs
                            SET status = 'PROCESSING', claim_token = :tok, lease_until = :lease, attempt_count = 3
                            WHERE tenant_id = :tid AND id = :id
                            """)
                    .param("tok", UUID.randomUUID())
                    .param("lease", OffsetDateTime.ofInstant(expiredLease, ZoneOffset.UTC))
                    .param("tid", kitId)
                    .param("id", limitJobId)
                    .update();
            return null;
        });
        TenantExportBatchOutcome exhaustedOut = exportJobProcessor.processTenantBatch(kitId);
        assertThat(exhaustedOut.jobsFailed()).isEqualTo(1);
        ExportJobRecord failedJob = findJobInTx(kitId, limitJobId);
        assertThat(failedJob.status()).isEqualTo(ExportJobStatus.FAILED);
        assertThat(failedJob.safeError()).isEqualTo("LEASE_EXPIRED_MAX_ATTEMPTS");
        assertThat(failedJob.objectKey()).isNull();

        // Runtime app_runtime role cannot DELETE or TRUNCATE export_jobs.
        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, kitId, conn -> {
            assertThatThrownBy(() -> {
                        try (Statement st = conn.createStatement()) {
                            st.execute("DELETE FROM public.export_jobs");
                        }
                    })
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> {
                        try (Statement st = conn.createStatement()) {
                            st.execute("TRUNCATE TABLE public.export_jobs");
                        }
                    })
                    .isInstanceOf(SQLException.class);
            return null;
        });
    }

    private UUID scheduleExport(
            MerchantSessionFixture actor, UUID tenantId, String idempotencyKey, Map<String, Object> body)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(merchantPost(actor, tenantId, "/api/v1/merchant/exports", body)
                        .header("Idempotency-Key", idempotencyKey))
                .andExpect(status().isAccepted())
                .andExpect(header().exists("Location"))
                .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")))
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private MerchantSessionFixture provisionStaffWithMfa(
            MerchantSessionFixture owner, UUID tenantId, String email, SystemRole role, List<String> extraPerms)
            throws Exception {
        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture staff = suite.registerAndVerifyMerchant(email, STAFF_PW, "Export Staff");
        staff = suite.enrollMfa(staff);
        suite.inviteAndAccept(owner, tenantId, email, role, extraPerms, staff);
        return suite.stepUpMerchant(staff);
    }

    private void expireStepUpTimestamp(UUID merchantUserId) throws SQLException {
        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE public.merchant_sessions SET mfa_verified_at = now() - interval '25 minutes' WHERE merchant_user_id = ?")) {
                ps.setObject(1, merchantUserId);
                ps.executeUpdate();
            }
        }
    }

    private ExportJobRecord findJobInTx(UUID tenantId, UUID jobId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> exportJobRepository.findById(tenantId, jobId).orElseThrow());
    }

    private List<List<String>> readParsedCsvFromS3(String objectKey) {
        byte[] bytes = storagePort.readBoundedBytes(
                new StoredObjectRef(StorageBucketPurpose.EXPORTS, objectKey), 2 * 1024 * 1024);
        return FormulaSafeCsvSerializer.parseRfc4180Records(new String(bytes, StandardCharsets.UTF_8));
    }

    private static void assertAnonymousS3AccessRejected(String objectKey) throws Exception {
        String s3Url = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000) + "/" + EXPORTS_BUCKET + "/" + objectKey;
        HttpClient client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(s3Url)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).isIn(401, 403);
    }

    private MockHttpServletRequestBuilder merchantGet(MerchantSessionFixture session, UUID tenantId, String path) {
        return get(path)
                .cookie(session.sessionCookie())
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString());
    }

    private MockHttpServletRequestBuilder merchantPost(
            MerchantSessionFixture session, UUID tenantId, String path, Object body) {
        return post(path)
                .cookie(session.sessionCookie())
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", session.csrfToken())
                .header("X-Tenant-Id", tenantId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
    }

    private void seedSalesTaxAndAdversarialInventoryFixtures(UUID tenantId, Instant day1Utc, Instant day2RefundUtc)
            throws SQLException {
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID txId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        UUID testOrderId = UUID.randomUUID();

        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tenantId.toString());
                ps.execute();
            }
            insertProdAndTestOrdersWithInvoices(c, tenantId, orderId, itemId, testOrderId, day1Utc, day2RefundUtc);
            insertPaymentAndPartialRefund(c, tenantId, orderId, itemId, txId, refundId, day1Utc, day2RefundUtc);
            seedAdversarialInventoryRows(c, tenantId);
            c.commit();
        }

        ingestOutboxFact(
                tenantId, "Order", orderId, "orders.confirmed.v1", "{\"orderId\":\"" + orderId + "\"}", day1Utc);
        ingestOutboxFact(
                tenantId,
                "Order",
                orderId,
                "payments.captured.v1",
                "{\"orderId\":\"" + orderId + "\",\"paymentTransactionId\":\"" + txId + "\"}",
                day1Utc);
        ingestOutboxFact(
                tenantId,
                "Order",
                orderId,
                "payments.refund_succeeded.v1",
                "{\"orderId\":\"" + orderId + "\",\"refundId\":\"" + refundId + "\"}",
                day2RefundUtc);
        ingestOutboxFact(
                tenantId,
                "Order",
                testOrderId,
                "orders.confirmed.v1",
                "{\"orderId\":\"" + testOrderId + "\"}",
                day1Utc);
        aggregationCoordinator.runForTenant(tenantId);
    }

    private static void insertProdAndTestOrdersWithInvoices(
            Connection c, UUID tid, UUID orderId, UUID itemId, UUID testOrderId, Instant day1Utc, Instant day2RefundUtc)
            throws SQLException {
        OffsetDateTime t1 = OffsetDateTime.ofInstant(day1Utc, ZoneOffset.UTC);
        OffsetDateTime t2 = OffsetDateTime.ofInstant(day2RefundUtc, ZoneOffset.UTC);
        String contactJson =
                "{\"email\":\"" + SECRET_CUSTOMER_EMAIL + "\",\"phone\":\"" + SECRET_CUSTOMER_PHONE + "\"}";

        insertOrderRow(
                c,
                tid,
                orderId,
                "ORD-2026-74001",
                false,
                "CONFIRMED",
                contactJson,
                100_000L,
                5_000L,
                18_900L,
                123_900L,
                t1);
        insertOrderItemRow(c, tid, orderId, itemId, 4, 100_000L, 18_000L, 118_000L, t1);

        // Pending payment order and is_test order (both excluded from SALES; is_test invoice excluded from TAX).
        UUID pendingId = UUID.randomUUID();
        insertOrderRow(
                c,
                tid,
                pendingId,
                "ORD-2026-74002",
                false,
                "PENDING_PAYMENT",
                contactJson,
                50_000L,
                0L,
                9_000L,
                59_000L,
                t1);
        insertOrderRow(
                c,
                tid,
                testOrderId,
                "ORD-2026-74003",
                true,
                "CONFIRMED",
                contactJson,
                80_000L,
                0L,
                14_400L,
                94_400L,
                t1);

        UUID invoiceId = UUID.randomUUID();
        UUID creditNoteId = UUID.randomUUID();
        String invSnap = "{\"orderDisplayNumber\":\"ORD-2026-74001\",\"placeOfSupplyStateCode\":\"KA\","
                + "\"supplyType\":\"INTRA_STATE\",\"seller\":{\"legalName\":\"Kitroom Retail\",\"gstin\":\"29AABCU9603R1ZM\",\"registeredStateCode\":\"KA\"},"
                + "\"billingAddress\":{\"recipientName\":\"Secret Buyer\",\"phone\":\"" + SECRET_CUSTOMER_PHONE
                + "\"}}";
        insertInvoiceRow(
                c,
                tid,
                invoiceId,
                orderId,
                "INVOICE",
                "TAX_INVOICE",
                null,
                "INV-2627-000001",
                100_000L,
                5_000L,
                105_000L,
                9_450L,
                9_450L,
                18_900L,
                123_900L,
                invSnap,
                t1);
        insertInvoiceItemRow(
                c,
                tid,
                invoiceId,
                orderId,
                itemId,
                4,
                "+SKU-TAX-1",
                "=HYPERLINK(\"https://example.com\",\"tax-item\")",
                100_000L,
                9_000L,
                9_000L,
                18_000L,
                118_000L,
                t1);

        insertInvoiceRow(
                c,
                tid,
                creditNoteId,
                orderId,
                "CREDIT_NOTE",
                "CREDIT_NOTE",
                invoiceId,
                "CN-2627-000001",
                25_000L,
                0L,
                25_000L,
                2_250L,
                2_250L,
                4_500L,
                29_500L,
                invSnap,
                t2);
        insertInvoiceItemRow(
                c,
                tid,
                creditNoteId,
                orderId,
                itemId,
                1,
                "+SKU-TAX-1",
                "Credit Note Item",
                25_000L,
                2_250L,
                2_250L,
                4_500L,
                29_500L,
                t2);

        insertInvoiceRow(
                c,
                tid,
                UUID.randomUUID(),
                testOrderId,
                "INVOICE",
                "TAX_INVOICE",
                null,
                "INV-2627-000099",
                80_000L,
                0L,
                80_000L,
                7_200L,
                7_200L,
                14_400L,
                94_400L,
                invSnap,
                t1);
    }

    private static void insertOrderRow(
            Connection c,
            UUID tid,
            UUID oid,
            String displayNo,
            boolean isTest,
            String status,
            String contactJson,
            long sub,
            long ship,
            long tax,
            long grand,
            OffsetDateTime ts)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.orders (
                    id, tenant_id, display_number, payment_method, is_test, historical_customer_excluded,
                    contact_snapshot, address_snapshot, policy_snapshot, currency,
                    subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise,
                    taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise,
                    status, exception_flag, confirmed_at, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, 'PREPAID', ?, false, cast(? as jsonb), '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR',
                    ?, 0, ?, 0, 0, ?, ?, ?, 0, 0, ?, ?, ?, false, ?, 1, ?, ?
                )
                """)) {
            ps.setObject(1, oid);
            ps.setObject(2, tid);
            ps.setString(3, displayNo);
            ps.setBoolean(4, isTest);
            ps.setString(5, contactJson);
            ps.setLong(6, sub);
            ps.setLong(7, ship);
            ps.setLong(8, sub + ship);
            ps.setLong(9, tax / 2);
            ps.setLong(10, tax - (tax / 2));
            ps.setLong(11, tax);
            ps.setLong(12, grand);
            ps.setString(13, status);
            ps.setObject(14, "CONFIRMED".equals(status) ? ts : null);
            ps.setObject(15, ts);
            ps.setObject(16, ts);
            ps.executeUpdate();
        }
    }

    private static void insertOrderItemRow(
            Connection c,
            UUID tid,
            UUID oid,
            UUID itemId,
            int qty,
            long taxable,
            long tax,
            long total,
            OffsetDateTime ts)
            throws SQLException {
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.products (
                    id, tenant_id, title, slug, status, tax_class, hsn_code,
                    country_of_origin, cod_allowed, version, created_at, updated_at
                ) VALUES (?, ?, 'Taxable Tee', ?, 'DRAFT', 'STANDARD', '610910', 'IN', true, 1, ?, ?)
                """)) {
            ps.setObject(1, prodId);
            ps.setObject(2, tid);
            ps.setString(3, "tax-tee-" + prodId.toString().substring(0, 8));
            ps.setObject(4, ts);
            ps.setObject(5, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.product_variants (
                    id, tenant_id, product_id, sku, option_signature, price_paise,
                    currency, active, weight_g, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'DEFAULT', ?, 'INR', true, 250, 1, ?, ?)
                """)) {
            ps.setObject(1, varId);
            ps.setObject(2, tid);
            ps.setObject(3, prodId);
            ps.setString(4, "SKU-ORD-" + varId.toString().substring(0, 6).toUpperCase(java.util.Locale.ROOT));
            ps.setLong(5, taxable / qty);
            ps.setObject(6, ts);
            ps.setObject(7, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.order_items (
                    id, tenant_id, order_id, product_id, variant_id, cart_line_id, product_slug_snapshot,
                    sku_snapshot, title_snapshot, option_signature_snapshot, options_snapshot, hsn_code,
                    tax_class, gst_rate_bps, cod_allowed_snapshot, ordered_qty, unit_price_paise,
                    addon_unit_total_paise, configured_unit_price_paise, addon_total_paise,
                    line_subtotal_paise, discount_paise, taxable_paise, cgst_paise, sgst_paise,
                    utgst_paise, igst_paise, shipping_paise, line_total_paise, has_addons, created_at
                ) VALUES (
                    ?, ?, ?, ?, ?, ?, 'tax-tee', 'SKU-ORD', 'Taxable Tee', 'DEFAULT', '{}'::jsonb, '610910',
                    'STANDARD', 1800, true, ?, ?, 0, ?, 0, ?, 0, ?, ?, ?, 0, 0, 0, ?, false, ?
                )
                """)) {
            ps.setObject(1, itemId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, prodId);
            ps.setObject(5, varId);
            ps.setObject(6, UUID.randomUUID());
            ps.setInt(7, qty);
            ps.setLong(8, taxable / qty);
            ps.setLong(9, taxable / qty);
            ps.setLong(10, taxable);
            ps.setLong(11, taxable);
            ps.setLong(12, tax / 2);
            ps.setLong(13, tax - (tax / 2));
            ps.setLong(14, total);
            ps.setObject(15, ts);
            ps.executeUpdate();
        }
    }

    private static void insertInvoiceRow(
            Connection c,
            UUID tid,
            UUID invId,
            UUID oid,
            String type,
            String docKind,
            UUID origInvId,
            String invNo,
            long sub,
            long ship,
            long taxable,
            long cgst,
            long sgst,
            long tax,
            long grand,
            String snapJson,
            OffsetDateTime ts)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.invoices (
                    id, tenant_id, order_id, type, document_kind, original_invoice_id, fiscal_series,
                    invoice_number, currency, subtotal_paise, discount_paise, shipping_paise,
                    shipping_discount_paise, cod_fee_paise, taxable_paise, cgst_paise, sgst_paise,
                    utgst_paise, igst_paise, tax_paise, grand_total_paise, snapshot, issued_by,
                    issued_at, pdf_status, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, ?, ?, '2026-27', ?, 'INR', ?, 0, ?, 0, 0, ?, ?, ?, 0, 0, ?, ?,
                    cast(? as jsonb), 'system', ?, 'PENDING', 1, ?, ?
                )
                """)) {
            ps.setObject(1, invId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setString(4, type);
            ps.setString(5, docKind);
            ps.setObject(6, origInvId);
            ps.setString(7, invNo);
            ps.setLong(8, sub);
            ps.setLong(9, ship);
            ps.setLong(10, taxable);
            ps.setLong(11, cgst);
            ps.setLong(12, sgst);
            ps.setLong(13, tax);
            ps.setLong(14, grand);
            ps.setString(15, snapJson);
            ps.setObject(16, ts);
            ps.setObject(17, ts);
            ps.setObject(18, ts);
            ps.executeUpdate();
        }
    }

    private static void insertInvoiceItemRow(
            Connection c,
            UUID tid,
            UUID invId,
            UUID oid,
            UUID orderItemId,
            int qty,
            String sku,
            String title,
            long taxable,
            long cgst,
            long sgst,
            long tax,
            long total,
            OffsetDateTime ts)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.invoice_items (
                    id, tenant_id, invoice_id, order_id, order_item_id, quantity, sku_snapshot,
                    title_snapshot, hsn_code, tax_class, gst_rate_bps, subtotal_paise, discount_paise,
                    taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise,
                    line_total_paise, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, '610910', 'STANDARD', 1800, ?, 0, ?, ?, ?, 0, 0, ?, ?, ?)
                """)) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, tid);
            ps.setObject(3, invId);
            ps.setObject(4, oid);
            ps.setObject(5, orderItemId);
            ps.setInt(6, qty);
            ps.setString(7, sku);
            ps.setString(8, title);
            ps.setLong(9, taxable);
            ps.setLong(10, taxable);
            ps.setLong(11, cgst);
            ps.setLong(12, sgst);
            ps.setLong(13, tax);
            ps.setLong(14, total);
            ps.setObject(15, ts);
            ps.executeUpdate();
        }
    }

    private static void insertPaymentAndPartialRefund(
            Connection c,
            UUID tid,
            UUID oid,
            UUID itemId,
            UUID txId,
            UUID refundId,
            Instant day1Utc,
            Instant day2RefundUtc)
            throws SQLException {
        UUID connId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        String connRef = "pconn_7e4_" + connId.toString().substring(0, 8);
        OffsetDateTime t1 = OffsetDateTime.ofInstant(day1Utc, ZoneOffset.UTC);
        OffsetDateTime t2 = OffsetDateTime.ofInstant(day2RefundUtc, ZoneOffset.UTC);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.payment_connections (
                    id, tenant_id, connection_ref, provider, mode, external_account_id,
                    key_id_masked, encrypted_credentials, encryption_key_id, credential_version,
                    status, validation_status, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, 'RAZORPAY', 'TEST', 'acc_7e4', 'rzp_test_****',
                    'env:v1:kek-v1:cipher', 'kek-v1', 1, 'ACTIVE', 'VERIFIED', 1, ?, ?
                )
                """)) {
            ps.setObject(1, connId);
            ps.setObject(2, tid);
            ps.setString(3, connRef);
            ps.setObject(4, t1);
            ps.setObject(5, t1);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.payment_attempts (
                    id, tenant_id, order_id, connection_id, connection_ref, credential_version,
                    provider, mode, expected_external_account_id, attempt_number,
                    local_operation_key, request_hash, state, outcome_uncertainty,
                    expected_amount_paise, currency, expires_at, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, ?, 1, 'RAZORPAY', 'TEST', 'acc_7e4', 1, ?, repeat('a', 64),
                    'CAPTURED', 'NONE', 123900, 'INR', ?, 1, ?, ?
                )
                """)) {
            ps.setObject(1, attemptId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, connId);
            ps.setString(5, connRef);
            ps.setString(6, "op_" + attemptId.toString().substring(0, 12));
            ps.setObject(7, t1.plusMinutes(15));
            ps.setObject(8, t1);
            ps.setObject(9, t1);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.payment_transactions (
                    id, tenant_id, order_id, attempt_id, connection_id, expected_external_account_id,
                    mode, provider, provider_order_id, provider_payment_id, type, amount_paise,
                    currency, provider_state, signature_verified, authoritative_source,
                    commercial_status, occurred_at, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, ?, 'acc_7e4', 'TEST', 'RAZORPAY', 'order_7e4_1', 'pay_7e4_1', 'CAPTURE',
                    123900, 'INR', 'captured', true, 'WEBHOOK', 'CONFIRMED_ORDER', ?, 1, ?, ?
                )
                """)) {
            ps.setObject(1, txId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, attemptId);
            ps.setObject(5, connId);
            ps.setObject(6, t1);
            ps.setObject(7, t1);
            ps.setObject(8, t1);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.refunds (
                    id, tenant_id, order_id, payment_transaction_id, refund_channel, refund_source_type,
                    operation_key, provider_refund_id, amount_paise, currency, status, execution_stage,
                    outcome_uncertainty, reason_code, reason, initiated_by, attempts, max_attempts,
                    resolved_at, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, 'GATEWAY', 'RETURN_OBLIGATION', ?, ?, 29500, 'INR', 'SUCCEEDED',
                    'COMPLETED', 'NONE', 'RETURN', 'Export test refund', 'merchant:1', 1, 8, ?, 1, ?, ?
                )
                """)) {
            ps.setObject(1, refundId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, txId);
            ps.setString(5, "op_7e4_" + refundId);
            ps.setString(6, "rfnd_7e4_" + refundId.toString().substring(0, 8));
            ps.setObject(7, t2);
            ps.setObject(8, t2);
            ps.setObject(9, t2);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.refund_items (
                    id, tenant_id, refund_id, order_id, order_item_id,
                    component_type, quantity, amount_paise, created_at
                ) VALUES (?, ?, ?, ?, ?, 'ITEM', 1, 29500, ?)
                """)) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, tid);
            ps.setObject(3, refundId);
            ps.setObject(4, oid);
            ps.setObject(5, itemId);
            ps.setObject(6, t2);
            ps.executeUpdate();
        }
    }

    private static void seedAdversarialInventoryRows(Connection c, UUID tid) throws SQLException {
        UUID locId = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.stock_locations (
                    id, tenant_id, code, name, address_line1, city, state_code, postal_code, country_code,
                    active, version, created_at, updated_at
                ) VALUES (
                    ?, ?, 'wh-blr-1', '=WarehouseMain', '12 MG Road',
                    'Bengaluru', 'KA', '560001', 'IN', true, 1, ?, ?
                )
                """)) {
            ps.setObject(1, locId);
            ps.setObject(2, tid);
            ps.setObject(3, ts);
            ps.setObject(4, ts);
            ps.executeUpdate();
        }
        List<String> titles = List.of(
                "=SUM(1,2)",
                "+1+1",
                "-1+2",
                "@SUM(1,2)",
                "=HYPERLINK(\"https://example.com\",\"example\")",
                "  =SUM(1,2)",
                "\t+1+1",
                "\r\n-1+2, \"Injected\"",
                "\uFF1DSUM(1,2)",
                "कांचीपुरम सिल्क, \"Festive\"\nEdition");
        for (int i = 0; i < titles.size(); i++) {
            String sku = (i == 0) ? "SKU-FORMULA-1" : "SKU-SAFE-" + i;
            insertInventoryProductVariantRow(c, tid, locId, sku, titles.get(i), 15, 2, 1, ts.plusSeconds(i));
        }
    }

    private void seedSingleInventoryRow(UUID tid, String sku, String title, int onHand) throws SQLException {
        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tid.toString());
                ps.execute();
            }
            OffsetDateTime ts = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(2);
            UUID locId = findOrCreateActiveLocation(c, tid, ts);
            insertInventoryProductVariantRow(c, tid, locId, sku, title, onHand, 0, 0, ts);
            c.commit();
        }
    }

    private static UUID findOrCreateActiveLocation(Connection c, UUID tid, OffsetDateTime ts) throws SQLException {
        try (PreparedStatement ps =
                c.prepareStatement("SELECT id FROM public.stock_locations WHERE tenant_id = ? AND active = true")) {
            ps.setObject(1, tid);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getObject(1, UUID.class);
                }
            }
        }
        UUID locId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.stock_locations (
                    id, tenant_id, code, name, address_line1, city, state_code, postal_code, country_code,
                    active, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, 'Secondary Loc', '12 MG Road',
                    'Bengaluru', 'KA', '560001', 'IN', true, 1, ?, ?
                )
                """)) {
            ps.setObject(1, locId);
            ps.setObject(2, tid);
            ps.setString(3, "loc-" + locId.toString().substring(0, 6));
            ps.setObject(4, ts);
            ps.setObject(5, ts);
            ps.executeUpdate();
        }
        return locId;
    }

    private static void insertInventoryProductVariantRow(
            Connection c,
            UUID tid,
            UUID locId,
            String sku,
            String title,
            int onHand,
            int reserved,
            int allocated,
            OffsetDateTime ts)
            throws SQLException {
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.products (
                    id, tenant_id, title, slug, status, tax_class,
                    country_of_origin, cod_allowed, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'DRAFT', 'STANDARD', 'IN', true, 1, ?, ?)
                """)) {
            ps.setObject(1, prodId);
            ps.setObject(2, tid);
            ps.setString(3, title);
            ps.setString(4, "inv-prod-" + prodId.toString().substring(0, 8));
            ps.setObject(5, ts);
            ps.setObject(6, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.product_variants (
                    id, tenant_id, product_id, sku, option_signature, price_paise,
                    currency, active, weight_g, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'DEFAULT', 49900, 'INR', true, 200, 1, ?, ?)
                """)) {
            ps.setObject(1, varId);
            ps.setObject(2, tid);
            ps.setObject(3, prodId);
            ps.setString(4, sku);
            ps.setObject(5, ts);
            ps.setObject(6, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.inventory_items (
                    id, tenant_id, variant_id, location_id, on_hand, reserved, allocated, quarantine,
                    threshold, low_stock_alert_active, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, 5, false, 1, ?, ?)
                """)) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, tid);
            ps.setObject(3, varId);
            ps.setObject(4, locId);
            ps.setInt(5, onHand);
            ps.setInt(6, reserved);
            ps.setInt(7, allocated);
            ps.setObject(8, ts);
            ps.setObject(9, ts);
            ps.executeUpdate();
        }
    }

    private void ingestOutboxFact(
            UUID tenantId, String aggType, UUID aggId, String eventType, String payloadJson, Instant occurredAt) {
        OutboxClaim claim = new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantId,
                UUID.randomUUID(),
                aggType,
                aggId.toString(),
                1L,
                eventType,
                1,
                payloadJson,
                0,
                5,
                UUID.randomUUID(),
                occurredAt.plusSeconds(30),
                "ALL");
        ingestionService.ingestOutboxClaim(claim);
    }
}
