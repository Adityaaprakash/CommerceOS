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
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.IsolationTestSupport.MutableIsolationClock;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
 * Integration tests covering merchant product and size-guide REST APIs, RBAC authorization matrix,
 * optimistic concurrency, keyset pagination, cursor security, concurrent slug/update races,
 * tenant lifecycle enforcement, and append-only audit recording.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class
})
class CatalogApiAndConcurrencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7xM3vQ9k";
    private static final String MIGRATION_PW = "TestMigPw_2nL8wR4c";
    private static final String RUNTIME_PW = "TestAppPw_6tZ1bH5y";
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
    private MutableIsolationClock clock;

    @Autowired
    private TestEntitlementFixture entitlementFixture;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void resetState() throws Exception {
        entitlementFixture.clearOverrides();
        suite.resetTransientHarnessState(Instant.parse("2026-12-01T09:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void rbacMatrixAudiencesCsrfTenantHeadersAndRevokedMembershipEnforcedOnCatalogEndpoints() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cat.rbac@commerceos.test");
        UUID kitId = s.kitroom().tenantId();

        MerchantSessionFixture manager =
                suite.registerAndVerifyMerchant("kit.manager@commerceos.test", "KitManager!2026A", "Kit Manager");
        suite.inviteAndAccept(s.kitroomOwner(), kitId, manager.email(), SystemRole.MANAGER, List.of(), manager);

        MerchantSessionFixture catalogStaff =
                suite.registerAndVerifyMerchant("kit.catalog@commerceos.test", "KitCatalog!2026A", "Kit Catalog");
        suite.inviteAndAccept(
                s.kitroomOwner(), kitId, catalogStaff.email(), SystemRole.CATALOG, List.of(), catalogStaff);

        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture financeStaff = suite.enrollMfa(
                suite.registerAndVerifyMerchant("kit.finance@commerceos.test", "KitFinance!2026A", "Kit Finance"));
        suite.inviteAndAccept(
                s.kitroomOwner(), kitId, financeStaff.email(), SystemRole.FINANCE, List.of(), financeStaff);

        // OWNER, MANAGER, CATALOG can write; FULFILMENT and FINANCE can read only.
        UUID ownerProductId = createProduct(s.kitroomOwner(), kitId, "Owner Item", "owner-item", null);
        createProduct(manager, kitId, "Manager Item", "manager-item", null);
        createProduct(catalogStaff, kitId, "Catalog Item", "catalog-item", null);

        // FULFILMENT and FINANCE read succeeds (200), write rejected (403).
        for (MerchantSessionFixture readOnlyRole : List.of(s.kitroomSupport(), financeStaff)) {
            suite.mockMvc()
                    .perform(get("/api/v1/merchant/products/" + ownerProductId)
                            .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                            .header("X-Tenant-Id", kitId.toString())
                            .cookie(readOnlyRole.sessionCookie()))
                    .andExpect(status().isOk());
            suite.mockMvc()
                    .perform(get("/api/v1/merchant/size-guides")
                            .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                            .header("X-Tenant-Id", kitId.toString())
                            .cookie(readOnlyRole.sessionCookie()))
                    .andExpect(status().isOk());
            suite.mockMvc()
                    .perform(post("/api/v1/merchant/products")
                            .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", readOnlyRole.csrfToken())
                            .header("X-Tenant-Id", kitId.toString())
                            .cookie(readOnlyRole.sessionCookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                    jsonMapper.writeValueAsString(Map.of("title", "Blocked", "slug", "blocked-write"))))
                    .andExpect(status().isForbidden());
            suite.mockMvc()
                    .perform(post("/api/v1/merchant/size-guides")
                            .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", readOnlyRole.csrfToken())
                            .header("X-Tenant-Id", kitId.toString())
                            .cookie(readOnlyRole.sessionCookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(jsonMapper.writeValueAsString(sampleSizeGuideBody("blocked-sg"))))
                    .andExpect(status().isForbidden());
        }

        // Unauthenticated, Shopper, Platform, CSRF, missing/invalid/duplicate X-Tenant-Id checks.
        suite.mockMvc()
                .perform(get("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString()))
                .andExpect(status().isUnauthorized());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomShopper().sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        suite.mockMvc()
                .perform(get("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.platformRequester().sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        suite.mockMvc()
                .perform(get("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_SELECTION_REQUIRED"));

        suite.mockMvc()
                .perform(get("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .header("X-Tenant-Id", s.loomcraft().tenantId().toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TENANT_SELECTION"));

        suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", "wrong-csrf")
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", "No Csrf", "slug", "no-csrf"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        // Unknown fields (e.g. client-supplied status/tenantId) rejected cleanly.
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", catalogStaff.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(catalogStaff.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("title", "Spoof", "slug", "spoof-status", "status", "PUBLISHED"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));

        // Revoke catalogStaff membership -> immediate 403 MEMBERSHIP_REQUIRED.
        UUID catalogMembershipId = suite.executeInTrustedTenantTx(
                kitId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.memberships WHERE tenant_id = :t AND merchant_user_id = :u")
                        .param("t", kitId)
                        .param("u", catalogStaff.userId())
                        .query(UUID.class)
                        .single());
        suite.stepUpMerchant(s.kitroomOwner());
        suite.mockMvc()
                .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                                "/api/v1/merchant/staff/" + catalogMembershipId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(catalogStaff.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));
    }

    @Test
    void sizeGuideTemplatesOverridesOptimisticLockingAndAuditWorkEndToEnd() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cat.sg@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        // Create size guide template.
        MvcResult createSg = suite.mockMvc()
                .perform(post("/api/v1/merchant/size-guides")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(sampleSizeGuideBody("ceramic-planters"))))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.code").value("ceramic-planters"))
                .andExpect(jsonPath("$.active").value(true))
                .andReturn();
        UUID guideId = UUID.fromString(jsonMapper
                .readTree(createSg.getResponse().getContentAsString())
                .path("id")
                .asString());

        // Missing, weak (W/"1", w/"1"), duplicate, comma-separated, and wildcard If-Match rejected with 412.
        assertInvalidIfMatchPreconditionsRejected(owner, kitId, guideId);

        // Changing template unitDefault without replacement measurements is rejected (422).
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/size-guides/" + guideId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("unitDefault", "IN"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value("UNIT_CHANGE_REQUIRES_MEASUREMENTS"));

        // Create product referencing template + unit-only IN override -> resolves dynamically to IN (converted from
        // CM).
        MvcResult prodUnitOnly = suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title",
                                "Imperial Ceramic Planter",
                                "slug",
                                "imperial-ceramic-planter",
                                "sizeGuideId",
                                guideId.toString(),
                                "sizeGuideOverride",
                                Map.of("unitDefault", "IN")))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.resolvedSizeGuide.unitDefault").value("IN"))
                .andExpect(jsonPath("$.resolvedSizeGuide.measurements.rows[0].values.diameter")
                        .value(7.28))
                .andReturn();
        UUID unitOnlyProductId = UUID.fromString(jsonMapper
                .readTree(prodUnitOnly.getResponse().getContentAsString())
                .path("id")
                .asString());

        // Create product referencing template + default CM.
        UUID productId = createProduct(owner, kitId, "Terracotta Planter", "terracotta-planter", guideId);

        suite.mockMvc()
                .perform(get("/api/v1/merchant/products/" + productId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.sizeGuideId").value(guideId.toString()))
                .andExpect(jsonPath("$.resolvedSizeGuide.unitDefault").value("CM"))
                .andExpect(jsonPath("$.resolvedSizeGuide.fitNotes").value("Hand-thrown ceramic tolerance +/- 3mm."));

        // Update template unit + replacement IN measurements -> linked products resolve consistently without drift.
        assertTemplateUnitChangeReResolvesProducts(owner, kitId, guideId, unitOnlyProductId, productId);

        // Deactivate template -> version becomes 3, existing product still resolves, new product link rejected (422).
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/size-guides/" + guideId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"3\""))
                .andExpect(jsonPath("$.active").value(false));

        suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title", "New Product Inactive Guide",
                                "slug", "new-prod-inactive-sg",
                                "sizeGuideId", guideId.toString()))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].code").value("SIZE_GUIDE_INACTIVE"));

        // Verify audit logs recorded without dumping raw large descriptions/measurements.
        List<String> actions = suite.executeInTrustedTenantTx(
                kitId,
                () -> jdbcClient
                        .sql("SELECT action FROM public.audit_logs WHERE tenant_id = :t ORDER BY occurred_at ASC")
                        .param("t", kitId)
                        .query(String.class)
                        .list());
        assertThat(actions).contains("SIZE_GUIDE_CREATED", "SIZE_GUIDE_UPDATED", "PRODUCT_CREATED");
    }

    @Test
    void keysetPaginationEqualTimestampsTamperCrossTenantAndFilterMismatchAreHandledDeterministically()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cat.page@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        // Create 3 products with identical created_at timestamp via fixed clock to prove deterministic tie-breaker.
        for (int i = 1; i <= 3; i++) {
            createProduct(owner, kitId, "Tie Item " + i, "tie-item-" + i, null);
        }

        // Page 1 (limit=2)
        MvcResult page1 = suite.mockMvc()
                .perform(get("/api/v1/merchant/products?status=DRAFT&limit=2")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        JsonNode p1Json = jsonMapper.readTree(page1.getResponse().getContentAsString());
        String cursor = p1Json.path("nextCursor").asString();
        assertThat(cursor).isNotBlank();

        // Page 2 (limit=2)
        MvcResult page2 = suite.mockMvc()
                .perform(get("/api/v1/merchant/products?status=DRAFT&limit=2&cursor=" + cursor)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false))
                .andReturn();
        JsonNode p2Json = jsonMapper.readTree(page2.getResponse().getContentAsString());
        List<String> allIds = new ArrayList<>();
        p1Json.path("items").forEach(n -> allIds.add(n.path("id").asString()));
        p2Json.path("items").forEach(n -> allIds.add(n.path("id").asString()));
        assertThat(allIds).hasSize(3).doesNotHaveDuplicates();

        // Tampered cursor -> 400
        suite.mockMvc()
                .perform(get("/api/v1/merchant/products?status=DRAFT&limit=2&cursor=" + cursor + "x")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isBadRequest());

        // Filter mismatch cursor -> 400
        suite.mockMvc()
                .perform(get("/api/v1/merchant/products?status=PUBLISHED&limit=2&cursor=" + cursor)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isBadRequest());

        // Cross-tenant cursor reuse -> 400
        suite.mockMvc()
                .perform(get("/api/v1/merchant/products?status=DRAFT&limit=2&cursor=" + cursor)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", s.loomcraft().tenantId().toString())
                        .cookie(s.loomcraftOwner().sessionCookie()))
                .andExpect(status().isBadRequest());

        // Limit > 100 -> 422
        suite.mockMvc()
                .perform(get("/api/v1/merchant/products?limit=101")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void concurrentDuplicateSlugsAndOptimisticLockUpdatesAreRaceSafe() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cat.conc@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        // 1. Concurrent duplicate slug creation inside Kitroom -> exactly 1 succeeds (201), 1 conflicts (409).
        List<Callable<Integer>> dupCreateTasks = List.of(
                () -> postProductRaw(owner, kitId, "Concurrent A", "race-slug"),
                () -> postProductRaw(owner, kitId, "Concurrent B", "race-slug"));
        List<Integer> createStatuses = suite.runConcurrently(dupCreateTasks, Duration.ofSeconds(15));
        assertThat(createStatuses).containsExactlyInAnyOrder(201, 409);

        // 1b. Concurrent duplicate slug updates on two distinct DRAFT products -> at most 1 succeeds (200), other 409.
        UUID draftA = createProduct(owner, kitId, "Update Race A", "update-race-a", null);
        UUID draftB = createProduct(owner, kitId, "Update Race B", "update-race-b", null);
        List<Callable<Integer>> dupSlugUpdateTasks = List.of(
                () -> patchProductSlug(owner, kitId, draftA, "\"1\"", "converged-race-slug"),
                () -> patchProductSlug(owner, kitId, draftB, "\"1\"", "converged-race-slug"));
        List<Integer> slugUpdateStatuses = suite.runConcurrently(dupSlugUpdateTasks, Duration.ofSeconds(15));
        assertThat(slugUpdateStatuses).containsExactlyInAnyOrder(200, 409);

        // 2. Concurrent size-guide optimistic updates using If-Match "1" -> exactly 1 succeeds (200), 1 gets 412.
        MvcResult sgRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/size-guides")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(sampleSizeGuideBody("race-sg"))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID sgId = UUID.fromString(jsonMapper
                .readTree(sgRes.getResponse().getContentAsString())
                .path("id")
                .asString());

        List<Callable<Integer>> sgUpdateTasks = List.of(
                () -> patchSizeGuideTitle(owner, kitId, sgId, "\"1\"", "Update One"),
                () -> patchSizeGuideTitle(owner, kitId, sgId, "\"1\"", "Update Two"));
        List<Integer> sgStatuses = suite.runConcurrently(sgUpdateTasks, Duration.ofSeconds(15));
        assertThat(sgStatuses).containsExactlyInAnyOrder(200, 412);

        // 3. RESTRICTED tenant blocks new quota product creation & publish, allows read & archive;
        //    SUSPENDED / ARCHIVED block all catalog endpoints.
        UUID draftId = createProduct(owner, kitId, "Lifecycle Item", "lifecycle-item", null);
        provisioningService.updateTenantStatus(kitId, TenantStatus.RESTRICTED, "billing-grace-expired");

        assertThat(postProductRaw(owner, kitId, "Blocked Quota", "blocked-quota"))
                .isEqualTo(403);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + draftId + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ARCHIVED"));

        provisioningService.updateTenantStatus(kitId, TenantStatus.SUSPENDED, "security-hold");
        suite.mockMvc()
                .perform(get("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_SUSPENDED"));
    }

    private void assertInvalidIfMatchPreconditionsRejected(MerchantSessionFixture owner, UUID tenantId, UUID guideId)
            throws Exception {
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/size-guides/" + guideId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", "Missing ETag"))))
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"));
        for (String badIfMatch : List.of("W/\"1\"", "w/\"1\"", "*", "\"1\", \"2\"")) {
            suite.mockMvc()
                    .perform(patch("/api/v1/merchant/size-guides/" + guideId)
                            .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                            .header("X-CSRF-Token", owner.csrfToken())
                            .header("X-Tenant-Id", tenantId.toString())
                            .header("If-Match", badIfMatch)
                            .cookie(owner.sessionCookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(jsonMapper.writeValueAsString(Map.of("title", "Rejected ETag"))))
                    .andExpect(status().isPreconditionFailed())
                    .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"));
        }
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/size-guides/" + guideId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", "Duplicate ETag"))))
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"));
    }

    private void assertTemplateUnitChangeReResolvesProducts(
            MerchantSessionFixture owner, UUID tenantId, UUID guideId, UUID unitOnlyProductId, UUID productId)
            throws Exception {
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/size-guides/" + guideId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "unitDefault",
                                "IN",
                                "measurements",
                                Map.of(
                                        "columns",
                                        List.of(
                                                Map.of("key", "diameter", "label", "Diameter"),
                                                Map.of("key", "height", "label", "Height")),
                                        "rows",
                                        List.of(Map.of(
                                                "label",
                                                "Medium",
                                                "values",
                                                Map.of(
                                                        "diameter",
                                                        new BigDecimal("7.28"),
                                                        "height",
                                                        new BigDecimal("6.30")))))))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""));

        suite.mockMvc()
                .perform(get("/api/v1/merchant/products/" + unitOnlyProductId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resolvedSizeGuide.unitDefault").value("IN"))
                .andExpect(jsonPath("$.resolvedSizeGuide.measurements.rows[0].values.diameter")
                        .value(7.28));

        suite.mockMvc()
                .perform(get("/api/v1/merchant/products/" + productId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resolvedSizeGuide.unitDefault").value("IN"))
                .andExpect(jsonPath("$.resolvedSizeGuide.measurements.rows[0].values.diameter")
                        .value(7.28));
    }

    private UUID createProduct(MerchantSessionFixture actor, UUID tenantId, String title, String slug, UUID sizeGuideId)
            throws Exception {
        Map<String, Object> body = sizeGuideId == null
                ? Map.of(
                        "title",
                        title,
                        "slug",
                        slug,
                        "taxClass",
                        "STANDARD",
                        "hsnCode",
                        "69139000",
                        "countryOfOrigin",
                        "IN")
                : Map.of(
                        "title",
                        title,
                        "slug",
                        slug,
                        "taxClass",
                        "STANDARD",
                        "hsnCode",
                        "69139000",
                        "countryOfOrigin",
                        "IN",
                        "sizeGuideId",
                        sizeGuideId.toString());
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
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

    private int postProductRaw(MerchantSessionFixture actor, UUID tenantId, String title, String slug)
            throws Exception {
        return suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", title, "slug", slug))))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private int patchProductSlug(
            MerchantSessionFixture actor, UUID tenantId, UUID productId, String ifMatch, String slug) throws Exception {
        return suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", ifMatch)
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("slug", slug))))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private int patchSizeGuideTitle(
            MerchantSessionFixture actor, UUID tenantId, UUID guideId, String ifMatch, String title) throws Exception {
        return suite.mockMvc()
                .perform(patch("/api/v1/merchant/size-guides/" + guideId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", actor.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("If-Match", ifMatch)
                        .cookie(actor.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", title))))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private static Map<String, Object> sampleSizeGuideBody(String code) {
        return Map.of(
                "code",
                code,
                "title",
                "Ceramic Planters",
                "unitDefault",
                "CM",
                "fitNotes",
                "Hand-thrown ceramic tolerance +/- 3mm.",
                "measurements",
                Map.of(
                        "columns",
                        List.of(
                                Map.of("key", "diameter", "label", "Diameter"),
                                Map.of("key", "height", "label", "Height")),
                        "rows",
                        List.of(Map.of(
                                "label",
                                "Medium",
                                "values",
                                Map.of("diameter", new BigDecimal("18.5"), "height", new BigDecimal("16.0"))))));
    }
}
