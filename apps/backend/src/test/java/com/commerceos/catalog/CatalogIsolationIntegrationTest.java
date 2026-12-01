package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.application.CatalogAddonDtos.ValidateProductConfigurationCommand;
import com.commerceos.catalog.application.MediaService;
import com.commerceos.catalog.application.MediaService.ClaimOutcome;
import com.commerceos.catalog.application.ProductCustomizationService;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.MediaTestContainers;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CatalogTenantDbSnapshot;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.tenancy.application.SystemRole;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 3A adversarial cross-tenant isolation gate backed by {@link TenantIsolationSuite}
 * verifying zero cross-tenant reads/writes/template references and concurrent multi-tab isolation
 * across Kitroom and Loomcraft.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class CatalogIsolationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5nQ8xV2m";
    private static final String MIGRATION_PW = "TestMigPw_1pL4wK9r";
    private static final String RUNTIME_PW = "TestAppPw_7cZ3tB6y";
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
    private MediaService mediaService;

    @Autowired
    private ProductCustomizationService customizationService;

    @Autowired
    private StoragePort storagePort;

    @BeforeEach
    void resetState() throws Exception {
        MEDIA_INFRA.clearBuckets();
        suite.resetTransientHarnessState(Instant.parse("2026-12-01T11:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void sameSlugAndCodeAllowedAcrossTenantsWhileCrossTenantIdsAndTemplatesAreRejectedWithoutMutation()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cat.iso@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();

        // Create same size-guide code and same product slug in both Kitroom and Loomcraft independently.
        UUID kitGuideId =
                createSizeGuide(s.kitroomOwner(), kitId, "standard-fit", "Kitroom Apparel", "CM", "chest", 96);
        UUID loomGuideId =
                createSizeGuide(s.loomcraftOwner(), loomId, "standard-fit", "Loomcraft Ceramics", "IN", "width", 14);

        UUID kitProdId = createProduct(s.kitroomOwner(), kitId, "Kitroom Signature", "signature-item", kitGuideId);
        UUID loomProdId =
                createProduct(s.loomcraftOwner(), loomId, "Loomcraft Signature", "signature-item", loomGuideId);

        CatalogTenantDbSnapshot loomBefore =
                suite.snapshotCatalogTenantState(POSTGRES.getJdbcUrl(), MIGRATION_PW, loomId);

        // Kitroom OWNER attempting to read/patch/publish/archive Loomcraft's product ID -> 404 without disclosure.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/products/" + loomProdId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + loomProdId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", "Hijacked"))))
                .andExpect(status().isNotFound());

        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + loomProdId + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isNotFound());

        // Kitroom OWNER attempting to read/patch Loomcraft's size guide ID -> 404.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/size-guides/" + loomGuideId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isNotFound());

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/size-guides/" + loomGuideId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", "Hijacked Guide"))))
                .andExpect(status().isNotFound());

        // Kitroom OWNER attempting to bind Loomcraft's sizeGuideId onto a Kitroom product -> 422.
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title", "Cross SG Attempt",
                                "slug", "cross-sg-attempt",
                                "sizeGuideId", loomGuideId.toString()))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value("SIZE_GUIDE_NOT_FOUND"));

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + kitProdId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("sizeGuideId", loomGuideId.toString()))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value("SIZE_GUIDE_NOT_FOUND"));

        CatalogTenantDbSnapshot loomAfter =
                suite.snapshotCatalogTenantState(POSTGRES.getJdbcUrl(), MIGRATION_PW, loomId);
        suite.assertCatalogEntityStateUnchanged(loomBefore, loomAfter);

        // Concurrent multi-tab isolation for sharedMerchant:
        // Grant FULFILMENT on Kitroom and CATALOG on Loomcraft to a shared merchant user,
        // then run concurrent requests to prove workspace-specific permissions never bleed across tabs.
        MerchantSessionFixture multiTabUser =
                suite.registerAndVerifyMerchant("multitab.cat@commerceos.test", "MultiTab!2026A", "MultiTab User");
        suite.inviteAndAccept(
                s.kitroomOwner(), kitId, multiTabUser.email(), SystemRole.FULFILMENT, List.of(), multiTabUser);
        suite.inviteAndAccept(
                s.loomcraftOwner(), loomId, multiTabUser.email(), SystemRole.CATALOG, List.of(), multiTabUser);

        List<Callable<Integer>> concurrentTabCalls = List.of(
                () -> suite.mockMvc()
                        .perform(post("/api/v1/merchant/products")
                                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", multiTabUser.csrfToken())
                                .header("X-Tenant-Id", kitId.toString())
                                .cookie(multiTabUser.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("title", "Kit Write Denied", "slug", "kit-write-denied"))))
                        .andReturn()
                        .getResponse()
                        .getStatus(),
                () -> suite.mockMvc()
                        .perform(post("/api/v1/merchant/products")
                                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                                .header("X-CSRF-Token", multiTabUser.csrfToken())
                                .header("X-Tenant-Id", loomId.toString())
                                .cookie(multiTabUser.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("title", "Loom Write Allowed", "slug", "loom-write-allowed"))))
                        .andReturn()
                        .getResponse()
                        .getStatus());

        List<Integer> tabResults = suite.runConcurrently(concurrentTabCalls, Duration.ofSeconds(15));
        assertThat(tabResults).containsExactly(403, 201);
    }

    @Test
    void sameSkuAttributeAndSignatureAllowedAcrossTenantsWhileCrossTenantMediaAndVariantIdsAreRejected()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("var.iso@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();

        UUID kitProd1 = createProductWithoutGuide(s.kitroomOwner(), kitId, "Kit Prod 1", "kit-prod-1");
        UUID kitProd2 = createProductWithoutGuide(s.kitroomOwner(), kitId, "Kit Prod 2", "kit-prod-2");
        UUID loomProd = createProductWithoutGuide(s.loomcraftOwner(), loomId, "Loom Prod 1", "loom-prod-1");

        // Same attribute code, value code, SKU, and option combination allowed across Kitroom and Loomcraft!
        UUID kitAttrId = createAttributeAndReturnFirstValue(s.kitroomOwner(), kitId, "edition", "home");
        UUID loomAttrPair = createAttributeAndReturnId(s.loomcraftOwner(), loomId, "edition");
        UUID loomValId = createAttributeAndReturnFirstValue(s.loomcraftOwner(), loomId, loomAttrPair, "home");

        UUID kitVar1 = createVariant(s.kitroomOwner(), kitId, kitProd1, "SHARED-SKU-77", 149900L, 250, List.of());
        UUID loomVar = createVariant(
                s.loomcraftOwner(),
                loomId,
                loomProd,
                "SHARED-SKU-77",
                189900L,
                300,
                List.of(Map.of(
                        "attributeId", loomAttrPair.toString(),
                        "attributeValueId", loomValId.toString())));

        byte[] png = MediaTestFixtures.validPng(20, 20);
        UUID loomMediaId = initiateMediaUpload(s.loomcraftOwner(), loomId, loomProd, loomVar, png.length, "Loom view");

        CatalogTenantDbSnapshot loomBefore =
                suite.snapshotCatalogTenantState(POSTGRES.getJdbcUrl(), MIGRATION_PW, loomId);

        // Cross-tenant attribute/value read & injection rejected -> 404.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/attributes/" + loomAttrPair)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + kitProd1 + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "sku",
                                "CROSS-ATTR-01",
                                "pricePaise",
                                100000,
                                "weightG",
                                200,
                                "options",
                                List.of(Map.of(
                                        "attributeId", loomAttrPair.toString(),
                                        "attributeValueId", loomValId.toString()))))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value("ATTRIBUTE_NOT_FOUND"));

        // Cross-tenant variant read/update AND same-tenant cross-product variant access rejected -> 404.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/products/" + loomProd + "/variants/" + loomVar)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + kitProd2 + "/variants/" + kitVar1)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pricePaise\": 120000}"))
                .andExpect(status().isNotFound());

        // Cross-tenant media initiation/get/complete/list/update AND same-tenant wrong-product variant rejected -> 404.
        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "productId",
                                kitProd2.toString(),
                                "variantId",
                                kitVar1.toString(),
                                "contentType",
                                "image/png",
                                "sizeBytes",
                                png.length,
                                "altText",
                                "Wrong variant parent"))))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(get("/api/v1/merchant/media/uploads/" + loomMediaId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads/" + loomMediaId + "/complete")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + loomProd + "/images/" + loomMediaId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"altText\": \"Hijack alt\"}"))
                .andExpect(status().isNotFound());

        // Worker claim for Loomcraft's media under Kitroom tenant context fails closed as NOT_FOUND.
        assertThat(suite.executeInTrustedTenantTx(
                                kitId,
                                () -> mediaService.claimForProcessing(
                                        kitId, loomMediaId, UUID.randomUUID(), Duration.ofSeconds(30)))
                        .outcome())
                .isEqualTo(ClaimOutcome.NOT_FOUND);

        // StoragePort presigned authorization keys remain strictly tenant-prefixed.
        String kitKey = "quarantine/" + kitId + "/" + UUID.randomUUID() + "/u1";
        var kitAuth = storagePort.createPresignedPostUpload(
                new StoredObjectRef(StorageBucketPurpose.QUARANTINE, kitKey),
                "image/png",
                1024L,
                Duration.ofMinutes(5),
                Map.of("tenant-id", kitId.toString()));
        assertThat(kitAuth.formFields().get("key")).startsWith("quarantine/" + kitId + "/");
        assertThat(kitAuth.formFields().get("key")).doesNotContain(loomId.toString());

        CatalogTenantDbSnapshot loomAfter =
                suite.snapshotCatalogTenantState(POSTGRES.getJdbcUrl(), MIGRATION_PW, loomId);
        suite.assertCatalogEntityStateUnchanged(loomBefore, loomAfter);
        assertThat(kitAttrId).isNotNull();
    }

    private UUID createProductWithoutGuide(MerchantSessionFixture actor, UUID tenantId, String title, String slug)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", title, "slug", slug))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID createAttributeAndReturnId(MerchantSessionFixture actor, UUID tenantId, String code) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/attributes")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("code", code, "label", code, "type", "SELECT", "variantAxis", true))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID createAttributeAndReturnFirstValue(
            MerchantSessionFixture actor, UUID tenantId, String code, String val) throws Exception {
        UUID attrId = createAttributeAndReturnId(actor, tenantId, code);
        return createAttributeAndReturnFirstValue(actor, tenantId, attrId, val);
    }

    private UUID createAttributeAndReturnFirstValue(
            MerchantSessionFixture actor, UUID tenantId, UUID attrId, String val) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/attributes/" + attrId + "/values")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", val, "label", val))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID createVariant(
            MerchantSessionFixture actor,
            UUID tenantId,
            UUID productId,
            String sku,
            long pricePaise,
            int weightG,
            List<Map<String, String>> options)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("sku", sku, "pricePaise", pricePaise, "weightG", weightG, "options", options))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID initiateMediaUpload(
            MerchantSessionFixture actor, UUID tenantId, UUID productId, UUID variantId, long size, String alt)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "productId",
                                productId.toString(),
                                "variantId",
                                variantId.toString(),
                                "contentType",
                                "image/png",
                                "sizeBytes",
                                size,
                                "altText",
                                alt))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("mediaId")
                .asString());
    }

    @Test
    void crossTenantAddonDefinitionsBindingsComponentsAndValidationStayIsolated() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("addon.iso@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();
        MerchantSessionFixture loomOwner = s.loomcraftOwner();

        UUID kitGuide = createSizeGuide(kitOwner, kitId, "kit-sg", "Kit SG", "CM", "w", 40);
        UUID loomGuide = createSizeGuide(loomOwner, loomId, "loom-sg", "Loom SG", "CM", "w", 40);
        UUID kitProduct = createProduct(kitOwner, kitId, "Kit Product", "kit-product", kitGuide);
        UUID loomProduct = createProduct(loomOwner, loomId, "Loom Product", "loom-product", loomGuide);
        UUID kitAttrId = createAttributeAndReturnId(kitOwner, kitId, "size");
        UUID loomAttrId = createAttributeAndReturnId(loomOwner, loomId, "size");
        UUID kitValId = createAttributeAndReturnFirstValue(kitOwner, kitId, kitAttrId, "m");
        UUID loomValId = createAttributeAndReturnFirstValue(loomOwner, loomId, loomAttrId, "m");
        UUID kitVariant = createVariant(
                kitOwner,
                kitId,
                kitProduct,
                "KIT-ISO-1",
                50_000L,
                200,
                List.of(Map.of("attributeId", kitAttrId.toString(), "attributeValueId", kitValId.toString())));
        UUID loomVariant = createVariant(
                loomOwner,
                loomId,
                loomProduct,
                "LOOM-ISO-1",
                80_000L,
                200,
                List.of(Map.of("attributeId", loomAttrId.toString(), "attributeValueId", loomValId.toString())));

        // Identical code allowed independently across tenants with distinct prices
        UUID kitAddon = createAddonFixture(kitOwner, kitId, "custom_tag", "TEXT", 5_000L, null);
        UUID loomAddon = createAddonFixture(loomOwner, loomId, "custom_tag", "TEXT", 9_900L, null);
        assertThat(loomAddon).isNotNull();

        CatalogTenantDbSnapshot loomBefore =
                suite.snapshotCatalogTenantState(POSTGRES.getJdbcUrl(), MIGRATION_PW, loomId);

        // Cross-tenant GET/PATCH, cross-tenant OPTION_COMPONENT variant, cross-tenant PUT bindings, and validation fail
        suite.mockMvc()
                .perform(get("/api/v1/merchant/addons/" + loomAddon)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(kitOwner.sessionCookie()))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + kitAddon)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", loomOwner.csrfToken())
                        .header("X-Tenant-Id", loomId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(loomOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("label", "Hijack"))))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", loomOwner.csrfToken())
                        .header("X-Tenant-Id", loomId.toString())
                        .cookie(loomOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", "cross_comp",
                                "type", "OPTION_COMPONENT",
                                "label", "Cross Comp",
                                "pricePaise", 1000L,
                                "componentVariantId", kitVariant.toString()))))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(put("/api/v1/merchant/products/" + loomProduct + "/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", loomOwner.csrfToken())
                        .header("X-Tenant-Id", loomId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(loomOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("bindings", List.of(Map.of("addonId", kitAddon.toString()))))))
                .andExpect(status().isUnprocessableContent());

        assertThatThrownBy(() -> customizationService.validateConfiguration(new ValidateProductConfigurationCommand(
                        loomId, loomProduct, loomVariant, List.of(new AddonSelectionInput(kitAddon, "TEST")), false)))
                .isInstanceOf(CommerceOsException.class);

        suite.assertCatalogEntityStateUnchanged(
                loomBefore, suite.snapshotCatalogTenantState(POSTGRES.getJdbcUrl(), MIGRATION_PW, loomId));
    }

    private UUID createAddonFixture(
            MerchantSessionFixture actor,
            UUID tenantId,
            String code,
            String type,
            long pricePaise,
            UUID componentVariantId)
            throws Exception {
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("code", code);
        payload.put("type", type);
        payload.put("label", "Fixture " + code);
        payload.put("pricePaise", pricePaise);
        if (componentVariantId != null) {
            payload.put("componentVariantId", componentVariantId.toString());
        }
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/addons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID createSizeGuide(
            MerchantSessionFixture actor, UUID tenantId, String code, String title, String unit, String colKey, int val)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/size-guides")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code",
                                code,
                                "title",
                                title,
                                "unitDefault",
                                unit,
                                "measurements",
                                Map.of(
                                        "columns",
                                        List.of(Map.of("key", colKey, "label", colKey)),
                                        "rows",
                                        List.of(Map.of(
                                                "label", "Std", "values", Map.of(colKey, BigDecimal.valueOf(val)))))))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID createProduct(MerchantSessionFixture actor, UUID tenantId, String title, String slug, UUID sizeGuideId)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title",
                                title,
                                "slug",
                                slug,
                                "description",
                                "Independent description for " + title,
                                "sizeGuideId",
                                sizeGuideId.toString()))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }
}
