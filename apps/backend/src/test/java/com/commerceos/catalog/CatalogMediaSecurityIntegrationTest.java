package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.catalog.application.MediaService;
import com.commerceos.catalog.application.MediaService.ClaimOutcome;
import com.commerceos.catalog.application.MediaService.ClaimResult;
import com.commerceos.catalog.internal.media.MediaProcessingOutboxHandler;
import com.commerceos.catalog.internal.media.SafeImageProcessor;
import com.commerceos.catalog.internal.media.SafeImageProcessor.SanitizedDerivative;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.IsolationTestSupport.MutableIsolationClock;
import com.commerceos.isolation.MediaTestContainers;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.platformops.internal.outbox.WorkerOutboxScheduler;
import com.commerceos.platformops.internal.storage.ClamAvMalwareScanner;
import com.commerceos.platformops.internal.storage.ClamAvProperties;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.storage.MalwareScannerPort.ScanStatus;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.tenancy.application.SystemRole;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real-provider integration tests proving private presigned POST quarantine uploads against
 * {@code pgsty/silo}, real ClamAV 1.5.5 malware rejection (EICAR), TwelveMonkeys EXIF normalization
 * and metadata removal, polyglot/SVG/HTML/EXE/ZIP/bomb rejection, quarantine replacement race
 * immunity, attempt fencing, transient scanner retry, and RBAC/API-profile isolation.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class CatalogMediaSecurityIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5vR9xQ2m";
    private static final String MIGRATION_PW = "TestMigPw_1nK6wL8c";
    private static final String RUNTIME_PW = "TestAppPw_7bZ3tN4y";
    private static final String MFA_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CONTROL_TOKEN = IsolationTestSupport.randomSecretBase64();

    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();
    static final MediaTestContainers MEDIA_INFRA = MediaTestContainers.getOrStart();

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
        MEDIA_INFRA.registerProperties(registry);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private MutableIsolationClock clock;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private MediaService mediaService;

    @Autowired
    private StoragePort storagePort;

    @Autowired
    private SafeImageProcessor safeImageProcessor;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private TestEntitlementFixture entitlementFixture;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        MEDIA_INFRA.clearBuckets();
        suite.resetTransientHarnessState(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void enforcesPresignedPostPolicyPrivateBucketsRbacAndApiWorkerSeparation() throws Exception {
        assertThat(applicationContext.getBeanNamesForType(WorkerOutboxScheduler.class))
                .isEmpty();

        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("media.sec@commerceos.test", "MediaSec!2026A", "Media Owner"));
        StoreFixture store = suite.provisionPublishedStore("mediasec", "Media Sec Store", owner.userId());
        UUID tenantId = store.tenantId();
        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture fulfilment = suite.enrollMfa(
                suite.registerAndVerifyMerchant("media.ful@commerceos.test", "MediaFul!2026A", "Media Fulfilment"));
        suite.inviteAndAccept(owner, tenantId, fulfilment.email(), SystemRole.FULFILMENT, List.of(), fulfilment);
        UUID productId = createDraftProduct(owner, tenantId, "Studio Object", "studio-object");

        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", fulfilment.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(fulfilment.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "productId",
                                productId.toString(),
                                "contentType",
                                "image/jpeg",
                                "sizeBytes",
                                2048,
                                "altText",
                                "Denied"))))
                .andExpect(status().isForbidden());

        entitlementFixture.setStorageMbLimitOverride(tenantId, 0L);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "productId",
                                productId.toString(),
                                "contentType",
                                "image/jpeg",
                                "sizeBytes",
                                10240,
                                "altText",
                                "Quota blocked"))))
                .andExpect(status().isForbidden());
        entitlementFixture.clearOverrides();

        byte[] jpeg = MediaTestFixtures.validJpeg(40, 30);
        JsonNode init = initiateUpload(owner, tenantId, productId, "image/jpeg", jpeg.length, "Policy test");
        JsonNode auth = init.get("uploadAuthorization");
        assertThat(auth.get("method").asString()).isEqualTo("POST");
        Map<String, String> formFields = extractFormFields(auth.get("formFields"));
        assertThat(formFields).doesNotContainKeys("Cookie", "Authorization", "X-CSRF-Token");
        String postUrl = auth.get("url").asString();
        String expectedKey = formFields.get("key");

        byte[] oversized = new byte[jpeg.length + 512];
        assertThat(MEDIA_INFRA
                        .executePresignedPost(postUrl, formFields, "image/jpeg", "big.jpg", oversized)
                        .statusCode())
                .isBetween(400, 403);

        Map<String, String> wrongTypeFields = new LinkedHashMap<>(formFields);
        wrongTypeFields.put("Content-Type", "image/svg+xml");
        assertThat(MEDIA_INFRA
                        .executePresignedPost(postUrl, wrongTypeFields, "image/svg+xml", "bad.svg", jpeg)
                        .statusCode())
                .isBetween(400, 403);

        Map<String, String> wrongKeyFields = new LinkedHashMap<>(formFields);
        wrongKeyFields.put("key", "quarantine/other-tenant/spoof");
        assertThat(MEDIA_INFRA
                        .executePresignedPost(postUrl, wrongKeyFields, "image/jpeg", "spoof.jpg", jpeg)
                        .statusCode())
                .isBetween(400, 403);

        assertThat(MEDIA_INFRA
                        .executePresignedPost(postUrl, formFields, "image/jpeg", "ok.jpg", jpeg)
                        .statusCode())
                .isBetween(200, 204);
        assertThat(MEDIA_INFRA
                        .anonymousGetObject(MediaTestContainers.QUARANTINE_BUCKET, expectedKey)
                        .statusCode())
                .isEqualTo(403);
    }

    @Test
    void processesValidJpegWithExifOrientationAndPngTextChunkThroughRealClamAv() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("exif.owner@commerceos.test", "ExifOwner!2026A", "Exif Owner"));
        StoreFixture store = suite.provisionPublishedStore("exifstore", "Exif Store", owner.userId());
        UUID tenantId = store.tenantId();
        UUID productId = createDraftProduct(owner, tenantId, "Optic Lens", "optic-lens");

        byte[] exifJpeg = MediaTestFixtures.jpegWithExifOrientationAndComment(
                120, 60, 6, "Camera: Nikon Z9 GPS: 12.9716,77.5946");
        JsonNode initJpeg = initiateUpload(owner, tenantId, productId, "image/jpeg", exifJpeg.length, "Front gallery");
        UUID mediaId = UUID.fromString(initJpeg.get("mediaId").asString());
        Map<String, String> formFields =
                extractFormFields(initJpeg.get("uploadAuthorization").get("formFields"));
        String quarantineKey = formFields.get("key");

        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                initJpeg.get("uploadAuthorization").get("url").asString(),
                                formFields,
                                "image/jpeg",
                                "front.jpg",
                                exifJpeg)
                        .statusCode())
                .isBetween(200, 204);

        completeUploadOk(owner, tenantId, mediaId);
        // Duplicate completion rejected.
        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads/" + mediaId + "/complete")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isConflict());

        assertThat(processTenantOutbox(tenantId, "worker-media-exif")).isEqualTo(1);

        JsonNode polled = fetchMediaJson(owner, tenantId, mediaId);
        assertThat(polled.get("status").asString()).isEqualTo("PUBLISHED");
        assertThat(polled.get("verifiedContentType").asString()).isEqualTo("image/jpeg");
        assertThat(polled.get("derivativeWidth").asInt()).isEqualTo(60);
        assertThat(polled.get("derivativeHeight").asInt()).isEqualTo(120);
        String objectKey = polled.get("objectKey").asString();
        String expectedSha = polled.get("checksum").asString();

        assertThat(MEDIA_INFRA
                        .anonymousGetObject(MediaTestContainers.MEDIA_BUCKET, objectKey)
                        .statusCode())
                .isEqualTo(403);
        try (S3Client s3 = IsolationTestSupport.buildTestS3Client(
                MEDIA_INFRA.s3Endpoint(), MediaTestContainers.ACCESS_KEY, MediaTestContainers.SECRET_KEY)) {
            byte[] storedBytes = s3.getObjectAsBytes(GetObjectRequest.builder()
                            .bucket(MediaTestContainers.MEDIA_BUCKET)
                            .key(objectKey)
                            .build())
                    .asByteArray();
            assertThat(SafeImageProcessor.sha256Hex(storedBytes)).isEqualTo(expectedSha);
            String latin1 = new String(storedBytes, StandardCharsets.ISO_8859_1);
            assertThat(latin1).doesNotContain("Nikon").doesNotContain("GPS").doesNotContain("Exif");
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(storedBytes));
            assertThat(decoded.getWidth()).isEqualTo(60);
            assertThat(decoded.getHeight()).isEqualTo(120);

            assertThatThrownBy(() -> s3.headObject(HeadObjectRequest.builder()
                            .bucket(MediaTestContainers.QUARANTINE_BUCKET)
                            .key(quarantineKey)
                            .build()))
                    .isInstanceOf(NoSuchKeyException.class);
        }

        byte[] pngWithText = MediaTestFixtures.pngWithTextChunk(48, 36, "Author", "SecretPhotographerMeta");
        JsonNode pngInit = initiateUpload(owner, tenantId, productId, "image/png", pngWithText.length, "Detail shot");
        UUID pngId = UUID.fromString(pngInit.get("mediaId").asString());
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                pngInit.get("uploadAuthorization").get("url").asString(),
                                extractFormFields(
                                        pngInit.get("uploadAuthorization").get("formFields")),
                                "image/png",
                                "detail.png",
                                pngWithText)
                        .statusCode())
                .isBetween(200, 204);
        completeUploadOk(owner, tenantId, pngId);
        assertThat(processTenantOutbox(tenantId, "worker-media-png")).isEqualTo(1);
        JsonNode pngDone = fetchMediaJson(owner, tenantId, pngId);
        assertThat(pngDone.get("status").asString()).isEqualTo("PUBLISHED");
        assertThat(pngDone.get("verifiedContentType").asString()).isEqualTo("image/png");
        try (S3Client s3 = IsolationTestSupport.buildTestS3Client(
                MEDIA_INFRA.s3Endpoint(), MediaTestContainers.ACCESS_KEY, MediaTestContainers.SECRET_KEY)) {
            byte[] pngOut = s3.getObjectAsBytes(GetObjectRequest.builder()
                            .bucket(MediaTestContainers.MEDIA_BUCKET)
                            .key(pngDone.get("objectKey").asString())
                            .build())
                    .asByteArray();
            assertThat(new String(pngOut, StandardCharsets.ISO_8859_1)).doesNotContain("SecretPhotographerMeta");
        }
    }

    @Test
    void rejectsMaliciousEicarSvgHtmlExeZipPolyglotAndDimensionBombUploads() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("mal.owner@commerceos.test", "MalOwner!2026A", "Mal Owner"));
        StoreFixture store = suite.provisionPublishedStore("malstore", "Mal Store", owner.userId());
        UUID tenantId = store.tenantId();
        UUID productId = createDraftProduct(owner, tenantId, "Target Product", "target-product");

        List<MaliciousCase> cases = List.of(
                new MaliciousCase("eicar", "image/jpeg", MediaTestFixtures.eicarPayload(), "MALWARE_DETECTED"),
                new MaliciousCase(
                        "svg",
                        "image/png",
                        "<svg xmlns=\"http://www.w3.org/2000/svg\" onload=\"alert(1)\"></svg>"
                                .getBytes(StandardCharsets.UTF_8),
                        "ACTIVE_CONTENT_REJECTED"),
                new MaliciousCase(
                        "html",
                        "image/jpeg",
                        "<!doctype html><html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8),
                        "ACTIVE_CONTENT_REJECTED"),
                new MaliciousCase(
                        "exe",
                        "image/jpeg",
                        new byte[] {'M', 'Z', (byte) 0x90, 0x00, 0x03, 0x00, 0x00, 0x00},
                        "EXECUTABLE_REJECTED"),
                new MaliciousCase(
                        "zip",
                        "image/png",
                        new byte[] {'P', 'K', 0x03, 0x04, 0x14, 0x00, 0x00, 0x00},
                        "ARCHIVE_REJECTED"),
                new MaliciousCase(
                        "polyglot",
                        "image/jpeg",
                        MediaTestFixtures.jpegPolyglotWithTrailingHtml(),
                        "POLYGLOT_REJECTED"),
                new MaliciousCase(
                        "bomb",
                        "image/png",
                        MediaTestFixtures.pngDimensionBombHeader(10_000, 10_000),
                        "DIMENSION_LIMIT_EXCEEDED"));

        for (MaliciousCase testCase : cases) {
            JsonNode init = initiateUpload(
                    owner,
                    tenantId,
                    productId,
                    testCase.contentType(),
                    testCase.payload().length,
                    "Check " + testCase.name());
            UUID mediaId = UUID.fromString(init.get("mediaId").asString());
            assertThat(MEDIA_INFRA
                            .executePresignedPost(
                                    init.get("uploadAuthorization").get("url").asString(),
                                    extractFormFields(
                                            init.get("uploadAuthorization").get("formFields")),
                                    testCase.contentType(),
                                    testCase.name(),
                                    testCase.payload())
                            .statusCode())
                    .isBetween(200, 204);
            completeUploadOk(owner, tenantId, mediaId);

            assertThat(processTenantOutbox(tenantId, "worker-mal-" + testCase.name()))
                    .isEqualTo(1);

            JsonNode result = fetchMediaJson(owner, tenantId, mediaId);
            assertThat(result.get("status").asString())
                    .as("Malicious case %s must end REJECTED", testCase.name())
                    .isEqualTo("REJECTED");
            assertThat(result.get("objectKey").isNull()).isTrue();
            assertThat(result.get("rejectionReason").asString()).startsWith(testCase.expectedCodePrefix());
        }

        assertThat(processTenantOutbox(tenantId, "worker-no-retry")).isZero();
    }

    @Test
    void neutralizesQuarantineReplacementRaceAndExpiredUpload() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("race.media@commerceos.test", "RaceMedia!2026A", "Race Media"));
        StoreFixture store = suite.provisionPublishedStore("racemedia", "Race Media Store", owner.userId());
        UUID tenantId = store.tenantId();
        UUID productId = createDraftProduct(owner, tenantId, "Race Item", "race-item");

        byte[] safePng = MediaTestFixtures.validPng(32, 32);
        JsonNode init = initiateUpload(owner, tenantId, productId, "image/png", safePng.length, "Safe staged");
        UUID mediaId = UUID.fromString(init.get("mediaId").asString());
        Map<String, String> fields =
                extractFormFields(init.get("uploadAuthorization").get("formFields"));
        String quarantineKey = fields.get("key");
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                init.get("uploadAuthorization").get("url").asString(),
                                fields,
                                "image/png",
                                "s.png",
                                safePng)
                        .statusCode())
                .isBetween(200, 204);
        completeUploadOk(owner, tenantId, mediaId);

        try (S3Client s3 = IsolationTestSupport.buildTestS3Client(
                MEDIA_INFRA.s3Endpoint(), MediaTestContainers.ACCESS_KEY, MediaTestContainers.SECRET_KEY)) {
            s3.putObject(
                    PutObjectRequest.builder()
                            .bucket(MediaTestContainers.QUARANTINE_BUCKET)
                            .key(quarantineKey)
                            .contentType("image/png")
                            .build(),
                    RequestBody.fromBytes(MediaTestFixtures.eicarPayload()));
        }

        assertThat(processTenantOutbox(tenantId, "worker-race")).isEqualTo(1);
        assertThat(fetchMediaJson(owner, tenantId, mediaId).get("status").asString())
                .isEqualTo("PUBLISHED");

        JsonNode initExpired = initiateUpload(owner, tenantId, productId, "image/png", safePng.length, "Expired");
        UUID expiredId = UUID.fromString(initExpired.get("mediaId").asString());
        clock.advance(Duration.ofMinutes(15));
        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads/" + expiredId + "/complete")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
    }

    @Test
    void enforcesWorkerAttemptFencingAndRetriesTransientClamAvOutageSafely() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("fence.media@commerceos.test", "FenceMed!2026A", "Fence Media"));
        StoreFixture store = suite.provisionPublishedStore("fencemedia", "Fence Media Store", owner.userId());
        UUID tenantId = store.tenantId();
        UUID productId = createDraftProduct(owner, tenantId, "Fenced Item", "fenced-item");

        byte[] png = MediaTestFixtures.validPng(24, 24);
        JsonNode init = initiateUpload(owner, tenantId, productId, "image/png", png.length, "Fenced");
        UUID mediaId = UUID.fromString(init.get("mediaId").asString());
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                init.get("uploadAuthorization").get("url").asString(),
                                extractFormFields(
                                        init.get("uploadAuthorization").get("formFields")),
                                "image/png",
                                "f.png",
                                png)
                        .statusCode())
                .isBetween(200, 204);
        completeUploadOk(owner, tenantId, mediaId);

        UUID attempt1 = UUID.randomUUID();
        ClaimResult c1 = suite.executeInTrustedTenantTx(
                tenantId, () -> mediaService.claimForProcessing(tenantId, mediaId, attempt1, Duration.ofSeconds(30)));
        assertThat(c1.outcome()).isEqualTo(ClaimOutcome.CLAIMED);

        assertThat(suite.executeInTrustedTenantTx(
                                tenantId,
                                () -> mediaService.claimForProcessing(
                                        tenantId, mediaId, UUID.randomUUID(), Duration.ofSeconds(30)))
                        .outcome())
                .isEqualTo(ClaimOutcome.LEASED_ELSEWHERE);

        clock.advance(Duration.ofSeconds(31));
        UUID attempt2 = UUID.randomUUID();
        ClaimResult c2 = suite.executeInTrustedTenantTx(
                tenantId, () -> mediaService.claimForProcessing(tenantId, mediaId, attempt2, Duration.ofSeconds(60)));
        assertThat(c2.outcome()).isEqualTo(ClaimOutcome.CLAIMED);

        SanitizedDerivative deriv = safeImageProcessor.validateAndSanitize(png, "image/png");
        String staleKey = "media/" + tenantId + "/" + productId + "/" + mediaId + "/stale.png";
        boolean staleFinalized = Boolean.TRUE.equals(suite.executeInTrustedTenantTx(
                tenantId,
                () -> mediaService.finalizePublishedDerivative(tenantId, mediaId, attempt1, staleKey, deriv)));
        assertThat(staleFinalized).isFalse();

        assertThat(suite.executeInTrustedTenantTx(
                        tenantId, () -> mediaService.releaseTransientAttempt(tenantId, mediaId, attempt2)))
                .isTrue();

        int closedPort;
        try (ServerSocket ss = new ServerSocket(0)) {
            closedPort = ss.getLocalPort();
        }
        ClamAvMalwareScanner unavailableScanner =
                new ClamAvMalwareScanner(new ClamAvProperties("127.0.0.1", closedPort, 500, 1000));
        MediaProcessingOutboxHandler transientHandler =
                new MediaProcessingOutboxHandler(mediaService, storagePort, unavailableScanner, safeImageProcessor);

        OutboxClaim simulatedClaim = new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantId,
                UUID.randomUUID(),
                "PRODUCT_IMAGE",
                mediaId.toString(),
                2L,
                MediaProcessingOutboxHandler.EVENT_TYPE_MEDIA_SCAN_REQUESTED,
                1,
                "{}",
                1,
                5,
                UUID.randomUUID(),
                clock.instant().plusSeconds(30));
        assertThatThrownBy(() -> transientHandler.handle(simulatedClaim))
                .isInstanceOf(OutboxHandlingException.class)
                .satisfies(ex ->
                        assertThat(((OutboxHandlingException) ex).terminal()).isFalse());
        assertThat(fetchMediaJson(owner, tenantId, mediaId).get("status").asString())
                .isEqualTo("QUARANTINED");

        try (ServerSocket slowServer = new ServerSocket(0)) {
            Thread acceptThread = Thread.ofVirtual().start(() -> {
                try (Socket clientSocket = slowServer.accept()) {
                    assertThat(clientSocket.isConnected()).isTrue();
                    Thread.sleep(1500);
                } catch (Exception ignored) {
                }
            });
            ClamAvMalwareScanner timeoutScanner =
                    new ClamAvMalwareScanner(new ClamAvProperties("127.0.0.1", slowServer.getLocalPort(), 500, 200));
            assertThat(timeoutScanner.scan(new ByteArrayInputStream(png), 1024).status())
                    .isEqualTo(ScanStatus.TIMEOUT);
            acceptThread.join(2000);
        }

        assertThat(processTenantOutbox(tenantId, "worker-recover")).isEqualTo(1);
        assertThat(fetchMediaJson(owner, tenantId, mediaId).get("status").asString())
                .isEqualTo("PUBLISHED");
    }

    private int processTenantOutbox(UUID tenantId, String workerId) {
        try (TenantContextHolder.Scope scope = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
            assertThat(scope).isNotNull();
            return outboxCoordinator.processOnce(OutboxScope.TENANT, workerId, 10, Duration.ofSeconds(30));
        }
    }

    private record MaliciousCase(String name, String contentType, byte[] payload, String expectedCodePrefix) {}

    private UUID createDraftProduct(MerchantSessionFixture owner, UUID tenantId, String title, String slug)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title", title,
                                "slug", slug,
                                "taxClass", "STANDARD",
                                "hsnCode", "61091000",
                                "countryOfOrigin", "IN"))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .get("id")
                .asString());
    }

    private JsonNode initiateUpload(
            MerchantSessionFixture actor, UUID tenantId, UUID productId, String contentType, long size, String alt)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "productId", productId.toString(),
                                "contentType", contentType,
                                "sizeBytes", size,
                                "altText", alt))))
                .andExpect(status().isCreated())
                .andReturn();
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }

    private void completeUploadOk(MerchantSessionFixture actor, UUID tenantId, UUID mediaId) throws Exception {
        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads/" + mediaId + "/complete")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(actor.sessionCookie()))
                .andExpect(status().isAccepted());
    }

    private JsonNode fetchMediaJson(MerchantSessionFixture actor, UUID tenantId, UUID mediaId) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(get("/api/v1/merchant/media/uploads/" + mediaId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }

    private static Map<String, String> extractFormFields(JsonNode node) {
        Map<String, String> map = new LinkedHashMap<>();
        node.properties()
                .forEach(entry -> map.put(entry.getKey(), entry.getValue().asString()));
        return map;
    }
}
