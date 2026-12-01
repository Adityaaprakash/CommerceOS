package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.VariantSnapshot;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.tenancy.application.SystemRole;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
 * Integration tests covering domain-neutral attribute definitions, SKU variant management,
 * deterministic order-independent option signatures, integer-paise money validation,
 * shipping weights & dimensions, RBAC, optimistic concurrency, concurrent SKU races,
 * entitlement limits, and archived product restrictions.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class CatalogVariantAndAttributeIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_4xL9qM2v";
    private static final String MIGRATION_PW = "TestMigPw_8rN3wP6k";
    private static final String RUNTIME_PW = "TestAppPw_1cT7bZ5y";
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
    private CatalogReadFacade catalogReadFacade;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        suite.resetTransientHarnessState(Instant.parse("2026-12-01T12:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void supportsGenericAttributesOrderIndependentOptionSignaturesAndReadFacade() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("var.owner@commerceos.test", "VarOwner!2026A", "Variant Owner"));
        StoreFixture store = suite.provisionPublishedStore("varstore", "Var Store", owner.userId());
        UUID tenantId = store.tenantId();
        UUID productId = createDraftProduct(owner, tenantId, "Domain Neutral Vessel", "domain-neutral-vessel");

        JsonNode capAttr = createAttribute(
                owner,
                tenantId,
                Map.of(
                        "code",
                        "capacity",
                        "label",
                        "Capacity",
                        "type",
                        "SELECT",
                        "filterable",
                        true,
                        "variantAxis",
                        true,
                        "values",
                        List.of(Map.of("code", "500ml", "label", "500 ml", "sortOrder", 1))));
        JsonNode finAttr = createAttribute(
                owner,
                tenantId,
                Map.of(
                        "code",
                        "finish",
                        "label",
                        "Finish",
                        "type",
                        "SELECT",
                        "filterable",
                        true,
                        "variantAxis",
                        true,
                        "values",
                        List.of(Map.of("code", "matte", "label", "Matte", "sortOrder", 1))));
        JsonNode noteAttr = createAttribute(
                owner,
                tenantId,
                Map.of(
                        "code", "care_note",
                        "label", "Care Note",
                        "type", "TEXT",
                        "filterable", false,
                        "variantAxis", false));

        UUID capAttrId = UUID.fromString(capAttr.get("id").asString());
        UUID capValId = UUID.fromString(capAttr.get("values").get(0).get("id").asString());
        UUID finAttrId = UUID.fromString(finAttr.get("id").asString());
        UUID finValId = UUID.fromString(finAttr.get("values").get(0).get("id").asString());
        UUID noteAttrId = UUID.fromString(noteAttr.get("id").asString());

        UUID noteValId = createAttributeValue(owner, tenantId, noteAttrId, "handwash", "Handwash Only");
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "sku",
                                "VES-NOTE-01",
                                "pricePaise",
                                129900,
                                "weightG",
                                350,
                                "options",
                                List.of(Map.of(
                                        "attributeId", noteAttrId.toString(),
                                        "attributeValueId", noteValId.toString()))))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value("ATTRIBUTE_NOT_VARIANT_AXIS"));

        MvcResult createdRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "sku",
                                "ves-500-matte",
                                "pricePaise",
                                149900,
                                "compareAtPaise",
                                179900,
                                "currency",
                                "INR",
                                "weightG",
                                420,
                                "dimensions",
                                Map.of("unit", "CM", "length", 8.5, "width", 8.5, "height", 24.0),
                                "options",
                                List.of(
                                        Map.of(
                                                "attributeId", finAttrId.toString(),
                                                "attributeValueId", finValId.toString()),
                                        Map.of(
                                                "attributeId", capAttrId.toString(),
                                                "attributeValueId", capValId.toString()))))))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.sku").value("VES-500-MATTE"))
                .andExpect(jsonPath("$.pricePaise").value(149900))
                .andExpect(jsonPath("$.compareAtPaise").value(179900))
                .andReturn();
        JsonNode created = jsonMapper.readTree(createdRes.getResponse().getContentAsString());
        UUID variantId = UUID.fromString(created.get("id").asString());
        assertThat(created.get("optionSignature").asString())
                .contains(capAttrId.toString())
                .contains(finAttrId.toString());

        // Reversed option pair order produces identical deterministic signature -> 409 CONFLICT.
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "sku",
                                "VES-500-MATTE-ALT",
                                "pricePaise",
                                149900,
                                "weightG",
                                420,
                                "options",
                                List.of(
                                        Map.of(
                                                "attributeId", capAttrId.toString(),
                                                "attributeValueId", capValId.toString()),
                                        Map.of(
                                                "attributeId", finAttrId.toString(),
                                                "attributeValueId", finValId.toString()))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        Optional<VariantSnapshot> snapshot = catalogReadFacade.findVariantSnapshot(tenantId, variantId);
        assertThat(snapshot).isPresent();
        assertThat(snapshot.get().sku()).isEqualTo("VES-500-MATTE");
        assertThat(snapshot.get().pricePaise()).isEqualTo(149900L);
    }

    @Test
    void enforcesAttributeAndVariantRbacAcrossFinanceAndCatalogRoles() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("vrbac.own@commerceos.test", "VrbacOwn!2026A", "VRBAC Owner"));
        StoreFixture store = suite.provisionPublishedStore("vrbacstore", "VRBAC Store", owner.userId());
        UUID tenantId = store.tenantId();
        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture finance = suite.enrollMfa(
                suite.registerAndVerifyMerchant("vrbac.fin@commerceos.test", "VrbacFin!2026A", "VRBAC Finance"));
        suite.inviteAndAccept(owner, tenantId, finance.email(), SystemRole.FINANCE, List.of(), finance);
        UUID productId = createDraftProduct(owner, tenantId, "RBAC Product", "rbac-product");

        createAttribute(
                owner,
                tenantId,
                Map.of("code", "material", "label", "Material", "type", "SELECT", "variantAxis", true));

        suite.mockMvc()
                .perform(get("/api/v1/merchant/attributes")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(finance.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));

        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", finance.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(finance.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("sku", "FIN-BLOCKED", "pricePaise", 1000, "weightG", 50))))
                .andExpect(status().isForbidden());
    }

    @Test
    void enforcesPricingWeightSignatureValidationOptimisticLockingAndEntitlements() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("val.owner@commerceos.test", "ValOwner!2026A", "Val Owner"));
        StoreFixture store = suite.provisionPublishedStore("valstore", "Val Store", owner.userId());
        UUID tenantId = store.tenantId();
        UUID productId = createDraftProduct(owner, tenantId, "Simple Goods", "simple-goods");

        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "sku", "BAD-01",
                                "pricePaise", -10,
                                "compareAtPaise", 100,
                                "currency", "USD",
                                "weightG", 0))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        MvcResult defRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("sku", "SIMPLE-DEF-01", "pricePaise", 0, "weightG", 150))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.optionSignature").value("DEFAULT"))
                .andReturn();
        UUID variantId = UUID.fromString(jsonMapper
                .readTree(defRes.getResponse().getContentAsString())
                .get("id")
                .asString());

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/variants/" + variantId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pricePaise\": 59900}"))
                .andExpect(status().isPreconditionFailed());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/variants/" + variantId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"99\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pricePaise\": 59900}"))
                .andExpect(status().isPreconditionFailed());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/variants/" + variantId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pricePaise\": 59900}"))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.pricePaise").value(59900));

        entitlementFixture.setSkuLimitOverride(tenantId, 0L);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("sku", "QUOTA-BLOCKED", "pricePaise", 1000, "weightG", 100))))
                .andExpect(status().isForbidden());
        entitlementFixture.clearOverrides();

        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk());

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/variants/" + variantId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pricePaise\": 49900}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
    }

    @Test
    void concurrentDuplicateSkuCreationSerializesCleanly() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("race.owner@commerceos.test", "RaceOwner!2026A", "Race Owner"));
        StoreFixture store = suite.provisionPublishedStore("racestore", "Race Store", owner.userId());
        UUID tenantId = store.tenantId();
        UUID productA = createDraftProduct(owner, tenantId, "Product A", "product-a");
        UUID productB = createDraftProduct(owner, tenantId, "Product B", "product-b");

        Callable<Integer> createSkuOnA = () -> suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productA + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("sku", "RACE-SKU-1", "pricePaise", 100000, "weightG", 200))))
                .andReturn()
                .getResponse()
                .getStatus();
        Callable<Integer> createSameSkuOnB = () -> suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productB + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("sku", "RACE-SKU-1", "pricePaise", 120000, "weightG", 250))))
                .andReturn()
                .getResponse()
                .getStatus();

        List<Integer> createStatuses =
                suite.runConcurrently(List.of(createSkuOnA, createSameSkuOnB), Duration.ofSeconds(15));
        assertThat(createStatuses).containsExactlyInAnyOrder(201, 409);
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
                                "hsnCode", "61091000",
                                "countryOfOrigin", "IN"))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .get("id")
                .asString());
    }

    private JsonNode createAttribute(MerchantSessionFixture owner, UUID tenantId, Map<String, Object> body)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/attributes")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }

    private UUID createAttributeValue(
            MerchantSessionFixture owner, UUID tenantId, UUID attributeId, String code, String label) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/attributes/" + attributeId + "/values")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code, "label", label))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .get("id")
                .asString());
    }
}
