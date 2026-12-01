package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.TestCatalogEntitlementConfig.TestEntitlementFixture;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CatalogTenantDbSnapshot;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Integration tests covering Phase 3C attribute editing/cardinality, acyclic category trees,
 * concurrent category reparent race serialization, manual collection ordering/lifecycle, and
 * cross-tenant taxonomy isolation.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class CatalogCategoryAndCollectionIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_9mQ4xV7k";
    private static final String MIGRATION_PW = "TestMigPw_3pL8wK5c";
    private static final String RUNTIME_PW = "TestAppPw_8tZ2bH6y";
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
    private TenantProvisioningService provisioningService;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TestEntitlementFixture entitlementFixture;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        suite.resetTransientHarnessState(Instant.parse("2026-12-01T12:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void attributesSupportSafePatchingCardinalityRulesAndAxisSwitchProtection() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cat.attr@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        UUID productId = createProduct(owner, kitId, "Everyday Carrier", "everyday-carrier");

        // Multi-value SELECT descriptive attribute
        JsonNode materialAttr = createAttribute(
                owner,
                kitId,
                "material",
                "Material",
                "SELECT",
                false,
                true,
                List.of(Map.of("code", "cotton", "label", "Cotton"), Map.of("code", "linen", "label", "Linen")));
        UUID matId = UUID.fromString(materialAttr.path("id").asString());
        UUID cottonValId =
                UUID.fromString(materialAttr.path("values").get(0).path("id").asString());
        UUID linenValId =
                UUID.fromString(materialAttr.path("values").get(1).path("id").asString());

        // Single-value TEXT descriptive attribute
        JsonNode careAttr = createAttribute(
                owner,
                kitId,
                "care_note",
                "Care Note",
                "TEXT",
                false,
                true,
                List.of(
                        Map.of("code", "cold_wash", "label", "Cold Wash"),
                        Map.of("code", "dry_flat", "label", "Dry Flat")));
        UUID coldWashValId =
                UUID.fromString(careAttr.path("values").get(0).path("id").asString());
        UUID dryFlatValId =
                UUID.fromString(careAttr.path("values").get(1).path("id").asString());

        // Patch unused attribute value & label cleanly
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/attributes/" + matId + "/values/" + linenValId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("label", "Organic Linen", "sortOrder", 2))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.label").value("Organic Linen"));

        // TEXT attribute rejects assigning 2 values simultaneously to same product
        suite.mockMvc()
                .perform(put("/api/v1/merchant/products/" + productId + "/attributes")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "attributeValueIds", List.of(coldWashValId.toString(), dryFlatValId.toString())))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // Valid multi-value SELECT + single-value TEXT assignment succeeds and bumps product version to 2
        suite.mockMvc()
                .perform(put("/api/v1/merchant/products/" + productId + "/attributes")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "attributeValueIds",
                                List.of(cottonValId.toString(), linenValId.toString(), coldWashValId.toString())))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.items.length()").value(3));

        // Attempting to switch referenced descriptive attribute into variantAxis=true fails with 409 CONFLICT
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/attributes/" + matId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("variantAxis", true))))
                .andExpect(status().isConflict());

        // Switching filterable flag on referenced attribute is permitted with matching If-Match
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/attributes/" + matId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("label", "Fabric Blend", "filterable", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.filterable").value(false));
    }

    @Test
    void categoryHierarchyRejectsCyclesAndDepthLimitsAndSerializesConcurrentReparentRaces() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cat.tree@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();

        JsonNode root = createCategory(kitOwner, kitId, null, "home-goods", "Home Goods", 0);
        UUID rootId = UUID.fromString(root.path("id").asString());
        JsonNode child = createCategory(kitOwner, kitId, rootId, "textiles", "Textiles", 0);
        UUID childId = UUID.fromString(child.path("id").asString());
        JsonNode grandChild = createCategory(kitOwner, kitId, childId, "throws", "Throws", 0);
        UUID grandChildId = UUID.fromString(grandChild.path("id").asString());

        // Self-parent rejected
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/categories/" + rootId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("parentId", rootId.toString()))))
                .andExpect(status().isUnprocessableContent());

        // Ancestor -> descendant cycle (root under grandChild) rejected
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/categories/" + rootId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("parentId", grandChildId.toString()))))
                .andExpect(status().isUnprocessableContent());

        // Depth limit (> MAX_TREE_DEPTH = 10) rejected on 11th level
        UUID prevId = grandChildId;
        for (int depth = 3; depth < 10; depth++) {
            prevId = UUID.fromString(createCategory(kitOwner, kitId, prevId, "level-" + depth, "Level " + depth, depth)
                    .path("id")
                    .asString());
        }
        suite.mockMvc()
                .perform(post("/api/v1/merchant/categories")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("parentId", prevId.toString(), "slug", "too-deep", "title", "Too Deep"))))
                .andExpect(status().isUnprocessableContent());

        // Deactivating ancestor hides descendant effectiveActive without mutating child.active
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/categories/" + rootId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveActive").value(false));

        suite.mockMvc()
                .perform(get("/api/v1/merchant/categories/" + childId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(kitOwner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.effectiveActive").value(false));

        // Concurrent opposing moves (A under B vs B under A) serialized safely with zero cycles in DB
        UUID nodeA = UUID.fromString(createCategory(kitOwner, kitId, null, "branch-a", "Branch A", 1)
                .path("id")
                .asString());
        UUID nodeB = UUID.fromString(createCategory(kitOwner, kitId, null, "branch-b", "Branch B", 2)
                .path("id")
                .asString());

        Callable<Integer> moveAUnderB = () -> suite.mockMvc()
                .perform(patch("/api/v1/merchant/categories/" + nodeA)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("parentId", nodeB.toString()))))
                .andReturn()
                .getResponse()
                .getStatus();
        Callable<Integer> moveBUnderA = () -> suite.mockMvc()
                .perform(patch("/api/v1/merchant/categories/" + nodeB)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("parentId", nodeA.toString()))))
                .andReturn()
                .getResponse()
                .getStatus();

        List<Integer> outcomes = suite.runConcurrently(List.of(moveAUnderB, moveBUnderA), Duration.ofSeconds(10));
        assertThat(outcomes).containsExactlyInAnyOrder(200, 422);

        // Cross-tenant category parent rejected without mutating Loomcraft
        CatalogTenantDbSnapshot loomBefore =
                suite.snapshotCatalogTenantState(POSTGRES.getJdbcUrl(), MIGRATION_PW, loomId);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/categories")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.loomcraftOwner().csrfToken())
                        .header("X-Tenant-Id", loomId.toString())
                        .cookie(s.loomcraftOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("parentId", rootId.toString(), "slug", "cross", "title", "Cross"))))
                .andExpect(status().isUnprocessableContent());
        suite.assertCatalogEntityStateUnchanged(
                loomBefore, suite.snapshotCatalogTenantState(POSTGRES.getJdbcUrl(), MIGRATION_PW, loomId));

        assertMultiLevelSubtreeReparentRespectsDepthLimit(kitOwner, kitId);
    }

    private void assertMultiLevelSubtreeReparentRespectsDepthLimit(MerchantSessionFixture kitOwner, UUID kitId)
            throws Exception {
        UUID trunk = null;
        for (int i = 0; i < 8; i++) {
            trunk = UUID.fromString(createCategory(kitOwner, kitId, trunk, "trunk-" + i, "Trunk " + i, i)
                    .path("id")
                    .asString());
        }
        UUID subtreeRoot = UUID.fromString(createCategory(kitOwner, kitId, null, "sub-root", "Sub Root", 0)
                .path("id")
                .asString());
        UUID subChild = UUID.fromString(createCategory(kitOwner, kitId, subtreeRoot, "sub-c1", "Sub C1", 0)
                .path("id")
                .asString());
        createCategory(kitOwner, kitId, subChild, "sub-c2", "Sub C2", 0);

        // Moving 3-level subtree (relative depth 2) under level-8 node would reach depth 11 (> 10) -> rejected 422
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/categories/" + subtreeRoot)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("parentId", trunk.toString()))))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void collectionsEnforceManualOrderSwapConcurrencyLifecycleAndCrossTenantIsolation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cat.coll@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();

        UUID p1 = createProduct(kitOwner, kitId, "Product One", "product-one");
        UUID p2 = createProduct(kitOwner, kitId, "Product Two", "product-two");
        UUID p3 = createProduct(kitOwner, kitId, "Product Three", "product-three");
        UUID loomProd = createProduct(s.loomcraftOwner(), loomId, "Loom Item", "loom-item");

        MvcResult colRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/collections")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "slug", "seasonal-edit",
                                "title", "Seasonal Edit",
                                "description", "Manually ordered showcase"))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID colId = UUID.fromString(jsonMapper
                .readTree(colRes.getResponse().getContentAsString())
                .path("id")
                .asString());

        // Cross-tenant product ID rejected cleanly without mutating collection
        suite.mockMvc()
                .perform(put("/api/v1/merchant/collections/" + colId + "/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("productIds", List.of(loomProd.toString())))))
                .andExpect(status().isUnprocessableContent());

        // Initial order [p1, p2, p3] -> version 2
        suite.mockMvc()
                .perform(put("/api/v1/merchant/collections/" + colId + "/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("productIds", List.of(p1.toString(), p2.toString(), p3.toString())))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.products[0].productId").value(p1.toString()))
                .andExpect(jsonPath("$.products[2].position").value(2));

        // Reorder to [p3, p1, p2] exercising DEFERRABLE position swap -> version 3
        suite.mockMvc()
                .perform(put("/api/v1/merchant/collections/" + colId + "/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("productIds", List.of(p3.toString(), p1.toString(), p2.toString())))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"3\""))
                .andExpect(jsonPath("$.products[0].productId").value(p3.toString()))
                .andExpect(jsonPath("$.products[1].productId").value(p1.toString()))
                .andExpect(jsonPath("$.products[2].productId").value(p2.toString()));

        // Stale If-Match rejected with 412 PRECONDITION_FAILED
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/collections/" + colId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", "Stale"))))
                .andExpect(status().isPreconditionFailed());

        // RESTRICTED tenant blocked from publishing collections
        provisioningService.updateTenantStatus(kitId, TenantStatus.RESTRICTED, "review");
        suite.mockMvc()
                .perform(post("/api/v1/merchant/collections/" + colId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"3\"")
                        .cookie(kitOwner.sessionCookie()))
                .andExpect(status().isForbidden());

        provisioningService.updateTenantStatus(kitId, TenantStatus.ACTIVE, "cleared");
        suite.mockMvc()
                .perform(post("/api/v1/merchant/collections/" + colId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"3\"")
                        .cookie(kitOwner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.revision").value(2));

        // Slug becomes immutable once PUBLISHED
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/collections/" + colId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"4\"")
                        .cookie(kitOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("slug", "changed-slug"))))
                .andExpect(status().isConflict());

        // Archiving collection preserves products and appends collection audit logs
        suite.mockMvc()
                .perform(post("/api/v1/merchant/collections/" + colId + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", kitOwner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"4\"")
                        .cookie(kitOwner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ARCHIVED"));

        Integer auditCount = suite.executeInTrustedTenantTx(
                kitId,
                () -> jdbcClient
                        .sql(
                                "SELECT COUNT(*)::int FROM public.audit_logs WHERE tenant_id = :tid AND action LIKE 'COLLECTION_%'")
                        .param("tid", kitId)
                        .query(Integer.class)
                        .single());
        assertThat(auditCount).isGreaterThanOrEqualTo(4);
    }

    private UUID createProduct(MerchantSessionFixture actor, UUID tenantId, String title, String slug)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title", title,
                                "slug", slug,
                                "description", "Description for " + title))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private JsonNode createAttribute(
            MerchantSessionFixture actor,
            UUID tenantId,
            String code,
            String label,
            String type,
            boolean variantAxis,
            boolean filterable,
            List<Map<String, Object>> values)
            throws Exception {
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
                                "values", values))))
                .andExpect(status().isCreated())
                .andReturn();
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }

    private JsonNode createCategory(
            MerchantSessionFixture actor, UUID tenantId, UUID parentId, String slug, String title, int sortOrder)
            throws Exception {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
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
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }
}
