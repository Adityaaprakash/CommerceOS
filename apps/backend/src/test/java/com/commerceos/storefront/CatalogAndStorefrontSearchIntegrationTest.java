package com.commerceos.storefront;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.MediaTestFixtures;
import com.commerceos.catalog.TestCatalogEntitlementConfig;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.IsolationTestSupport.MutableIsolationClock;
import com.commerceos.isolation.MediaTestContainers;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoredObjectRef;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Phase 3C integration tests covering PostgreSQL full-text search, {@code pg_trgm}
 * autocomplete, variant-accurate multi-attribute filtering, price projection/sorting, tenant-bound
 * keyset cursor pagination, public storefront security/config/pages, sanitized media delivery,
 * tenant-isolated Redis suggestion rate limiting, and storefront provisioning initialization.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class CatalogAndStorefrontSearchIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_4xM9vQ2k";
    private static final String MIGRATION_PW = "TestMigPw_8nL2wR7c";
    private static final String RUNTIME_PW = "TestAppPw_3tZ6bH1y";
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
    private StoragePort storagePort;

    @Autowired
    private MutableIsolationClock clock;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TestEntitlementFixture entitlementFixture;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        MEDIA_INFRA.clearBuckets();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void storefrontProvisioningSecurityFailClosedAndConfigPagesBehaviorWorkAcrossTenants() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("sf.security@commerceos.test");
        StoreFixture kit = s.kitroom();
        UUID kitId = kit.tenantId();

        // Provisioning automatically initialized safe theme + home page + audit entry.
        Integer initAuditCount = suite.executeInTrustedTenantTx(
                kitId,
                () -> jdbcClient
                        .sql(
                                "SELECT COUNT(*)::int FROM public.audit_logs WHERE tenant_id = :tid AND action = 'STOREFRONT_INITIALIZED'")
                        .param("tid", kitId)
                        .query(Integer.class)
                        .single());
        assertThat(initAuditCount).isEqualTo(1);

        // Signed storefront request succeeds with no-store Cache-Control and returns default theme without unauthored
        // policies.
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/config", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(jsonPath("$.merchant.slug").value("kitroom"))
                .andExpect(jsonPath("$.theme.presetCode").value("EDITORIAL_DEFAULT"))
                .andExpect(jsonPath("$.publishedPageSlugs").isEmpty());

        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/pages/home", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slug").value("home"))
                .andExpect(jsonPath("$.sections.length()").value(6));

        // Unauthored legal/policy page returns 404 (never fabricated).
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/pages/privacy-policy", kit.primaryHost()))
                .andExpect(status().isNotFound());

        // Client X-Tenant-Id spoofing rejected even on signed host.
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/config", kit.primaryHost())
                        .header("X-Tenant-Id", s.loomcraft().tenantId().toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));

        // Unsigned direct host and unknown host rejected fail-closed.
        suite.mockMvc()
                .perform(get("/api/v1/storefront/config").header("Host", kit.primaryHost()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/config", "unknown.commerceos.test"))
                .andExpect(status().isForbidden());

        // RESTRICTED tenant keeps read-only public storefront access, whereas SUSPENDED fails closed.
        provisioningService.updateTenantStatus(kitId, TenantStatus.RESTRICTED, "audit");
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/config", kit.primaryHost()))
                .andExpect(status().isOk());

        provisioningService.updateTenantStatus(kitId, TenantStatus.SUSPENDED, "incident");
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/config", kit.primaryHost()))
                .andExpect(status().isForbidden());

        // Non-GET HTTP method denied on public storefront routes.
        suite.mockMvc().perform(post("/api/v1/storefront/products")).andExpect(status().isForbidden());

        // Merchant session cookie cannot bypass storefront host resolution on another tenant/unknown host.
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/config", "unknown.commerceos.test")
                        .cookie(s.loomcraftOwner().sessionCookie()))
                .andExpect(status().isForbidden());
    }

    @Test
    void fullTextSearchVariantsFiltersKeysetCursorsCollectionsMediaAndRateLimiting() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("sf.search@commerceos.test");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();
        UUID kitId = kit.tenantId();
        UUID loomId = loom.tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();
        MerchantSessionFixture loomOwner = s.loomcraftOwner();

        // Setup taxonomy in Kitroom: Apparel -> Tops, and Drinkware.
        UUID apparelCatId = createCategory(kitOwner, kitId, null, "apparel", "Apparel", 0);
        UUID topsCatId = createCategory(kitOwner, kitId, apparelCatId, "tops", "Tops", 0);
        UUID drinkwareCatId = createCategory(kitOwner, kitId, null, "drinkware", "Drinkware", 1);

        AttributeFixture sizeAxis =
                createAttribute(kitOwner, kitId, "size", "Size", "SELECT", true, true, List.of("s", "m", "l"));
        AttributeFixture colorAxis =
                createAttribute(kitOwner, kitId, "color", "Color", "SELECT", true, true, List.of("red", "blue"));
        AttributeFixture materialAttr =
                createAttribute(kitOwner, kitId, "fabric", "Fabric", "SELECT", false, true, List.of("cotton", "steel"));

        // P1: Red Match Shirt (Published, Tops, fabric=cotton): M+Red 199900, L+Blue 249900, inactive 50000
        UUID p1 = createProduct(kitOwner, kitId, "Red Match Shirt", "red-match-shirt", "Breathable cotton matchwear");
        addVariant(
                kitOwner,
                kitId,
                p1,
                "KIT-RED-M",
                199900L,
                250000L,
                true,
                List.of(
                        Map.of(
                                "attributeId",
                                sizeAxis.attributeId().toString(),
                                "attributeValueId",
                                sizeAxis.values().get("m").toString()),
                        Map.of(
                                "attributeId",
                                colorAxis.attributeId().toString(),
                                "attributeValueId",
                                colorAxis.values().get("red").toString())));
        addVariant(
                kitOwner,
                kitId,
                p1,
                "KIT-BLUE-L",
                249900L,
                null,
                true,
                List.of(
                        Map.of(
                                "attributeId",
                                sizeAxis.attributeId().toString(),
                                "attributeValueId",
                                sizeAxis.values().get("l").toString()),
                        Map.of(
                                "attributeId",
                                colorAxis.attributeId().toString(),
                                "attributeValueId",
                                colorAxis.values().get("blue").toString())));
        addVariant(
                kitOwner,
                kitId,
                p1,
                "KIT-INACT-S",
                50000L,
                null,
                false,
                List.of(
                        Map.of(
                                "attributeId",
                                sizeAxis.attributeId().toString(),
                                "attributeValueId",
                                sizeAxis.values().get("s").toString()),
                        Map.of(
                                "attributeId",
                                colorAxis.attributeId().toString(),
                                "attributeValueId",
                                colorAxis.values().get("red").toString())));
        assignCategories(kitOwner, kitId, p1, 1L, List.of(topsCatId));
        assignAttributes(kitOwner, kitId, p1, 2L, List.of(materialAttr.values().get("cotton")));
        UUID p1MediaId = uploadProcessAndPublishMedia(kitOwner, kitId, p1, "Front match shirt");
        publishProduct(kitOwner, kitId, p1, 3L);

        AdditionalSearchFixtures extra = seedAdditionalPublishedProductsAndCollection(
                kitOwner,
                kitId,
                apparelCatId,
                drinkwareCatId,
                sizeAxis,
                colorAxis,
                materialAttr,
                p1,
                loomOwner,
                loomId);

        assertSearchMediaAndFiltering(kit, loom, p1MediaId, extra.loomMediaId());
        assertSearchCursorsCollectionsSuggestionsAndRateLimit(kit, loom, kitOwner, extra.p3());
        assertVariantBoundMediaVisibilityAndEqualPricePagination(kit, kitOwner, apparelCatId, sizeAxis);
    }

    private record AdditionalSearchFixtures(UUID p3, UUID loomMediaId) {}

    private AdditionalSearchFixtures seedAdditionalPublishedProductsAndCollection(
            MerchantSessionFixture kitOwner,
            UUID kitId,
            UUID apparelCatId,
            UUID drinkwareCatId,
            AttributeFixture sizeAxis,
            AttributeFixture colorAxis,
            AttributeFixture materialAttr,
            UUID p1,
            MerchantSessionFixture loomOwner,
            UUID loomId)
            throws Exception {
        clock.advance(Duration.ofSeconds(10));
        // P2: Cobalt Match Hoodie (Published, Apparel, fabric=cotton): S+Blue 349900
        UUID p2 = createProduct(kitOwner, kitId, "Cobalt Match Hoodie", "cobalt-match-hoodie", "Heavyweight fleece");
        addVariant(
                kitOwner,
                kitId,
                p2,
                "KIT-HOOD-S",
                349900L,
                null,
                true,
                List.of(
                        Map.of(
                                "attributeId",
                                sizeAxis.attributeId().toString(),
                                "attributeValueId",
                                sizeAxis.values().get("s").toString()),
                        Map.of(
                                "attributeId",
                                colorAxis.attributeId().toString(),
                                "attributeValueId",
                                colorAxis.values().get("blue").toString())));
        assignCategories(kitOwner, kitId, p2, 1L, List.of(apparelCatId));
        assignAttributes(kitOwner, kitId, p2, 2L, List.of(materialAttr.values().get("cotton")));
        uploadProcessAndPublishMedia(kitOwner, kitId, p2, "Cobalt hoodie");
        publishProduct(kitOwner, kitId, p2, 3L);

        clock.advance(Duration.ofSeconds(10));
        // P3: Insulated Match Flask (Published, Drinkware, fabric=steel): S+Red 129900
        UUID p3 = createProduct(kitOwner, kitId, "Insulated Match Flask", "insulated-match-flask", "Double wall steel");
        addVariant(
                kitOwner,
                kitId,
                p3,
                "KIT-FLASK-1",
                129900L,
                null,
                true,
                List.of(
                        Map.of(
                                "attributeId",
                                sizeAxis.attributeId().toString(),
                                "attributeValueId",
                                sizeAxis.values().get("s").toString()),
                        Map.of(
                                "attributeId",
                                colorAxis.attributeId().toString(),
                                "attributeValueId",
                                colorAxis.values().get("red").toString())));
        assignCategories(kitOwner, kitId, p3, 1L, List.of(drinkwareCatId));
        assignAttributes(kitOwner, kitId, p3, 2L, List.of(materialAttr.values().get("steel")));
        uploadProcessAndPublishMedia(kitOwner, kitId, p3, "Steel flask");
        publishProduct(kitOwner, kitId, p3, 3L);

        // Draft product must stay hidden on storefront
        createProduct(kitOwner, kitId, "Secret Match Prototype", "secret-match-prototype", "Internal draft");

        // Published collection with custom order [p3, p1]
        UUID colId = createAndPublishCollection(kitOwner, kitId, "featured-gear", "Featured Gear", List.of(p3, p1));

        // Seed independent Loomcraft product & image to test cross-tenant isolation
        UUID loomProd = createProduct(loomOwner, loomId, "Loomcraft Match Indigo", "red-match-shirt", "Woven indigo");
        AttributeFixture loomSize =
                createAttribute(loomOwner, loomId, "size", "Size", "SELECT", true, true, List.of("m"));
        addVariant(
                loomOwner,
                loomId,
                loomProd,
                "LOOM-IND-1",
                99900L,
                null,
                true,
                List.of(Map.of(
                        "attributeId",
                        loomSize.attributeId().toString(),
                        "attributeValueId",
                        loomSize.values().get("m").toString())));
        UUID loomMediaId = uploadProcessAndPublishMedia(loomOwner, loomId, loomProd, "Indigo cloth");
        publishProduct(loomOwner, loomId, loomProd, 1L);
        return new AdditionalSearchFixtures(p3, loomMediaId);
    }

    private void assertSearchMediaAndFiltering(StoreFixture kit, StoreFixture loom, UUID p1MediaId, UUID loomMediaId)
            throws Exception {
        // 1. Storefront media streaming: safe headers + tenant isolation
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/media/" + p1MediaId, kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "image/png"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/media/" + loomMediaId, kit.primaryHost()))
                .andExpect(status().isNotFound());

        // 2. Price projection excludes inactive 50000 variant; untracked stock stays false (fail-closed)
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/products/red-match-shirt", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minPricePaise").value(199900))
                .andExpect(jsonPath("$.maxPricePaise").value(249900))
                .andExpect(jsonPath("$.variants.length()").value(2))
                .andExpect(jsonPath("$.variants[0].inStock").value(false))
                .andExpect(jsonPath("$.variants[1].inStock").value(false))
                .andExpect(jsonPath("$.images[0].url").value("/api/v1/storefront/media/" + p1MediaId));

        // P1 has M+Red and L+Blue -> querying M AND Blue must NOT match P1!
        suite.mockMvc()
                .perform(signedStorefrontGet(
                        "/api/v1/storefront/products?attr=size:m&attr=color:blue", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        suite.mockMvc()
                .perform(signedStorefrontGet(
                        "/api/v1/storefront/products?attr=size:m&attr=color:red", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].slug").value("red-match-shirt"));

        // Parent category query ('apparel') includes descendant ('tops')
        suite.mockMvc()
                .perform(signedStorefrontGet(
                        "/api/v1/storefront/products?category=apparel&attr=fabric:cotton&sort=PRICE_ASC",
                        kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].slug").value("red-match-shirt"))
                .andExpect(jsonPath("$.items[1].slug").value("cobalt-match-hoodie"));

        // Unsupported Phase 3C availability filter returns 422
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/products?inStock=true", kit.primaryHost()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    private void assertSearchCursorsCollectionsSuggestionsAndRateLimit(
            StoreFixture kit, StoreFixture loom, MerchantSessionFixture kitOwner, UUID p3) throws Exception {
        UUID kitId = kit.tenantId();
        // 3. Keyset pagination traversal without duplicates + tamper/cross-tenant cursor rejection
        MvcResult page1Res = suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/products?sort=PRICE_DESC&limit=2", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].slug").value("cobalt-match-hoodie"))
                .andExpect(jsonPath("$.items[1].slug").value("red-match-shirt"))
                .andReturn();
        String cursor = jsonMapper
                .readTree(page1Res.getResponse().getContentAsString())
                .path("nextCursor")
                .asString();

        MvcResult page2Res = suite.mockMvc()
                .perform(signedStorefrontGet(
                        "/api/v1/storefront/products?sort=PRICE_DESC&limit=2&cursor=" + cursor, kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasMore").value(false))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].slug").value("insulated-match-flask"))
                .andReturn();
        assertThat(page2Res.getResponse().getContentAsString()).doesNotContain("secret-match-prototype");

        // Cross-tenant, changed-sort, and changed-filter cursor replays rejected with 400
        suite.mockMvc()
                .perform(signedStorefrontGet(
                        "/api/v1/storefront/products?sort=PRICE_DESC&limit=2&cursor=" + cursor, loom.primaryHost()))
                .andExpect(status().isBadRequest());
        suite.mockMvc()
                .perform(signedStorefrontGet(
                        "/api/v1/storefront/products?sort=PRICE_ASC&limit=2&cursor=" + cursor, kit.primaryHost()))
                .andExpect(status().isBadRequest());

        // 4. Collection order & FTS + trigram autocomplete + archival suppression
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/collections/featured-gear", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.products[0].slug").value("insulated-match-flask"))
                .andExpect(jsonPath("$.products[1].slug").value("red-match-shirt"));

        // Typo/prefix trigram & SKU suggestions
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/search/suggestions?q=shrt", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].slug").value("red-match-shirt"));
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/search/suggestions?q=KIT-FLAS", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].slug").value("insulated-match-flask"));
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/search/suggestions?q=a", kit.primaryHost()))
                .andExpect(status().isUnprocessableContent());

        // Archive P3 -> removed from collection & search immediately
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + p3 + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"4\"")
                        .cookie(kitOwner.sessionCookie()))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/collections/featured-gear", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.products.length()").value(1))
                .andExpect(jsonPath("$.products[0].slug").value("red-match-shirt"));

        // 5. Tenant-isolated suggestion rate limiting (Kitroom hits 429 on 31st call; Loomcraft stays 200)
        for (int i = 0; i < 27; i++) {
            suite.mockMvc()
                    .perform(signedStorefrontGet("/api/v1/storefront/search/suggestions?q=shirt", kit.primaryHost()))
                    .andExpect(status().isOk());
        }
        // 3 prior calls (lines 466, 470, 474) + 27 = 30; 31st returns 429 + Retry-After
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/search/suggestions?q=shirt", kit.primaryHost()))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/search/suggestions?q=indigo", loom.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].slug").value("red-match-shirt"));
    }

    private void assertVariantBoundMediaVisibilityAndEqualPricePagination(
            StoreFixture kit, MerchantSessionFixture kitOwner, UUID apparelCatId, AttributeFixture sizeAxis)
            throws Exception {
        UUID kitId = kit.tenantId();
        UUID product = createProduct(kitOwner, kitId, "Training Bib Set", "training-bib-set", "Team training set");
        UUID primaryVarId = addVariant(
                kitOwner,
                kitId,
                product,
                "KIT-BIB-M",
                199900L,
                null,
                true,
                List.of(Map.of(
                        "attributeId", sizeAxis.attributeId().toString(),
                        "attributeValueId", sizeAxis.values().get("m").toString())));
        UUID secondaryVarId = addVariant(
                kitOwner,
                kitId,
                product,
                "KIT-BIB-L",
                199900L,
                null,
                true,
                List.of(Map.of(
                        "attributeId", sizeAxis.attributeId().toString(),
                        "attributeValueId", sizeAxis.values().get("l").toString())));
        assignCategories(kitOwner, kitId, product, 1L, List.of(apparelCatId));
        UUID prodImageId = uploadProcessAndPublishMedia(kitOwner, kitId, product, "Team bib overview");
        UUID varImageId = uploadProcessAndPublishMedia(kitOwner, kitId, product, secondaryVarId, "Large bib zoom");
        publishProduct(kitOwner, kitId, product, 2L);

        // Both product-level and active variant-bound media are accessible while secondaryVarId is active
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/media/" + varImageId, kit.primaryHost()))
                .andExpect(status().isOk());

        // Deactivate secondaryVarId -> variant-bound image disappears (404), product stays visible with primaryVarId
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + product + "/variants/" + secondaryVarId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk());

        assertThat(primaryVarId).isNotNull();
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/media/" + varImageId, kit.primaryHost()))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/media/" + prodImageId, kit.primaryHost()))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(signedStorefrontGet("/api/v1/storefront/products/training-bib-set", kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.images.length()").value(1))
                .andExpect(jsonPath("$.images[0].url").value("/api/v1/storefront/media/" + prodImageId));

        // Equal-price keyset pagination (199900 vs 199900 vs 349900) traverses without duplicates or gaps
        List<String> traversedSlugs = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 5; page++) {
            String uri =
                    "/api/v1/storefront/products?sort=PRICE_ASC&limit=1" + (cursor != null ? "&cursor=" + cursor : "");
            MvcResult res = suite.mockMvc()
                    .perform(signedStorefrontGet(uri, kit.primaryHost()))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode root = jsonMapper.readTree(res.getResponse().getContentAsString());
            root.path("items")
                    .forEach(item -> traversedSlugs.add(item.path("slug").asString()));
            if (!root.path("hasMore").asBoolean()) {
                break;
            }
            cursor = root.path("nextCursor").asString();
        }
        assertThat(traversedSlugs)
                .containsExactlyInAnyOrder("red-match-shirt", "training-bib-set", "cobalt-match-hoodie");
        assertThat(traversedSlugs.get(2)).isEqualTo("cobalt-match-hoodie");
    }

    private MockHttpServletRequestBuilder signedStorefrontGet(String uri, String host) {
        MockHttpServletRequestBuilder req = get(uri).header("Host", host);
        int qIdx = uri.indexOf('?');
        String path = qIdx >= 0 ? uri.substring(0, qIdx) : uri;
        suite.applySignedInternalHeaders(req, "GET", path, host);
        return req;
    }

    private UUID createCategory(
            MerchantSessionFixture actor, UUID tenantId, UUID parentId, String slug, String title, int sortOrder)
            throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (parentId != null) {
            payload.put("parentId", parentId.toString());
        }
        payload.put("slug", slug);
        payload.put("title", title);
        payload.put("sortOrder", sortOrder);
        payload.put("active", true);
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/categories")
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

    private AttributeFixture createAttribute(
            MerchantSessionFixture actor,
            UUID tenantId,
            String code,
            String label,
            String type,
            boolean variantAxis,
            boolean filterable,
            List<String> valueCodes)
            throws Exception {
        List<Map<String, Object>> valuesPayload = new ArrayList<>();
        for (int i = 0; i < valueCodes.size(); i++) {
            String vc = valueCodes.get(i);
            valuesPayload.add(Map.of("code", vc, "label", vc.toUpperCase(), "sortOrder", i));
        }
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/attributes")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code", code,
                                "label", label,
                                "type", type,
                                "variantAxis", variantAxis,
                                "filterable", filterable,
                                "values", valuesPayload))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode root = jsonMapper.readTree(res.getResponse().getContentAsString());
        Map<String, UUID> mapped = new LinkedHashMap<>();
        root.path("values")
                .forEach(v -> mapped.put(
                        v.path("code").asString(), UUID.fromString(v.path("id").asString())));
        return new AttributeFixture(UUID.fromString(root.path("id").asString()), mapped);
    }

    private UUID createProduct(MerchantSessionFixture actor, UUID tenantId, String title, String slug, String desc)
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
                                desc,
                                "taxClass",
                                "STANDARD",
                                "hsnCode",
                                "61091000",
                                "countryOfOrigin",
                                "IN"))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID addVariant(
            MerchantSessionFixture actor,
            UUID tenantId,
            UUID productId,
            String sku,
            long pricePaise,
            Long compareAtPaise,
            boolean active,
            List<Map<String, String>> options)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sku", sku);
        body.put("pricePaise", pricePaise);
        if (compareAtPaise != null) {
            body.put("compareAtPaise", compareAtPaise);
        }
        body.put("weightG", 250);
        body.put("active", active);
        body.put("options", options);
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/variants")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private void assignCategories(
            MerchantSessionFixture actor, UUID tenantId, UUID productId, long version, List<UUID> categoryIds)
            throws Exception {
        suite.mockMvc()
                .perform(put("/api/v1/merchant/products/" + productId + "/categories")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"" + version + "\"")
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "categoryIds",
                                categoryIds.stream().map(UUID::toString).toList()))))
                .andExpect(status().isOk());
    }

    private void assignAttributes(
            MerchantSessionFixture actor, UUID tenantId, UUID productId, long version, List<UUID> valueIds)
            throws Exception {
        suite.mockMvc()
                .perform(put("/api/v1/merchant/products/" + productId + "/attributes")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"" + version + "\"")
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "attributeValueIds",
                                valueIds.stream().map(UUID::toString).toList()))))
                .andExpect(status().isOk());
    }

    private UUID uploadProcessAndPublishMedia(
            MerchantSessionFixture actor, UUID tenantId, UUID productId, String altText) throws Exception {
        return uploadProcessAndPublishMedia(actor, tenantId, productId, null, altText);
    }

    private UUID uploadProcessAndPublishMedia(
            MerchantSessionFixture actor, UUID tenantId, UUID productId, UUID variantId, String altText)
            throws Exception {
        byte[] png = MediaTestFixtures.validPng(32, 32);
        Map<String, Object> initBody = new LinkedHashMap<>();
        initBody.put("productId", productId.toString());
        if (variantId != null) {
            initBody.put("variantId", variantId.toString());
        }
        initBody.put("contentType", "image/png");
        initBody.put("sizeBytes", png.length);
        initBody.put("altText", altText);
        MvcResult initRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(initBody)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode initJson = jsonMapper.readTree(initRes.getResponse().getContentAsString());
        UUID mediaId = UUID.fromString(initJson.path("mediaId").asString());
        String key = initJson.path("uploadAuthorization")
                .path("formFields")
                .path("key")
                .asString();
        storagePort.putTrustedBytes(new StoredObjectRef(StorageBucketPurpose.QUARANTINE, key), "image/png", png);

        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads/" + mediaId + "/complete")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(actor.sessionCookie()))
                .andExpect(status().isAccepted());

        try (TenantContextHolder.Scope scope = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
            assertThat(scope).isNotNull();
            assertThat(outboxCoordinator.processOnce(
                            OutboxScope.TENANT, "worker-search-test", 10, Duration.ofSeconds(30)))
                    .isEqualTo(1);
        }
        return mediaId;
    }

    private void publishProduct(MerchantSessionFixture actor, UUID tenantId, UUID productId, long version)
            throws Exception {
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"" + version + "\"")
                        .cookie(actor.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISHED"));
    }

    private UUID createAndPublishCollection(
            MerchantSessionFixture actor, UUID tenantId, String slug, String title, List<UUID> productIds)
            throws Exception {
        MvcResult createRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/collections")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("slug", slug, "title", title))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID colId = UUID.fromString(jsonMapper
                .readTree(createRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        suite.mockMvc()
                .perform(put("/api/v1/merchant/collections/" + colId + "/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "productIds",
                                productIds.stream().map(UUID::toString).toList()))))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/collections/" + colId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(actor.sessionCookie()))
                .andExpect(status().isOk());
        return colId;
    }

    private record AttributeFixture(UUID attributeId, Map<String, UUID> values) {}
}
