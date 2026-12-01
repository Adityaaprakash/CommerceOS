package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CatalogTenantDbSnapshot;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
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

    @BeforeEach
    void resetState() throws Exception {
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
