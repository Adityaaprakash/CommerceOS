package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.domain.ProductPublicationReadiness;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies the full product publish -> published-update -> archive lifecycle using an isolated
 * test-only {@link ProductPublicationReadiness} fixture simulating Phase 3B SKU/media readiness.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    TestCatalogEntitlementConfig.class,
    CatalogPublishLifecycleWithReadinessFixtureIntegrationTest.ReadyFixtureConfig.class
})
class CatalogPublishLifecycleWithReadinessFixtureIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class ReadyFixtureConfig {
        @Bean
        @Primary
        ProductPublicationReadiness testReadyPublicationReadiness() {
            return (tenantId, productId) -> ProductPublicationReadiness.ReadinessEvidence.ready();
        }
    }

    private static final String BOOTSTRAP_PW = "TestBootPw_3kN7xP2v";
    private static final String MIGRATION_PW = "TestMigPw_9rW4mL6c";
    private static final String RUNTIME_PW = "TestAppPw_8bZ2tH4y";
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
    private CatalogReadFacade catalogReadFacade;

    @Autowired
    private TenantProvisioningService provisioningService;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState(Instant.parse("2026-12-01T10:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void publishUpdateArchiveLifecycleEnforcesPublishedInvariantsAndHistoryRetention() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cat.pub@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();

        // 1. Create incomplete draft (missing countryOfOrigin & hsnCode).
        MvcResult createRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title", "Handwoven Stole",
                                "slug", "handwoven-stole",
                                "taxClass", "STANDARD",
                                "codAllowed", true))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andReturn();
        UUID productId = UUID.fromString(jsonMapper
                .readTree(createRes.getResponse().getContentAsString())
                .path("id")
                .asString());

        // Publish fails due to missing countryOfOrigin (even when readiness fixture is ready).
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.violations[0].pointer").value("/countryOfOrigin"));

        // 2. Patch missing countryOfOrigin -> version 2.
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("countryOfOrigin", "IN", "hsnCode", "06214100"))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.hsnCode").value("06214100"));

        // 3. RESTRICTED tenant cannot publish; restore ACTIVE and publish -> version 3.
        provisioningService.updateTenantStatus(kitId, TenantStatus.RESTRICTED, "restricted-test");
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isForbidden());

        provisioningService.updateTenantStatus(kitId, TenantStatus.ACTIVE, "active-restored");
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"2\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"3\""))
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.publishedAt").isNotEmpty());

        assertThat(catalogReadFacade.isProductPublished(kitId, productId)).isTrue();
        assertThat(catalogReadFacade.isProductPublished(s.loomcraft().tenantId(), productId))
                .isFalse();
        assertThat(TenantContextHolder.currentTenantId()).isEmpty();

        // 4. Slug change on PUBLISHED product is rejected; safe metadata update increments version to 4.
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"3\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("slug", "altered-slug"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"3\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", "Handwoven Silk Stole"))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"4\""));

        // 5. Archive retains publishedAt & metadata, rejects subsequent PATCH/publish/archive.
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"4\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"5\""))
                .andExpect(jsonPath("$.status").value("ARCHIVED"))
                .andExpect(jsonPath("$.publishedAt").isNotEmpty())
                .andExpect(jsonPath("$.hsnCode").value("06214100"));

        assertThat(catalogReadFacade.findProductSnapshot(kitId, productId))
                .get()
                .satisfies(snap -> assertThat(snap.status()).isEqualTo(ProductStatus.ARCHIVED));

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"5\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("title", "Illegal Edit"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + productId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitId.toString())
                        .header("If-Match", "\"5\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
    }
}
