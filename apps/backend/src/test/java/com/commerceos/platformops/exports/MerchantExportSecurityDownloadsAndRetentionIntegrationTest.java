package com.commerceos.platformops.exports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.commerceos.CommerceOsApplication;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.CustomerDtos.SubmitPrivacyRequest;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.customers.domain.PrivacyRequestType;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.PlatformSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.platformops.api.web.MerchantExportController;
import com.commerceos.platformops.application.MerchantExportService;
import com.commerceos.platformops.internal.exports.ExportArtifactCleanupStatus;
import com.commerceos.platformops.internal.exports.ExportArtifactRetentionService;
import com.commerceos.platformops.internal.exports.ExportJobJdbcRepository;
import com.commerceos.platformops.internal.exports.ExportJobProcessor;
import com.commerceos.platformops.internal.exports.ExportJobRecord;
import com.commerceos.platformops.internal.exports.ExportJobStatus;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer;
import com.commerceos.platformops.internal.retention.RetentionCoordinator;
import com.commerceos.platformops.internal.storage.S3StorageAdapter;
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
import java.security.MessageDigest;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
 * Full-stack Phase 7E.5 security, authorization, signed-download, IDOR, privacy, retention cleanup,
 * and deterministic PostgreSQL concurrency verification against real PostgreSQL + Redis + S3.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class MerchantExportSecurityDownloadsAndRetentionIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7E5_4mK9x";
    private static final String MIGRATION_PW = "TestMig7E5_6qL2v";
    private static final String RUNTIME_PW = "TestApp7E5_9tR5w";
    private static final String STAFF_PW = "StrongPass#Exp7E5";
    private static final String S3_ACCESS = "cos7e5s3accesskey";
    private static final String S3_SECRET = IsolationTestSupport.randomSecretBase64();
    private static final String QUARANTINE_BUCKET = "commerceos-quarantine";
    private static final String MEDIA_BUCKET = "commerceos-media";
    private static final String EXPORTS_BUCKET = "commerceos-exports-private";
    private static final HexFormat HEX = HexFormat.of();
    private static final String ERASED_EMAIL = "erased.shopper@private.example";
    private static final String ERASED_NAME = "Erased Shopper Secret";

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
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "2");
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
    private ExportArtifactRetentionService exportRetentionService;

    @Autowired
    private RetentionCoordinator retentionCoordinator;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private StoragePort storagePort;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private IsolationTestSupport.MutableIsolationClock clock;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        String s3Endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        IsolationTestSupport.clearS3Bucket(s3Endpoint, S3_ACCESS, S3_SECRET, EXPORTS_BUCKET);
        IsolationTestSupport.clearS3Bucket(s3Endpoint, S3_ACCESS, S3_SECRET, QUARANTINE_BUCKET);
        IsolationTestSupport.clearS3Bucket(s3Endpoint, S3_ACCESS, S3_SECRET, MEDIA_BUCKET);
    }

    @Test
    void enforcesFinanceExportRbacStepUpMfaIdorSignedDownloadLifecycleAndExpiry() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("exp.7e5.sec@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();
        MerchantSessionFixture loomOwner = s.loomcraftOwner();

        seedSmallInventoryFixture(kitId);
        suite.stepUpMerchant(kitOwner);
        UUID readyJobId = scheduleExport(kitOwner, kitId, "dl-ready-1", Map.of("type", "INVENTORY"));
        UUID pendingJobId = scheduleExport(kitOwner, kitId, "dl-pending-1", Map.of("type", "INVENTORY"));

        // Process only the first job so pendingJobId stays PENDING for negative status test.
        holdFutureAttempt(kitId, pendingJobId);
        assertThat(exportJobProcessor.processTenantBatch(kitId).jobsCompleted()).isEqualTo(1);
        releaseAttemptNow(kitId, pendingJobId);

        verifySignedDownloadSuccessAuditAndLogHygiene(kitOwner, kitId, readyJobId);
        verifyRbacMfaAudienceAndLifecycleOnDownloads(s, kitOwner, loomOwner, kitId, loomId, readyJobId, pendingJobId);
        verifySignedUrlBoundedTtlAndActualS3Expiration(kitOwner, kitId, readyJobId);
    }

    @Test
    void enforcesArtifactRetentionCleanupFailureRecoveryPrivacyAndConcurrency() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("exp.7e5.ret@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();
        MerchantSessionFixture loomOwner = s.loomcraftOwner();

        // Preserve unrelated private objects across EXPORTS (invoices) and MEDIA buckets during export cleanup.
        String invoiceKey = "tenants/" + kitId + "/invoices/2026-27/unrelated.pdf";
        String mediaKey = "tenants/" + kitId + "/media/unrelated.jpg";
        storagePort.putTrustedBytes(
                new StoredObjectRef(StorageBucketPurpose.EXPORTS, invoiceKey),
                "application/pdf",
                "%PDF-1.4\n".getBytes(StandardCharsets.UTF_8));
        storagePort.putTrustedBytes(
                new StoredObjectRef(StorageBucketPurpose.MEDIA, mediaKey), "image/jpeg", new byte[] {1, 2, 3});

        seedSmallInventoryFixture(kitId);
        seedSmallInventoryFixture(loomId);

        suite.stepUpMerchant(kitOwner);
        UUID expiredKitJob = scheduleExport(kitOwner, kitId, "ret-kit-exp", Map.of("type", "INVENTORY"));
        UUID activeKitJob = scheduleExport(kitOwner, kitId, "ret-kit-act", Map.of("type", "INVENTORY"));
        suite.stepUpMerchant(loomOwner);
        UUID activeLoomJob = scheduleExport(loomOwner, loomId, "ret-loom-act", Map.of("type", "INVENTORY"));

        assertThat(exportJobProcessor.processTenantBatch(kitId).jobsCompleted()).isEqualTo(2);
        assertThat(exportJobProcessor.processTenantBatch(loomId).jobsCompleted())
                .isEqualTo(1);

        // Expire expiredKitJob in DB while keeping its S3 object present until cleanup runs.
        setJobExpiry(kitId, expiredKitJob, Instant.now().minusSeconds(60));

        // Concurrent retention workers race safely; only expiredKitJob is cleaned.
        runConcurrentRetentionCycles(kitId);

        ExportJobRecord cleaned = findJob(kitId, expiredKitJob);
        assertThat(cleaned.status()).isEqualTo(ExportJobStatus.EXPIRED);
        assertThat(cleaned.artifactCleanupStatus()).isEqualTo(ExportArtifactCleanupStatus.CLEANED);
        assertThat(cleaned.objectKey()).isNull();
        assertThat(cleaned.artifactCleanedAt()).isNotNull();

        String formerKey = ExportJobProcessor.deriveAttemptScopedObjectKey(
                kitId, expiredKitJob, 1, ExportJobProcessor.deriveSafeFileName(cleaned));
        assertThat(storagePort.headObject(new StoredObjectRef(StorageBucketPurpose.EXPORTS, formerKey)))
                .isEmpty();
        assertThat(storagePort.headObject(new StoredObjectRef(StorageBucketPurpose.EXPORTS, invoiceKey)))
                .isPresent();
        assertThat(storagePort.headObject(new StoredObjectRef(StorageBucketPurpose.MEDIA, mediaKey)))
                .isPresent();

        ExportJobRecord stillActiveKit = findJob(kitId, activeKitJob);
        ExportJobRecord stillActiveLoom = findJob(loomId, activeLoomJob);
        assertThat(stillActiveKit.status()).isEqualTo(ExportJobStatus.READY);
        assertThat(stillActiveKit.artifactCleanupStatus()).isEqualTo(ExportArtifactCleanupStatus.RETAINED);
        assertThat(stillActiveLoom.status()).isEqualTo(ExportJobStatus.READY);

        // Repeated cleanup is idempotent and audit trail for expiredKitJob remains intact.
        assertThat(exportRetentionService.cleanupExpiredArtifactsForTenant(kitId, Instant.now(), 25))
                .isZero();
        assertThat(countJobAuditActions(kitId, expiredKitJob, "exports.artifact_cleaned"))
                .isEqualTo(1);

        // Download against expired job rejected (409).
        suite.stepUpMerchant(kitOwner);
        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports/" + expiredKitJob + "/download"))
                .andExpect(status().isConflict());

        verifyCleanupRetryRecoveryAndCustomerPrivacyCompatibility(s, kitOwner, loomOwner, kitId, loomId);
    }

    private void verifySignedDownloadSuccessAuditAndLogHygiene(
            MerchantSessionFixture kitOwner, UUID kitId, UUID readyJobId) throws Exception {
        ListAppender<ILoggingEvent> logAppender = attachSensitiveLogWatcher();
        try {
            MvcResult dlRes = suite.mockMvc()
                    .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")))
                    .andExpect(jsonPath("$.exportId").value(readyJobId.toString()))
                    .andExpect(jsonPath("$.contentType").value("text/csv; charset=utf-8"))
                    .andExpect(jsonPath("$.downloadUrl").isNotEmpty())
                    .andReturn();

            JsonNode dlJson = jsonMapper.readTree(dlRes.getResponse().getContentAsString());
            String downloadUrl = dlJson.path("downloadUrl").asString();
            String expectedSha = dlJson.path("checksumSha256").asString();
            String fileName = dlJson.path("fileName").asString();
            Instant urlExpiresAt =
                    Instant.parse(dlJson.path("downloadUrlExpiresAt").asString());
            Instant artifactExpiresAt =
                    Instant.parse(dlJson.path("artifactExpiresAt").asString());
            assertThat(urlExpiresAt).isBeforeOrEqualTo(artifactExpiresAt);

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();
            HttpResponse<byte[]> s3Resp = client.send(
                    HttpRequest.newBuilder(URI.create(downloadUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(s3Resp.statusCode()).isEqualTo(200);
            assertThat(s3Resp.headers().firstValue("Content-Disposition").orElse(""))
                    .contains("attachment")
                    .contains(fileName);
            assertThat(sha256Hex(s3Resp.body())).isEqualTo(expectedSha);

            List<List<String>> csv =
                    FormulaSafeCsvSerializer.parseRfc4180Records(new String(s3Resp.body(), StandardCharsets.UTF_8));
            assertThat(csv).hasSize(2);
            assertThat(csv.get(1).get(5)).isEqualTo("'=SafeExportTitle");

            ExportJobRecord job = findJob(kitId, readyJobId);
            HttpResponse<String> anonResp = client.send(
                    HttpRequest.newBuilder(URI.create(s3EndpointObjectUrl(job.objectKey())))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(anonResp.statusCode()).isIn(401, 403);

            assertThat(countJobAuditActions(kitId, readyJobId, "exports.download_issued"))
                    .isEqualTo(1);
            String auditDump = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                    kitId,
                    () -> jdbcClient
                            .sql(
                                    "SELECT safe_diff::text FROM public.audit_logs WHERE tenant_id = :tid AND resource = :res")
                            .param("tid", kitId)
                            .param("res", "export_job:" + readyJobId)
                            .query(String.class)
                            .list()
                            .toString());
            assertThat(auditDump).doesNotContain("X-Amz-Signature").doesNotContain("=SafeExportTitle");

            for (ILoggingEvent event : logAppender.list) {
                String msg = event.getFormattedMessage();
                assertThat(msg).doesNotContain("X-Amz-Signature").doesNotContain(downloadUrl);
            }
        } finally {
            detachSensitiveLogWatcher(logAppender);
        }
    }

    private void verifyRbacMfaAudienceAndLifecycleOnDownloads(
            DualTenantScenario s,
            MerchantSessionFixture kitOwner,
            MerchantSessionFixture loomOwner,
            UUID kitId,
            UUID loomId,
            UUID readyJobId,
            UUID pendingJobId)
            throws Exception {
        MerchantSessionFixture finance =
                createStaff(kitOwner, kitId, "fin.7e5@commerceos.test", SystemRole.FINANCE, List.of(), true);
        MerchantSessionFixture grantedMgr = createStaff(
                kitOwner, kitId, "gmgr.7e5@commerceos.test", SystemRole.MANAGER, List.of("FINANCE_EXPORT"), true);
        MerchantSessionFixture plainMgr =
                createStaff(kitOwner, kitId, "pmgr.7e5@commerceos.test", SystemRole.MANAGER, List.of(), true);
        MerchantSessionFixture catalog =
                createStaff(kitOwner, kitId, "cat.7e5@commerceos.test", SystemRole.CATALOG, List.of(), true);
        MerchantSessionFixture fulfilment =
                createStaff(kitOwner, kitId, "ful.7e5@commerceos.test", SystemRole.FULFILMENT, List.of(), true);
        MerchantSessionFixture unEnrolledFin =
                createStaff(kitOwner, kitId, "nomfa.7e5@commerceos.test", SystemRole.FINANCE, List.of(), false);

        // Authorized roles succeed with fresh step-up MFA (zero Rs.5000 refund threshold).
        suite.stepUpMerchant(finance);
        suite.mockMvc()
                .perform(merchantGet(finance, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isOk());
        suite.stepUpMerchant(grantedMgr);
        suite.mockMvc()
                .perform(merchantGet(grantedMgr, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isOk());

        // Pending job cannot be downloaded (409).
        suite.mockMvc()
                .perform(merchantGet(finance, kitId, "/api/v1/merchant/exports/" + pendingJobId + "/download"))
                .andExpect(status().isConflict());

        // Expired step-up MFA on FINANCE rejected (403 MFA_STEP_UP_REQUIRED).
        expireStepUp(finance.userId());
        suite.mockMvc()
                .perform(merchantGet(finance, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        // Unenrolled FINANCE blocked (MFA_ENROLL_REQUIRED); plain MANAGER, CATALOG, FULFILMENT blocked even after
        // step-up.
        suite.mockMvc()
                .perform(merchantGet(unEnrolledFin, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_ENROLL_REQUIRED"));
        for (MerchantSessionFixture denied : List.of(plainMgr, catalog, fulfilment)) {
            suite.stepUpMerchant(denied);
            suite.mockMvc()
                    .perform(merchantGet(denied, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                    .andExpect(status().isForbidden());
        }

        // Cross-tenant IDOR (wrong X-Tenant-Id -> 403; own tenant + Kitroom exportId -> 404).
        suite.stepUpMerchant(loomOwner);
        suite.mockMvc()
                .perform(merchantGet(loomOwner, loomId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(merchantGet(loomOwner, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isForbidden());

        // Unauthenticated (401), Shopper (403), Platform Admin (403).
        suite.mockMvc()
                .perform(get("/api/v1/merchant/exports/" + readyJobId + "/download")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString()))
                .andExpect(status().isUnauthorized());
        ShopperSessionFixture shopper = s.kitroomShopper();
        suite.mockMvc()
                .perform(get("/api/v1/merchant/exports/" + readyJobId + "/download")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(shopper.sessionCookie()))
                .andExpect(status().isForbidden());
        PlatformSessionFixture ops = s.platformRequester();
        suite.mockMvc()
                .perform(get("/api/v1/merchant/exports/" + readyJobId + "/download")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(ops.sessionCookie()))
                .andExpect(status().isForbidden());

        // Revoked membership blocks immediately; RESTRICTED continuity preserved; SUSPENDED rejected.
        suite.stepUpMerchant(finance);
        suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.memberships SET status = 'REVOKED', revoked_at = now() WHERE tenant_id = :tid AND merchant_user_id = :uid")
                    .param("tid", kitId)
                    .param("uid", finance.userId())
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(merchantGet(finance, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));

        suite.stepUpMerchant(kitOwner);
        setTenantStatus(kitId, "RESTRICTED");
        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isOk());
        setTenantStatus(kitId, "SUSPENDED");
        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isForbidden());
        setTenantStatus(kitId, "ACTIVE");
    }

    private void verifySignedUrlBoundedTtlAndActualS3Expiration(
            MerchantSessionFixture kitOwner, UUID kitId, UUID readyJobId) throws Exception {
        // Bound expiresAt to +20s relative to service clock and assert signed download TTL is capped <=
        // artifactExpiresAt.
        suite.clearRedisRateLimitKeys();
        suite.stepUpMerchant(kitOwner);
        Instant shortExpiry = clock.instant().plusSeconds(20);
        setJobExpiry(kitId, readyJobId, shortExpiry);
        MvcResult boundedRes = suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode boundedJson = jsonMapper.readTree(boundedRes.getResponse().getContentAsString());
        assertThat(Instant.parse(boundedJson.path("downloadUrlExpiresAt").asString()))
                .isBeforeOrEqualTo(shortExpiry);

        // Verify real S3 server-side SigV4 expiry when artifact lifetime is 2 seconds.
        setJobExpiry(kitId, readyJobId, clock.instant().plusSeconds(2));
        MvcResult expiringRes = suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isOk())
                .andReturn();
        String expiringUrl = jsonMapper
                .readTree(expiringRes.getResponse().getContentAsString())
                .path("downloadUrl")
                .asString();
        HttpClient client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        assertThat(client.send(
                                HttpRequest.newBuilder(URI.create(expiringUrl))
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.discarding())
                        .statusCode())
                .isEqualTo(200);

        Thread.sleep(3200L);
        clock.advance(Duration.ofSeconds(4));
        assertThat(client.send(
                                HttpRequest.newBuilder(URI.create(expiringUrl))
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.discarding())
                        .statusCode())
                .isEqualTo(403);
        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/exports/" + readyJobId + "/download"))
                .andExpect(status().isConflict());
    }

    private void verifyCleanupRetryRecoveryAndCustomerPrivacyCompatibility(
            DualTenantScenario s,
            MerchantSessionFixture kitOwner,
            MerchantSessionFixture loomOwner,
            UUID kitId,
            UUID loomId)
            throws Exception {
        // Tampered non-owned object key is refused safely by retention without touching target storage object.
        String protectedOtherKey = "tenants/" + loomId + "/invoices/protected.pdf";
        storagePort.putTrustedBytes(
                new StoredObjectRef(StorageBucketPurpose.EXPORTS, protectedOtherKey),
                "application/pdf",
                "%PDF-1.4\n".getBytes(StandardCharsets.UTF_8));
        UUID tamperedJobId = UUID.randomUUID();
        insertSyntheticExpiredJob(kitId, kitOwner.userId(), tamperedJobId, protectedOtherKey, "CLEANUP_PENDING");

        exportRetentionService.cleanupExpiredArtifactsForTenant(kitId, Instant.now(), 25);
        ExportJobRecord tamperedAfter = findJob(kitId, tamperedJobId);
        assertThat(tamperedAfter.artifactCleanupStatus()).isEqualTo(ExportArtifactCleanupStatus.CLEANUP_PENDING);
        assertThat(storagePort.headObject(new StoredObjectRef(StorageBucketPurpose.EXPORTS, protectedOtherKey)))
                .isPresent();

        // Storage delete failure leaves CLEANUP_PENDING; if object was missing in S3, retry succeeds & marks CLEANED.
        UUID retryCleanId = UUID.randomUUID();
        String retryKey = "tenants/" + kitId + "/exports/" + retryCleanId + "/attempt-1/retry.csv";
        insertSyntheticExpiredJob(kitId, kitOwner.userId(), retryCleanId, retryKey, "CLEANUP_PENDING");
        assertThat(retentionCoordinator.runForTenant(kitId).exportArtifactsCleaned())
                .isEqualTo(1);
        assertThat(findJob(kitId, retryCleanId).artifactCleanupStatus()).isEqualTo(ExportArtifactCleanupStatus.CLEANED);

        // Privacy erasure compatibility: erase Kitroom shopper customer, then generate TAX export;
        // financial tax ledger exports cleanly without reintroducing erased customer name/email.
        UUID invoiceOrderId =
                seedOrderAndInvoiceForCustomer(kitId, s.kitroomShopper().userId());
        var privacyRes = privacyRequestService.submitForShopper(
                new com.commerceos.shared.security.AuthenticatedActor(
                        s.kitroomShopper().userId(),
                        com.commerceos.shared.security.AuthAudience.SHOPPER,
                        com.commerceos.shared.security.AuthSessionState.AUTHENTICATED,
                        kitId,
                        UUID.randomUUID(),
                        Instant.now(),
                        true),
                kitId,
                new SubmitPrivacyRequest(PrivacyRequestType.DELETE, "del-7e5-1", null),
                new org.springframework.mock.web.MockHttpServletRequest());
        suite.clearRedisRateLimitKeys();
        suite.stepUpMerchant(kitOwner);
        privacyRequestService.processForMerchant(
                new com.commerceos.shared.security.AuthenticatedActor(
                        kitOwner.userId(),
                        com.commerceos.shared.security.AuthAudience.MERCHANT,
                        com.commerceos.shared.security.AuthSessionState.AUTHENTICATED,
                        null,
                        UUID.randomUUID(),
                        Instant.now(),
                        true),
                kitId,
                privacyRes.id(),
                new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase requested data"));

        UUID postEraseTaxJob = scheduleExport(
                kitOwner,
                kitId,
                "tax-post-erase-1",
                Map.of("type", "TAX", "startDate", "2026-12-10", "endDate", "2026-12-20", "timezone", "UTC"));
        assertThat(exportJobProcessor.processTenantBatch(kitId).jobsCompleted()).isEqualTo(1);
        ExportJobRecord taxJob = findJob(kitId, postEraseTaxJob);
        String taxCsv = new String(
                storagePort.readBoundedBytes(
                        new StoredObjectRef(StorageBucketPurpose.EXPORTS, taxJob.objectKey()), 1024 * 1024),
                StandardCharsets.UTF_8);
        assertThat(taxCsv)
                .contains("INV-2627-000705")
                .doesNotContain(ERASED_EMAIL)
                .doesNotContain(ERASED_NAME);
        assertThat(invoiceOrderId).isNotNull();
        assertThat(loomOwner.userId()).isNotNull();
    }

    private void runConcurrentRetentionCycles(UUID kitId) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> task = () -> {
                ready.countDown();
                assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
                return exportRetentionService.cleanupExpiredArtifactsForTenant(kitId, Instant.now(), 25);
            };
            Future<Integer> f1 = pool.submit(task);
            Future<Integer> f2 = pool.submit(task);
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            assertThat(f1.get(20, TimeUnit.SECONDS) + f2.get(20, TimeUnit.SECONDS))
                    .isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private UUID scheduleExport(
            MerchantSessionFixture actor, UUID tenantId, String idempotencyKey, Map<String, Object> body)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/exports")
                        .cookie(actor.sessionCookie())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(body)))
                .andExpect(status().isAccepted())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private MerchantSessionFixture createStaff(
            MerchantSessionFixture owner,
            UUID tenantId,
            String email,
            SystemRole role,
            List<String> extraPerms,
            boolean enrollMfa)
            throws Exception {
        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture staff = suite.registerAndVerifyMerchant(email, STAFF_PW, role.name() + " User");
        if (enrollMfa) {
            staff = suite.enrollMfa(staff);
        }
        suite.inviteAndAccept(owner, tenantId, email, role, extraPerms, staff);
        return staff;
    }

    private MockHttpServletRequestBuilder merchantGet(MerchantSessionFixture session, UUID tenantId, String path) {
        return get(path)
                .cookie(session.sessionCookie())
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString());
    }

    private ExportJobRecord findJob(UUID tenantId, UUID jobId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> exportJobRepository.findById(tenantId, jobId).orElseThrow());
    }

    private int countJobAuditActions(UUID tenantId, UUID jobId, String action) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "SELECT count(*)::int FROM public.audit_logs WHERE tenant_id = :tid AND resource = :res AND action = :act")
                        .param("tid", tenantId)
                        .param("res", "export_job:" + jobId)
                        .param("act", action)
                        .query(Integer.class)
                        .single());
    }

    private void holdFutureAttempt(UUID tenantId, UUID jobId) throws SQLException {
        execTenantMigSql(
                tenantId,
                "UPDATE public.export_jobs SET next_attempt_at = now() + interval '1 hour' WHERE id = ?",
                jobId);
    }

    private void releaseAttemptNow(UUID tenantId, UUID jobId) throws SQLException {
        execTenantMigSql(tenantId, "UPDATE public.export_jobs SET next_attempt_at = now() WHERE id = ?", jobId);
    }

    private void execTenantMigSql(UUID tenantId, String sql, UUID param) throws SQLException {
        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tenantId.toString());
                ps.execute();
            }
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, param);
                ps.executeUpdate();
            }
            c.commit();
        }
    }

    private void setJobExpiry(UUID tenantId, UUID jobId, Instant expiresAt) throws SQLException {
        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tenantId.toString());
                ps.execute();
            }
            try (PreparedStatement ps =
                    c.prepareStatement("UPDATE public.export_jobs SET expires_at = ? WHERE id = ?")) {
                ps.setObject(1, OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
                ps.setObject(2, jobId);
                ps.executeUpdate();
            }
            c.commit();
        }
    }

    private void setTenantStatus(UUID tenantId, String status) throws SQLException {
        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            try (PreparedStatement ps = c.prepareStatement("UPDATE public.tenants SET status = ? WHERE id = ?")) {
                ps.setString(1, status);
                ps.setObject(2, tenantId);
                ps.executeUpdate();
            }
        }
    }

    private void expireStepUp(UUID userId) throws SQLException {
        execMigSql(
                "UPDATE public.merchant_sessions SET mfa_verified_at = now() - interval '25 minutes' WHERE merchant_user_id = ?",
                userId);
    }

    private void execMigSql(String sql, UUID param) throws SQLException {
        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, param);
                ps.executeUpdate();
            }
        }
    }

    private void insertSyntheticExpiredJob(
            UUID tenantId, UUID requesterId, UUID jobId, String objectKey, String cleanupStatus) throws SQLException {
        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tenantId.toString());
                ps.execute();
            }
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO public.export_jobs (
                        id, tenant_id, requester_id, type, filters, timezone, status,
                        idempotency_key_hash, request_hash, attempt_count, next_attempt_at,
                        object_key, file_name, content_type, row_count, file_size_bytes,
                        checksum_sha256, expires_at, artifact_cleanup_status,
                        requested_at, completed_at, updated_at, version
                    ) VALUES (
                        ?, ?, ?, 'INVENTORY', '{}'::jsonb, 'UTC', 'EXPIRED',
                        md5(?::text) || md5(?::text), repeat('7', 64), 1, now() - interval '2 days',
                        ?, 'expired.csv', 'text/csv; charset=utf-8', 1, 32,
                        repeat('a', 64), now() - interval '1 day', ?,
                        now() - interval '2 days', now() - interval '2 days', now(), 1
                    )
                    """)) {
                ps.setObject(1, jobId);
                ps.setObject(2, tenantId);
                ps.setObject(3, requesterId);
                ps.setString(4, jobId.toString());
                ps.setString(5, jobId.toString());
                ps.setString(6, objectKey);
                ps.setString(7, cleanupStatus);
                ps.executeUpdate();
            }
            c.commit();
        }
    }

    private void seedSmallInventoryFixture(UUID tid) throws SQLException {
        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tid.toString());
                ps.execute();
            }
            UUID locId = UUID.randomUUID();
            UUID prodId = UUID.randomUUID();
            UUID varId = UUID.randomUUID();
            OffsetDateTime ts = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(2);
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO public.stock_locations (
                        id, tenant_id, code, name, address_line1, city, state_code, postal_code, country_code,
                        active, version, created_at, updated_at
                    ) VALUES (?, ?, ?, 'WH 7E5', '12 MG Road', 'Bengaluru', 'KA', '560001', 'IN', true, 1, ?, ?)
                    """)) {
                ps.setObject(1, locId);
                ps.setObject(2, tid);
                ps.setString(3, "wh-" + locId.toString().substring(0, 6));
                ps.setObject(4, ts);
                ps.setObject(5, ts);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO public.products (
                        id, tenant_id, title, slug, status, tax_class, country_of_origin, cod_allowed,
                        version, created_at, updated_at
                    ) VALUES (?, ?, '=SafeExportTitle', ?, 'DRAFT', 'STANDARD', 'IN', true, 1, ?, ?)
                    """)) {
                ps.setObject(1, prodId);
                ps.setObject(2, tid);
                ps.setString(3, "exp-prod-" + prodId.toString().substring(0, 8));
                ps.setObject(4, ts);
                ps.setObject(5, ts);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO public.product_variants (
                        id, tenant_id, product_id, sku, option_signature, price_paise, currency, active,
                        weight_g, version, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, 'DEFAULT', 49900, 'INR', true, 200, 1, ?, ?)
                    """)) {
                ps.setObject(1, varId);
                ps.setObject(2, tid);
                ps.setObject(3, prodId);
                ps.setString(4, "SKU-E5-" + varId.toString().substring(0, 6).toUpperCase());
                ps.setObject(5, ts);
                ps.setObject(6, ts);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO public.inventory_items (
                        id, tenant_id, variant_id, location_id, on_hand, reserved, allocated, quarantine,
                        threshold, low_stock_alert_active, version, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, 10, 0, 0, 0, 2, false, 1, ?, ?)
                    """)) {
                ps.setObject(1, UUID.randomUUID());
                ps.setObject(2, tid);
                ps.setObject(3, varId);
                ps.setObject(4, locId);
                ps.setObject(5, ts);
                ps.setObject(6, ts);
                ps.executeUpdate();
            }
            c.commit();
        }
    }

    private UUID seedOrderAndInvoiceForCustomer(UUID tid, UUID shopperIdentityId) throws SQLException {
        UUID customerId = UUID.randomUUID();
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID invoiceId = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.of(2026, 12, 16, 10, 0, 0, 0, ZoneOffset.UTC);
        try (Connection c =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tid.toString());
                ps.execute();
            }
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO public.customers (
                        id, tenant_id, shopper_identity_id, normalized_email, display_name, status,
                        marketing_consent, version, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, 'ACTIVE', false, 1, ?, ?)
                    ON CONFLICT (tenant_id, shopper_identity_id) WHERE shopper_identity_id IS NOT NULL
                    DO UPDATE SET normalized_email = EXCLUDED.normalized_email, display_name = EXCLUDED.display_name
                    RETURNING id
                    """)) {
                ps.setObject(1, customerId);
                ps.setObject(2, tid);
                ps.setObject(3, shopperIdentityId);
                ps.setString(4, ERASED_EMAIL);
                ps.setString(5, ERASED_NAME);
                ps.setObject(6, ts);
                ps.setObject(7, ts);
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    customerId = rs.getObject(1, UUID.class);
                }
            }
            insertPrivOrderAndInvoice(c, tid, customerId, prodId, varId, orderId, itemId, invoiceId, ts);
            c.commit();
        }
        return orderId;
    }

    private static void insertPrivOrderAndInvoice(
            Connection c,
            UUID tid,
            UUID customerId,
            UUID prodId,
            UUID varId,
            UUID orderId,
            UUID itemId,
            UUID invoiceId,
            OffsetDateTime ts)
            throws SQLException {
        String contactJson = "{\"recipientName\":\"" + ERASED_NAME + "\",\"email\":\"" + ERASED_EMAIL + "\"}";
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.products (
                    id, tenant_id, title, slug, status, tax_class, country_of_origin, cod_allowed,
                    version, created_at, updated_at
                ) VALUES (?, ?, 'Taxed Good', ?, 'DRAFT', 'STANDARD', 'IN', true, 1, ?, ?)
                """)) {
            ps.setObject(1, prodId);
            ps.setObject(2, tid);
            ps.setString(3, "priv-prod-" + prodId.toString().substring(0, 8));
            ps.setObject(4, ts);
            ps.setObject(5, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.product_variants (
                    id, tenant_id, product_id, sku, option_signature, price_paise, currency, active,
                    weight_g, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'DEFAULT', 50000, 'INR', true, 200, 1, ?, ?)
                """)) {
            ps.setObject(1, varId);
            ps.setObject(2, tid);
            ps.setObject(3, prodId);
            ps.setString(4, "SKU-PRIV-" + varId.toString().substring(0, 6).toUpperCase());
            ps.setObject(5, ts);
            ps.setObject(6, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.orders (
                    id, tenant_id, display_number, customer_id, payment_method, is_test,
                    historical_customer_excluded, contact_snapshot, address_snapshot, policy_snapshot, currency,
                    subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise,
                    taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise,
                    status, exception_flag, confirmed_at, version, created_at, updated_at
                ) VALUES (
                    ?, ?, 'ORD-2026-75001', ?, 'PREPAID', false, false, cast(? as jsonb),
                    '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR',
                    50000, 0, 0, 0, 0, 50000, 4500, 4500, 0, 0, 9000, 59000,
                    'CONFIRMED', false, ?, 1, ?, ?
                )
                """)) {
            ps.setObject(1, orderId);
            ps.setObject(2, tid);
            ps.setObject(3, customerId);
            ps.setString(4, contactJson);
            ps.setObject(5, ts);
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
                    ?, ?, ?, ?, ?, ?, 'priv-prod', 'SKU-PRIV', 'Taxed Good', 'DEFAULT', '{}'::jsonb, '610910',
                    'STANDARD', 1800, true, 1, 50000, 0, 50000, 0, 50000, 0, 50000, 4500, 4500,
                    0, 0, 0, 59000, false, ?
                )
                """)) {
            ps.setObject(1, itemId);
            ps.setObject(2, tid);
            ps.setObject(3, orderId);
            ps.setObject(4, prodId);
            ps.setObject(5, varId);
            ps.setObject(6, UUID.randomUUID());
            ps.setObject(7, ts);
            ps.executeUpdate();
        }
        String invSnap = "{\"orderDisplayNumber\":\"ORD-2026-75001\",\"placeOfSupplyStateCode\":\"KA\","
                + "\"supplyType\":\"INTRA_STATE\",\"seller\":{\"legalName\":\"Kitroom\"},"
                + "\"billingAddress\":{\"recipientName\":\"" + ERASED_NAME + "\"}}";
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.invoices (
                    id, tenant_id, order_id, type, document_kind, fiscal_series, invoice_number, currency,
                    subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise,
                    taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise,
                    snapshot, issued_by, issued_at, pdf_status, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, 'INVOICE', 'TAX_INVOICE', '2026-27', 'INV-2627-000705', 'INR',
                    50000, 0, 0, 0, 0, 50000, 4500, 4500, 0, 0, 9000, 59000,
                    cast(? as jsonb), 'system', ?, 'PENDING', 1, ?, ?
                )
                """)) {
            ps.setObject(1, invoiceId);
            ps.setObject(2, tid);
            ps.setObject(3, orderId);
            ps.setString(4, invSnap);
            ps.setObject(5, ts);
            ps.setObject(6, ts);
            ps.setObject(7, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.invoice_items (
                    id, tenant_id, invoice_id, order_id, order_item_id, quantity, sku_snapshot, title_snapshot,
                    hsn_code, tax_class, gst_rate_bps, subtotal_paise, discount_paise, taxable_paise,
                    cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, line_total_paise, created_at
                ) VALUES (?, ?, ?, ?, ?, 1, 'SKU-PRIV', 'Taxed Good', '610910', 'STANDARD', 1800,
                    50000, 0, 50000, 4500, 4500, 0, 0, 9000, 59000, ?)
                """)) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, tid);
            ps.setObject(3, invoiceId);
            ps.setObject(4, orderId);
            ps.setObject(5, itemId);
            ps.setObject(6, ts);
            ps.executeUpdate();
        }
    }

    private String s3EndpointObjectUrl(String objectKey) {
        return "http://" + S3.getHost() + ":" + S3.getMappedPort(9000) + "/" + EXPORTS_BUCKET + "/" + objectKey;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HEX.formatHex(md.digest(bytes));
    }

    private static ListAppender<ILoggingEvent> attachSensitiveLogWatcher() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        for (Class<?> cls : List.of(
                MerchantExportController.class,
                MerchantExportService.class,
                ExportArtifactRetentionService.class,
                S3StorageAdapter.class)) {
            ((Logger) LoggerFactory.getLogger(cls)).addAppender(appender);
        }
        return appender;
    }

    private static void detachSensitiveLogWatcher(ListAppender<ILoggingEvent> appender) {
        for (Class<?> cls : List.of(
                MerchantExportController.class,
                MerchantExportService.class,
                ExportArtifactRetentionService.class,
                S3StorageAdapter.class)) {
            ((Logger) LoggerFactory.getLogger(cls)).detachAppender(appender);
        }
    }
}
