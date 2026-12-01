package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.domain.ProductImage;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductVariant;
import com.commerceos.catalog.internal.persistence.ProductImageJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.catalog.internal.persistence.ProductVariantJdbcRepository;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.MediaTestContainers;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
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
 * Real Phase 3B end-to-end publication integration suite using zero fake readiness fixtures:
 * tests real {@code RealProductPublicationReadiness}, real {@code pgsty/silo}, real ClamAV 1.5.5,
 * published-product protection locks, and concurrent publish-vs-deactivation races.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class CatalogRealPublicationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_2wN7xL5k";
    private static final String MIGRATION_PW = "TestMigPw_9pR4mQ3c";
    private static final String RUNTIME_PW = "TestAppPw_6zH1tB8y";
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
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private CatalogReadFacade catalogReadFacade;

    @Autowired
    private ProductJdbcRepository productRepository;

    @Autowired
    private ProductVariantJdbcRepository variantRepository;

    @Autowired
    private ProductImageJdbcRepository imageRepository;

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
    void fullRealEndToEndPublishFlowAndPublishedSafetyLocks() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("e2e.pub@commerceos.test", "E2ePub!2026A", "E2E Publisher"));
        StoreFixture store = suite.provisionPublishedStore("e2estore", "E2E Store", owner.userId());
        UUID tenantId = store.tenantId();
        UUID productId = createDraftProduct(owner, tenantId, "Ceremonial Ceramic Jar", "ceremonial-ceramic-jar");

        assertPublishRejectedWithCodes(owner, tenantId, productId, "ACTIVE_VARIANT_REQUIRED");

        JsonNode volAttr = createVariantAxisAttribute(owner, tenantId);
        UUID volAttrId = UUID.fromString(volAttr.get("id").asString());
        UUID stdValId = UUID.fromString(volAttr.get("values").get(0).get("id").asString());
        UUID lrgValId = UUID.fromString(volAttr.get("values").get(1).get("id").asString());

        UUID variant1 = createVariant(owner, tenantId, productId, "JAR-STD-01", 249900L, 650, volAttrId, stdValId);
        byte[] safeJpeg = MediaTestFixtures.jpegWithExifOrientationAndComment(80, 40, 3, "Lens Meta");
        JsonNode uploadInit = initiateUpload(owner, tenantId, productId, "image/jpeg", safeJpeg.length, "Hero angle");
        UUID mediaId = UUID.fromString(uploadInit.get("mediaId").asString());

        // UPLOADING does not satisfy publication readiness.
        assertPublishRejectedWithCodes(owner, tenantId, productId, "APPROVED_IMAGE_ALT_TEXT_REQUIRED");

        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                uploadInit.get("uploadAuthorization").get("url").asString(),
                                extractFormFields(
                                        uploadInit.get("uploadAuthorization").get("formFields")),
                                "image/jpeg",
                                "hero.jpg",
                                safeJpeg)
                        .statusCode())
                .isBetween(200, 204);
        completeUpload(owner, tenantId, mediaId);

        // QUARANTINED does not satisfy publication readiness either.
        assertPublishRejectedWithCodes(owner, tenantId, productId, "APPROVED_IMAGE_ALT_TEXT_REQUIRED");

        assertThat(processTenantOutbox(tenantId, "worker-e2e-pub")).isEqualTo(1);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.version").value(2));
        assertThat(catalogReadFacade.isProductPublished(tenantId, productId)).isTrue();

        verifyPublishedSafetyLocks(owner, tenantId, productId, variant1, mediaId, volAttrId, lrgValId);
    }

    private void verifyPublishedSafetyLocks(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID productId,
            UUID variant1,
            UUID mediaId,
            UUID volAttrId,
            UUID lrgValId)
            throws Exception {
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/variants/" + variant1)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value("ACTIVE_VARIANT_REQUIRED"));

        MvcResult galleryRes = suite.mockMvc()
                .perform(get("/api/v1/merchant/products/" + productId + "/images")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andReturn();
        long imgVersion = jsonMapper
                .readTree(galleryRes.getResponse().getContentAsString())
                .get("items")
                .get(0)
                .get("version")
                .asLong();

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/images/" + mediaId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"" + imgVersion + "\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value("APPROVED_IMAGE_ALT_TEXT_REQUIRED"));

        createVariant(owner, tenantId, productId, "JAR-LRG-02", 349900L, 900, volAttrId, lrgValId);
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/variants/" + variant1)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));
    }

    @Test
    void concurrentPublishVsVariantAndImageDeactivationNeverLeavesInvalidPublishedProduct() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("race.pub@commerceos.test", "RacePub!2026A", "Race Publisher"));
        StoreFixture store = suite.provisionPublishedStore("racepub", "Race Pub Store", owner.userId());
        UUID tenantId = store.tenantId();
        UUID productId = createDraftProduct(owner, tenantId, "Race Vessel", "race-vessel");
        UUID variantId = createVariant(owner, tenantId, productId, "RACE-V-1", 99900L, 200);

        byte[] png = MediaTestFixtures.validPng(32, 32);
        JsonNode init = initiateUpload(owner, tenantId, productId, "image/png", png.length, "Main view");
        UUID mediaId = UUID.fromString(init.get("mediaId").asString());
        assertThat(MEDIA_INFRA
                        .executePresignedPost(
                                init.get("uploadAuthorization").get("url").asString(),
                                extractFormFields(
                                        init.get("uploadAuthorization").get("formFields")),
                                "image/png",
                                "main.png",
                                png)
                        .statusCode())
                .isBetween(200, 204);
        completeUpload(owner, tenantId, mediaId);
        assertThat(processTenantOutbox(tenantId, "worker-race-pub")).isEqualTo(1);
        MvcResult polledImg = suite.mockMvc()
                .perform(get("/api/v1/merchant/media/uploads/" + mediaId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        long imgVer = jsonMapper
                .readTree(polledImg.getResponse().getContentAsString())
                .get("version")
                .asLong();

        Callable<Integer> publishCall = () -> suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andReturn()
                .getResponse()
                .getStatus();
        Callable<Integer> deactivateVariantCall = () -> suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/variants/" + variantId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andReturn()
                .getResponse()
                .getStatus();
        Callable<Integer> deactivateImageCall = () -> suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/images/" + mediaId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"" + imgVer + "\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andReturn()
                .getResponse()
                .getStatus();

        suite.runConcurrently(List.of(publishCall, deactivateVariantCall, deactivateImageCall), Duration.ofSeconds(15));

        suite.executeInTrustedTenantTx(tenantId, () -> {
            ProductStatus status = productRepository
                    .findById(tenantId, productId)
                    .orElseThrow()
                    .status();
            List<ProductVariant> variants = variantRepository.listByProductId(tenantId, productId);
            List<ProductImage> images = imageRepository.listByProductId(tenantId, productId);
            if (status == ProductStatus.PUBLISHED) {
                assertThat(variants.stream().anyMatch(ProductVariant::active)).isTrue();
                assertThat(images.stream().anyMatch(ProductImage::isPublishedReady))
                        .isTrue();
            }
            return null;
        });
    }

    private int processTenantOutbox(UUID tenantId, String workerId) {
        try (TenantContextHolder.Scope scope = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
            assertThat(scope).isNotNull();
            return outboxCoordinator.processOnce(OutboxScope.TENANT, workerId, 10, Duration.ofSeconds(30));
        }
    }

    private void assertPublishRejectedWithCodes(
            MerchantSessionFixture owner, UUID tenantId, UUID productId, String expectedCode) throws Exception {
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value(expectedCode));
    }

    private void completeUpload(MerchantSessionFixture owner, UUID tenantId, UUID mediaId) throws Exception {
        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads/" + mediaId + "/complete")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isAccepted());
    }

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
                                "hsnCode", "69120010",
                                "countryOfOrigin", "IN"))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .get("id")
                .asString());
    }

    private JsonNode createVariantAxisAttribute(MerchantSessionFixture owner, UUID tenantId) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/attributes")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code",
                                "volume",
                                "label",
                                "Volume",
                                "type",
                                "SELECT",
                                "variantAxis",
                                true,
                                "values",
                                List.of(
                                        Map.of("code", "std", "label", "Standard", "sortOrder", 1),
                                        Map.of("code", "lrg", "label", "Large", "sortOrder", 2))))))
                .andExpect(status().isCreated())
                .andReturn();
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }

    private UUID createVariant(
            MerchantSessionFixture owner, UUID tenantId, UUID productId, String sku, long pricePaise, int weightG)
            throws Exception {
        return createVariant(owner, tenantId, productId, sku, pricePaise, weightG, null, null);
    }

    private UUID createVariant(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID productId,
            String sku,
            long pricePaise,
            int weightG,
            UUID attributeId,
            UUID attributeValueId)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sku", sku);
        body.put("pricePaise", pricePaise);
        body.put("weightG", weightG);
        if (attributeId != null && attributeValueId != null) {
            body.put(
                    "options",
                    List.of(Map.of(
                            "attributeId", attributeId.toString(),
                            "attributeValueId", attributeValueId.toString())));
        }
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(body)))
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

    private static Map<String, String> extractFormFields(JsonNode node) {
        Map<String, String> map = new LinkedHashMap<>();
        node.properties()
                .forEach(entry -> map.put(entry.getKey(), entry.getValue().asString()));
        return map;
    }
}
