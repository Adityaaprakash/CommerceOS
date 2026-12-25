package com.commerceos.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.MediaTestFixtures;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.MediaTestContainers;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.orders.application.OrderReturnDtos.CreateReturnRequest;
import com.commerceos.orders.application.OrderReturnDtos.ReturnLineRequest;
import com.commerceos.orders.application.OrderReturnService;
import com.commerceos.orders.application.ReturnEvidenceService;
import com.commerceos.orders.domain.ReturnReason;
import com.commerceos.orders.domain.ReturnResolution;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.SystemRole;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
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
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies Phase 7C.2 private return evidence uploads, real ClamAV 1.5.5 malware scanning,
 * quarantine-to-media promotion, short-lived signed downloads, and cross-shopper/tenant access
 * controls.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class ReturnEvidenceSecurityAndClamAvIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootEv_4kP8mW";
    private static final String MIGRATION_PW = "TestMigEv_7nR2xL";
    private static final String RUNTIME_PW = "TestAppEv_9qT5zB";

    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();
    static final MediaTestContainers MEDIA_INFRA = MediaTestContainers.getOrStart();

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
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
        MEDIA_INFRA.registerProperties(registry);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private Clock clock;

    @Autowired
    private OrderPaymentAccessPort orderPaymentAccessPort;

    @Autowired
    private OrderReturnService orderReturnService;

    @Autowired
    private ReturnEvidenceService returnEvidenceService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @BeforeEach
    void resetState() throws Exception {
        MEDIA_INFRA.clearBuckets();
        suite.resetTransientHarnessState(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void authorizesCleanShopperGuestAndMerchantEvidenceWithShortLivedUrlsAndRejectsUnauthorizedAccess()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("ret.ev1@commerceos.test");
        StoreFixture kit = s.kitroom();
        UUID tenantId = kit.tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        ShopperSessionFixture shopperA = s.kitroomShopper();
        ShopperSessionFixture shopperB =
                suite.registerAndVerifyShopper(kit, "ret.evb@kitroom.test", "ShopperEvB!2026", "Shopper B");
        MerchantSessionFixture catalogStaff = suite.enrollMfa(
                suite.registerAndVerifyMerchant("ret.cat@kitroom.test", "CatalogEv!2026", "Catalog User"));
        suite.inviteAndAccept(owner, tenantId, "ret.cat@kitroom.test", SystemRole.CATALOG, List.of(), catalogStaff);

        UUID kitVarId = seedCodStore(tenantId);
        seedCodStore(s.loomcraft().tenantId());
        PlacedOrder ord = placeShopperCodOrder(kit, shopperA, kitVarId, 2, "ev-ord-1");
        deliverOrder(owner, tenantId, ord, 2, "ev-ship-1");
        UUID requestId = createShopperReturn(kit, shopperA, ord, 1, "ev-ret-1");

        // Reject unsupported type, zero bytes, and >10MB initiates.
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/returns/" + requestId + "/evidence/uploads"),
                        "POST",
                        "/api/v1/account/returns/" + requestId + "/evidence/uploads",
                        kit,
                        shopperA,
                        Map.of("contentType", "image/svg+xml", "sizeBytes", 256)))
                .andExpect(status().isConflict());
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/returns/" + requestId + "/evidence/uploads"),
                        "POST",
                        "/api/v1/account/returns/" + requestId + "/evidence/uploads",
                        kit,
                        shopperA,
                        Map.of("contentType", "image/jpeg", "sizeBytes", 0)))
                .andExpect(status().isUnprocessableEntity());
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/returns/" + requestId + "/evidence/uploads"),
                        "POST",
                        "/api/v1/account/returns/" + requestId + "/evidence/uploads",
                        kit,
                        shopperA,
                        Map.of("contentType", "application/pdf", "sizeBytes", 11L * 1024L * 1024L)))
                .andExpect(status().isConflict());

        // Cross-shopper, cross-tenant, and unauthorized merchant role rejections.
        assertCrossActorUploadDenied(
                kit, shopperB, s.loomcraft(), s.loomcraftShopper(), owner, s.loomcraftOwner(), catalogStaff, requestId);

        byte[] cleanJpeg = MediaTestFixtures.validJpeg(32, 32);
        JsonNode initShopper = initiateShopperEvidence(kit, shopperA, requestId, "image/jpeg", cleanJpeg.length);
        UUID evidenceId = UUID.fromString(initShopper.path("evidenceId").asString());
        Map<String, String> fields = extractFormFields(initShopper.path("formFields"));
        String quarantineKey = fields.get("key");
        assertThat(quarantineKey).startsWith("return-evidence/quarantine/" + tenantId + "/" + requestId + "/");
        assertThat(fetchEvidenceRow(tenantId, evidenceId).objectKey())
                .isEqualTo("return-evidence/approved/" + tenantId + "/" + requestId + "/" + evidenceId);

        // Persisted evidence metadata is retrievable (PENDING_SCAN, not downloadable) and leaks no storage internals.
        assertEvidenceListing(kit, shopperA, ord, evidenceId, "PENDING_SCAN", false);

        // Unscanned / un-uploaded evidence cannot complete (404) or download (409).
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/returns/evidence/" + evidenceId + "/complete"),
                        "POST",
                        "/api/v1/account/returns/evidence/" + evidenceId + "/complete",
                        kit,
                        shopperA,
                        Map.of()))
                .andExpect(status().isNotFound());
        assertThat(fetchEvidenceRow(tenantId, evidenceId).status()).isEqualTo("PENDING_SCAN");
        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/returns/evidence/" + evidenceId + "/download", kit, shopperA))
                .andExpect(status().isConflict());
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/returns/evidence/" + evidenceId + "/download"))
                .andExpect(status().isConflict());

        // Spoofed key in S3 presigned POST fails cleanly (400..403).
        Map<String, String> spoofFields = new LinkedHashMap<>(fields);
        spoofFields.put("key", "return-evidence/approved/spoofed");
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                initShopper.path("url").asString(), spoofFields, "image/jpeg", "spoof.jpg", cleanJpeg)
                        .statusCode())
                .isBetween(400, 403);

        // Upload clean JPEG -> quarantine object private (403 anonymous) -> ClamAV clean -> promoted & downloadable.
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                initShopper.path("url").asString(), fields, "image/jpeg", "clean.jpg", cleanJpeg)
                        .statusCode())
                .isBetween(200, 204);
        assertThat(MEDIA_INFRA
                        .anonymousGetObject(MediaTestContainers.QUARANTINE_BUCKET, quarantineKey)
                        .statusCode())
                .isEqualTo(403);

        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/returns/evidence/" + evidenceId + "/complete"),
                        "POST",
                        "/api/v1/account/returns/evidence/" + evidenceId + "/complete",
                        kit,
                        shopperA,
                        Map.of()))
                .andExpect(status().isNoContent());

        EvidenceDbRow approved = fetchEvidenceRow(tenantId, evidenceId);
        assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(approved.sha256()).isEqualTo(sha256Hex(cleanJpeg));
        assertQuarantineAbsent(quarantineKey);
        assertEvidenceListing(kit, shopperA, ord, evidenceId, "APPROVED", true);
        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/returns/orders/" + ord.orderId(), kit, shopperB))
                .andExpect(status().isNotFound());
        assertThat(MEDIA_INFRA
                        .anonymousGetObject(MediaTestContainers.MEDIA_BUCKET, approved.objectKey())
                        .statusCode())
                .isEqualTo(403);

        assertCrossActorEvidenceBlockedAndDownloadMatches(
                s, kit, shopperA, shopperB, catalogStaff, tenantId, evidenceId, cleanJpeg);
        verifyMerchantPngEvidence(owner, tenantId, requestId);
        assertMerchantReturnListAndEvidenceRbac(s, owner, catalogStaff, tenantId, ord.orderId(), requestId, evidenceId);
        verifyGuestPdfEvidence(kit, owner, tenantId, kitVarId);
    }

    @Test
    void rejectsMaliciousEicarWrongSignatureAndSizeTamperedUploadsAndDeletesQuarantine() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("ret.ev2@commerceos.test");
        StoreFixture kit = s.kitroom();
        UUID tenantId = kit.tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        ShopperSessionFixture shopper = s.kitroomShopper();
        UUID kitVarId = seedCodStore(tenantId);

        PlacedOrder ord = placeShopperCodOrder(kit, shopper, kitVarId, 2, "ev-ord-2");
        deliverOrder(owner, tenantId, ord, 2, "ev-ship-2");
        UUID requestId = createShopperReturn(kit, shopper, ord, 2, "ev-ret-2");

        // 1. Wrong binary signature (HTML disguised as JPEG).
        byte[] htmlSpoof = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
        JsonNode spoofInit = initiateShopperEvidence(kit, shopper, requestId, "image/jpeg", htmlSpoof.length);
        UUID spoofId = UUID.fromString(spoofInit.path("evidenceId").asString());
        Map<String, String> spoofFields = extractFormFields(spoofInit.path("formFields"));
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                spoofInit.path("url").asString(), spoofFields, "image/jpeg", "bad.jpg", htmlSpoof)
                        .statusCode())
                .isBetween(200, 204);
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/returns/evidence/" + spoofId + "/complete"),
                        "POST",
                        "/api/v1/account/returns/evidence/" + spoofId + "/complete",
                        kit,
                        shopper,
                        Map.of()))
                .andExpect(status().isConflict());
        assertThat(fetchEvidenceRow(tenantId, spoofId).status()).isEqualTo("REJECTED");
        assertQuarantineAbsent(spoofFields.get("key"));
        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/returns/evidence/" + spoofId + "/download", kit, shopper))
                .andExpect(status().isConflict());

        // 2. Standard EICAR payload detected by real ClamAV 1.5.5.
        byte[] eicar = MediaTestFixtures.eicarPayload();
        JsonNode eicarInit = initiateShopperEvidence(kit, shopper, requestId, "application/pdf", eicar.length);
        UUID eicarId = UUID.fromString(eicarInit.path("evidenceId").asString());
        Map<String, String> eicarFields = extractFormFields(eicarInit.path("formFields"));
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                eicarInit.path("url").asString(), eicarFields, "application/pdf", "eicar.pdf", eicar)
                        .statusCode())
                .isBetween(200, 204);
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/returns/evidence/" + eicarId + "/complete"),
                        "POST",
                        "/api/v1/account/returns/evidence/" + eicarId + "/complete",
                        kit,
                        shopper,
                        Map.of()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("malware scanner")));
        assertThat(fetchEvidenceRow(tenantId, eicarId).status()).isEqualTo("REJECTED");
        assertQuarantineAbsent(eicarFields.get("key"));
        assertMediaAbsent(fetchEvidenceRow(tenantId, eicarId).objectKey());
        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/returns/evidence/" + eicarId + "/download", kit, shopper))
                .andExpect(status().isConflict());

        // 3. Size tampering in quarantine bucket triggers REJECTED + cleanup.
        byte[] validPng = MediaTestFixtures.validPng(20, 20);
        JsonNode mismatchInit = initiateShopperEvidence(kit, shopper, requestId, "image/png", validPng.length);
        UUID mismatchId = UUID.fromString(mismatchInit.path("evidenceId").asString());
        Map<String, String> mismatchFields = extractFormFields(mismatchInit.path("formFields"));
        byte[] truncated = Arrays.copyOf(validPng, validPng.length - 10);
        try (S3Client s3 = buildTestS3()) {
            s3.putObject(
                    PutObjectRequest.builder()
                            .bucket(MediaTestContainers.QUARANTINE_BUCKET)
                            .key(mismatchFields.get("key"))
                            .contentType("image/png")
                            .build(),
                    RequestBody.fromBytes(truncated));
        }
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/returns/evidence/" + mismatchId + "/complete"),
                        "POST",
                        "/api/v1/account/returns/evidence/" + mismatchId + "/complete",
                        kit,
                        shopper,
                        Map.of()))
                .andExpect(status().isConflict());
        assertThat(fetchEvidenceRow(tenantId, mismatchId).status()).isEqualTo("REJECTED");
        assertQuarantineAbsent(mismatchFields.get("key"));
    }

    private void assertCrossActorUploadDenied(
            StoreFixture kit,
            ShopperSessionFixture shopperB,
            StoreFixture loom,
            ShopperSessionFixture loomShopper,
            MerchantSessionFixture kitOwner,
            MerchantSessionFixture loomOwner,
            MerchantSessionFixture catalogStaff,
            UUID requestId)
            throws Exception {
        String initPath = "/api/v1/account/returns/" + requestId + "/evidence/uploads";
        suite.mockMvc()
                .perform(shopperMutate(
                        post(initPath),
                        "POST",
                        initPath,
                        kit,
                        shopperB,
                        Map.of("contentType", "image/jpeg", "sizeBytes", 128)))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperMutate(
                        post(initPath),
                        "POST",
                        initPath,
                        loom,
                        loomShopper,
                        Map.of("contentType", "image/jpeg", "sizeBytes", 128)))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(merchantPost(
                                catalogStaff,
                                kit.tenantId(),
                                "/api/v1/merchant/returns/" + requestId + "/evidence/uploads")
                        .content(jsonMapper.writeValueAsString(Map.of("contentType", "image/png", "sizeBytes", 128))))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantPost(
                                kitOwner,
                                loom.tenantId(),
                                "/api/v1/merchant/returns/" + requestId + "/evidence/uploads")
                        .content(jsonMapper.writeValueAsString(Map.of("contentType", "image/png", "sizeBytes", 128))))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantPost(
                                loomOwner,
                                loom.tenantId(),
                                "/api/v1/merchant/returns/" + requestId + "/evidence/uploads")
                        .content(jsonMapper.writeValueAsString(Map.of("contentType", "image/png", "sizeBytes", 128))))
                .andExpect(status().isNotFound());
    }

    private void verifyMerchantPngEvidence(MerchantSessionFixture owner, UUID tenantId, UUID requestId)
            throws Exception {
        byte[] cleanPng = MediaTestFixtures.validPng(24, 24);
        MvcResult initRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + requestId + "/evidence/uploads")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("contentType", "image/png", "sizeBytes", cleanPng.length))))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn();
        JsonNode initJson = jsonMapper.readTree(initRes.getResponse().getContentAsString());
        UUID evidenceId = UUID.fromString(initJson.path("evidenceId").asString());
        Map<String, String> fields = extractFormFields(initJson.path("formFields"));
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                initJson.path("url").asString(), fields, "image/png", "inspect.png", cleanPng)
                        .statusCode())
                .isBetween(200, 204);
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/evidence/" + evidenceId + "/complete")
                        .content("{}"))
                .andExpect(status().isNoContent());
        MvcResult dlRes = suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/returns/evidence/" + evidenceId + "/download"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn();
        assertSignedDownloadMatches(dlRes, cleanPng);
    }

    private void assertCrossActorEvidenceBlockedAndDownloadMatches(
            DualTenantScenario s,
            StoreFixture kit,
            ShopperSessionFixture shopperA,
            ShopperSessionFixture shopperB,
            MerchantSessionFixture catalogStaff,
            UUID tenantId,
            UUID evidenceId,
            byte[] cleanJpeg)
            throws Exception {
        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/returns/evidence/" + evidenceId + "/download", kit, shopperB))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperGet(
                        "/api/v1/account/returns/evidence/" + evidenceId + "/download",
                        s.loomcraft(),
                        s.loomcraftShopper()))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(merchantGet(
                        catalogStaff, tenantId, "/api/v1/merchant/returns/evidence/" + evidenceId + "/download"))
                .andExpect(status().isForbidden());
        assertSignedDownloadMatches(
                suite.mockMvc()
                        .perform(shopperGet(
                                "/api/v1/account/returns/evidence/" + evidenceId + "/download", kit, shopperA))
                        .andExpect(status().isOk())
                        .andExpect(header().string("Cache-Control", containsString("no-store")))
                        .andReturn(),
                cleanJpeg);
    }

    private void assertMerchantReturnListAndEvidenceRbac(
            DualTenantScenario s,
            MerchantSessionFixture owner,
            MerchantSessionFixture catalogStaff,
            UUID tenantId,
            UUID orderId,
            UUID requestId,
            UUID evidenceId)
            throws Exception {
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/returns?orderId=" + orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(requestId.toString()))
                .andExpect(jsonPath("$[0].evidence.length()").value(2))
                .andExpect(jsonPath("$[0].evidence[0].status").value("APPROVED"))
                .andExpect(jsonPath("$[0].evidence[0].downloadable").value(true));
        suite.mockMvc()
                .perform(merchantGet(s.kitroomSupport(), tenantId, "/api/v1/merchant/returns/" + requestId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.evidence.length()").value(2));
        suite.mockMvc()
                .perform(merchantGet(
                        s.kitroomSupport(), tenantId, "/api/v1/merchant/returns/evidence/" + evidenceId + "/download"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(catalogStaff, tenantId, "/api/v1/merchant/returns"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(
                        s.loomcraftOwner(), s.loomcraft().tenantId(), "/api/v1/merchant/returns/" + requestId))
                .andExpect(status().isNotFound());
    }

    private void verifyGuestPdfEvidence(StoreFixture kit, MerchantSessionFixture owner, UUID tenantId, UUID varId)
            throws Exception {
        PlacedGuestOrder guestOrd = placeGuestCodOrder(kit, varId, "guest.ev@kitroom.test", "ev-guest-ord");
        deliverOrder(owner, tenantId, guestOrd.order(), 1, "ev-guest-ship");
        String retPath = "/api/v1/account/returns/orders/" + guestOrd.order().orderId();
        CsrfTokenBundle csrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        // Spring Security keeps /api/v1/account/** fail-closed for unauthenticated HTTP requests without ROLE_SHOPPER.
        suite.mockMvc()
                .perform(guestMutate(
                                post(retPath),
                                "POST",
                                retPath,
                                kit,
                                csrf,
                                guestOrd.cookies(),
                                Map.of(
                                        "reason",
                                        "DEFECTIVE",
                                        "requestedResolution",
                                        "REFUND",
                                        "items",
                                        List.of(Map.of(
                                                "orderItemId", guestOrd.order().firstItemId(), "quantity", 1))))
                        .header("Idempotency-Key", "ev-guest-ret-http"))
                .andExpect(status().isUnauthorized());

        // Service-level verified-guest token flow validates signed guest cookie ownership, ClamAV & signed download.
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setCookies(guestOrd.cookies().toArray(Cookie[]::new));
        List<String> guestTokens = orderPaymentAccessPort.readGuestOrderTokens(req);
        UUID guestRetId = orderReturnService
                .requestShopperReturn(
                        null,
                        tenantId,
                        guestOrd.order().orderId(),
                        guestTokens,
                        "ev-guest-ret",
                        new CreateReturnRequest(
                                ReturnReason.DEFECTIVE,
                                ReturnResolution.REFUND,
                                List.of(new ReturnLineRequest(guestOrd.order().firstItemId(), 1))))
                .id();

        byte[] cleanPdf = "%PDF-1.4\n%CommerceOS return receipt\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
        ReturnEvidenceService.Upload upload = returnEvidenceService.initiate(
                null, tenantId, guestRetId, guestTokens, "application/pdf", cleanPdf.length);
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                upload.authorization().url(),
                                upload.authorization().formFields(),
                                "application/pdf",
                                "note.pdf",
                                cleanPdf)
                        .statusCode())
                .isBetween(200, 204);

        assertThatThrownBy(() -> returnEvidenceService.complete(null, tenantId, upload.evidenceId(), List.of()))
                .isInstanceOf(CommerceOsException.class);
        returnEvidenceService.complete(null, tenantId, upload.evidenceId(), guestTokens);
        var url = returnEvidenceService.download(null, tenantId, upload.evidenceId(), guestTokens);
        assertThat(url.expiresAt()).isAfter(clock.instant());
        HttpResponse<byte[]> dl = httpClient.send(
                HttpRequest.newBuilder(URI.create(url.url())).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(dl.statusCode()).isEqualTo(200);
        assertThat(dl.body()).isEqualTo(cleanPdf);
    }

    private void assertSignedDownloadMatches(MvcResult dlRes, byte[] expectedBytes) throws Exception {
        JsonNode body = jsonMapper.readTree(dlRes.getResponse().getContentAsString());
        String url = body.path("url").asString();
        Instant expiresAt = Instant.parse(body.path("expiresAt").asString());
        Instant now = clock.instant();
        assertThat(expiresAt).isAfter(now).isBefore(now.plus(Duration.ofMinutes(6)));
        HttpResponse<byte[]> dl = httpClient.send(
                HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(dl.statusCode()).isEqualTo(200);
        assertThat(dl.body()).isEqualTo(expectedBytes);
    }

    private JsonNode initiateShopperEvidence(
            StoreFixture store, ShopperSessionFixture shopper, UUID requestId, String contentType, long sizeBytes)
            throws Exception {
        String path = "/api/v1/account/returns/" + requestId + "/evidence/uploads";
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post(path),
                        "POST",
                        path,
                        store,
                        shopper,
                        Map.of("contentType", contentType, "sizeBytes", sizeBytes)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn();
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }

    private UUID createShopperReturn(
            StoreFixture store, ShopperSessionFixture shopper, PlacedOrder order, int qty, String key)
            throws Exception {
        String path = "/api/v1/account/returns/orders/" + order.orderId();
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                                post(path),
                                "POST",
                                path,
                                store,
                                shopper,
                                Map.of(
                                        "reason",
                                        "DEFECTIVE",
                                        "requestedResolution",
                                        "REFUND",
                                        "items",
                                        List.of(Map.of("orderItemId", order.firstItemId(), "quantity", qty))))
                        .header("Idempotency-Key", key))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private void deliverOrder(MerchantSessionFixture owner, UUID tenantId, PlacedOrder order, int qty, String key)
            throws Exception {
        MvcResult shipRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + order.orderId() + "/shipments")
                        .header("Idempotency-Key", key + "-create")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", order.firstItemId(), "quantity", qty))))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID shipmentId = UUID.fromString(jsonMapper
                .readTree(shipRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/deliver"))
                .andExpect(status().isOk());
    }

    private PlacedOrder placeShopperCodOrder(
            StoreFixture store, ShopperSessionFixture shopper, UUID varId, int qty, String key) throws Exception {
        MvcResult addrRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/addresses"),
                        "POST",
                        "/api/v1/account/addresses",
                        store,
                        shopper,
                        sampleAddress()))
                .andExpect(status().isCreated())
                .andReturn();
        UUID addrId = UUID.fromString(jsonMapper
                .readTree(addrRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        MvcResult cartRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", varId, "quantity", qty, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        long cartVer = jsonMapper
                .readTree(cartRes.getResponse().getContentAsString())
                .path("version")
                .asLong();
        MvcResult quoteRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        shopper,
                        Map.of("cartVersion", cartVer, "paymentMethod", "COD", "addressId", addrId)))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(quoteRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
        MvcResult ordRes = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                shopper,
                                Map.of("quoteId", quoteId))
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated())
                .andReturn();
        UUID orderId = UUID.fromString(jsonMapper
                .readTree(ordRes.getResponse().getContentAsString())
                .path("orderId")
                .asString());
        return new PlacedOrder(orderId, fetchFirstOrderItemId(store.tenantId(), orderId));
    }

    private PlacedGuestOrder placeGuestCodOrder(StoreFixture store, UUID varId, String email, String key)
            throws Exception {
        CsrfTokenBundle csrf = suite.fetchCsrf(store.storefrontOrigin(), store);
        MvcResult cartRes = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        csrf,
                        List.of(),
                        Map.of("variantId", varId, "quantity", 1, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        List<Cookie> cartCookies = cartRes.getResponse().getCookies() == null
                ? List.of()
                : Arrays.asList(cartRes.getResponse().getCookies());
        long cartVer = jsonMapper
                .readTree(cartRes.getResponse().getContentAsString())
                .path("version")
                .asLong();
        MvcResult quoteRes = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        csrf,
                        cartCookies,
                        Map.of("cartVersion", cartVer, "paymentMethod", "COD", "guestAddress", sampleAddress())))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(quoteRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
        MvcResult ordRes = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                csrf,
                                cartCookies,
                                Map.of("quoteId", quoteId, "contactEmail", email))
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated())
                .andReturn();
        UUID orderId = UUID.fromString(jsonMapper
                .readTree(ordRes.getResponse().getContentAsString())
                .path("orderId")
                .asString());
        List<Cookie> orderCookies = new ArrayList<>();
        if (ordRes.getResponse().getCookies() != null) {
            orderCookies.addAll(Arrays.asList(ordRes.getResponse().getCookies()));
        }
        return new PlacedGuestOrder(
                new PlacedOrder(orderId, fetchFirstOrderItemId(store.tenantId(), orderId)), orderCookies);
    }

    private UUID fetchFirstOrderItemId(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid LIMIT 1")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(UUID.class)
                        .single());
    }

    private EvidenceDbRow fetchEvidenceRow(UUID tenantId, UUID evidenceId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT object_key, quarantine_key, status, sha256 "
                                + "FROM public.return_evidence WHERE tenant_id = :tid AND id = :id")
                        .param("tid", tenantId)
                        .param("id", evidenceId)
                        .query((rs, rowNum) ->
                                new EvidenceDbRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))
                        .single());
    }

    private void assertQuarantineAbsent(String key) {
        try (S3Client s3 = buildTestS3()) {
            try {
                s3.headObject(HeadObjectRequest.builder()
                        .bucket(MediaTestContainers.QUARANTINE_BUCKET)
                        .key(key)
                        .build());
                throw new AssertionError("Quarantine object unexpectedly persisted: " + key);
            } catch (NoSuchKeyException expected) {
                // Expected after cleanup or rejection.
            }
        }
    }

    private void assertMediaAbsent(String key) {
        try (S3Client s3 = buildTestS3()) {
            try {
                s3.headObject(HeadObjectRequest.builder()
                        .bucket(MediaTestContainers.MEDIA_BUCKET)
                        .key(key)
                        .build());
                throw new AssertionError("Rejected evidence unexpectedly promoted: " + key);
            } catch (NoSuchKeyException expected) {
                // Expected when rejected.
            }
        }
    }

    private static S3Client buildTestS3() {
        return IsolationTestSupport.buildTestS3Client(
                MEDIA_INFRA.s3Endpoint(), MediaTestContainers.ACCESS_KEY, MediaTestContainers.SECRET_KEY);
    }

    private UUID seedCodStore(UUID tenantId) {
        UUID locId = UUID.randomUUID();
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        UUID merchTax = UUID.randomUUID();
        UUID shipTax = UUID.randomUUID();
        UUID codTax = UUID.randomUUID();
        String gstinPrefix = "29ABCDE1234F1Z";
        String gstin = gstinPrefix + GstinValidator.computeCheckDigit(gstinPrefix);
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET gst_registration_type='REGULAR', gstin=:gstin, "
                            + "registered_state_code='KA', tax_inclusive_pricing=false, cod_enabled=true "
                            + "WHERE tenant_id=:tid")
                    .param("gstin", gstin)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                            + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, 'wh-ev', 'Evidence WH', '1 St', 'Bengaluru', 'KA', "
                            + "'560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                            + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, 'Ev Jersey', 'ev-jersey', 'PUBLISHED', :tc, '61091000', "
                            + "'IN', true, now(), 1, now(), now())")
                    .param("id", prodId)
                    .param("tid", tenantId)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'EV-JRS', 'DEFAULT', 100000, NULL, 'INR', true, 250, 1, now(), now())")
                    .param("id", varId)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                                    + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :vid, :lid, 20, 0, 0, 0, 2, false, 1, now(), now())")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", varId)
                    .param("lid", locId)
                    .update();
            insertTaxRule(tenantId, merchTax, "61091000", 1200);
            insertTaxRule(tenantId, shipTax, "996812", 1800);
            insertTaxRule(tenantId, codTax, "998599", 1800);
            jdbcClient
                    .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                            + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'BLR', "
                            + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), cast(:cod as jsonb), "
                            + "true, 1, now(), now())")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param(
                            "rates",
                            jsonMapper.writeValueAsString(
                                    Map.of("flatChargePaise", 10_000L, "shippingTaxRuleId", shipTax.toString())))
                    .param(
                            "cod",
                            jsonMapper.writeValueAsString(Map.of(
                                    "enabled",
                                    true,
                                    "feePaise",
                                    5_000L,
                                    "minimumPaise",
                                    10_000L,
                                    "maximumPaise",
                                    10_000_000L,
                                    "allowCustomItems",
                                    true,
                                    "taxRuleId",
                                    codTax.toString())))
                    .update();
            return null;
        });
        return varId;
    }

    private void insertTaxRule(UUID tenantId, UUID id, String hsn, int rateBps) {
        jdbcClient
                .sql(
                        "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                                + "VALUES (:id, :tid, 'STANDARD', :hsn, 0, :rate, now() - interval '1 day', 'ACTIVE', 1, now(), now())")
                .param("id", id)
                .param("tid", tenantId)
                .param("hsn", hsn)
                .param("rate", rateBps)
                .update();
    }

    private static Map<String, Object> sampleAddress() {
        return Map.of(
                "recipientName",
                "Meera Nair",
                "phone",
                "9876543210",
                "line1",
                "10 Church St",
                "city",
                "Bengaluru",
                "stateCode",
                "KA",
                "postalCode",
                "560001",
                "country",
                "IN");
    }

    private static Map<String, String> extractFormFields(JsonNode fieldsNode) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : fieldsNode.properties()) {
            fields.put(entry.getKey(), entry.getValue().asString());
        }
        return fields;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private MockHttpServletRequestBuilder shopperMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            ShopperSessionFixture session,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }

    private void assertEvidenceListing(
            StoreFixture store,
            ShopperSessionFixture shopper,
            PlacedOrder ord,
            UUID evidenceId,
            String status,
            boolean downloadable)
            throws Exception {
        String body = suite.mockMvc()
                .perform(shopperGet("/api/v1/account/returns/orders/" + ord.orderId(), store, shopper))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode evidence = jsonMapper.readTree(body).path(0).path("evidence");
        assertThat(evidence.size()).isEqualTo(1);
        JsonNode row = evidence.path(0);
        assertThat(row.path("id").asString()).isEqualTo(evidenceId.toString());
        assertThat(row.path("status").asString()).isEqualTo(status);
        assertThat(row.path("downloadable").asBoolean()).isEqualTo(downloadable);
        assertThat(row.path("contentType").asString()).isEqualTo("image/jpeg");
        assertThat(body)
                .doesNotContain("objectKey")
                .doesNotContain("quarantineKey")
                .doesNotContain("sha256");
    }

    private MockHttpServletRequestBuilder shopperGet(String path, StoreFixture store, ShopperSessionFixture session)
            throws Exception {
        return suite.applySignedInternalHeaders(
                get(path).cookie(session.sessionCookie()), "GET", path, store.primaryHost());
    }

    private MockHttpServletRequestBuilder guestMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            CsrfTokenBundle csrf,
            List<Cookie> extraCookies,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin()).header("X-CSRF-Token", csrf.token());
        Cookie[] all = new Cookie[1 + extraCookies.size()];
        all[0] = csrf.cookie();
        for (int i = 0; i < extraCookies.size(); i++) {
            all[1 + i] = extraCookies.get(i);
        }
        base.cookie(all).contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body));
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }

    private static MockHttpServletRequestBuilder merchantGet(
            MerchantSessionFixture session, UUID tenantId, String path) {
        return get(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(session.sessionCookie());
    }

    private static MockHttpServletRequestBuilder merchantPost(
            MerchantSessionFixture session, UUID tenantId, String path) {
        return post(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON);
    }

    private record PlacedOrder(UUID orderId, UUID firstItemId) {}

    private record PlacedGuestOrder(PlacedOrder order, List<Cookie> cookies) {}

    private record EvidenceDbRow(String objectKey, String quarantineKey, String status, String sha256) {}
}
