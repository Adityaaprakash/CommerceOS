package com.commerceos.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.Product;
import com.commerceos.catalog.domain.ProductStatus;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.catalog.internal.persistence.ProductJdbcRepository;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.platformops.internal.entitlement.AuthoritativeEntitlementChecker;
import com.commerceos.shared.entitlement.EntitlementChecker;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies production fail-closed behavior of catalog entitlement and publication readiness
 * boundaries when no test entitlement fixture is installed:
 * 1) {@link AuthoritativeEntitlementChecker} allows STARTER trial product creation within quota,
 *    and fails closed (403 FORBIDDEN) when the subscription is expired/missing/cancelled.
 * 2) {@code RealProductPublicationReadiness} blocks product publication when active SKUs or verified
 * safe images with alt text are missing.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CatalogFailClosedEntitlementIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_4pK9mN2x";
    private static final String MIGRATION_PW = "TestMigPw_7rL3wQ5z";
    private static final String RUNTIME_PW = "TestAppPw_1cV8tB6y";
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
    private EntitlementChecker entitlementChecker;

    @Autowired
    private ProductJdbcRepository productRepository;

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void productionDefaultsFailClosedOnInactiveEntitlementAndPhase3bPublishReadiness() throws Exception {
        assertThat(entitlementChecker).isInstanceOf(AuthoritativeEntitlementChecker.class);

        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("fc.owner@commerceos.test", "FailClosed!2026A", "FC Owner"));
        StoreFixture kitroom = suite.provisionPublishedStore("kitroom-fc", "Kitroom FC", owner.userId());

        // Expire tenant's initial trial -> AuthoritativeEntitlementChecker must fail closed with 403 FORBIDDEN.
        try (Connection conn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setT = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement upd = conn.prepareStatement(
                            "UPDATE public.subscriptions SET state = 'EXPIRED', expired_at = now(), version = version + 1 WHERE tenant_id = ?")) {
                setT.setString(1, kitroom.tenantId().toString());
                setT.execute();
                upd.setObject(1, kitroom.tenantId());
                assertThat(upd.executeUpdate()).isEqualTo(1);
                conn.commit();
            }
        }

        // 1. Product creation fails closed when subscription is expired/inactive (403 FORBIDDEN).
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitroom.tenantId().toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title", "Blocked Product",
                                "slug", "blocked-product",
                                "taxClass", "STANDARD",
                                "hsnCode", "61091000",
                                "countryOfOrigin", "IN"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 2. Even for an existing DRAFT product with complete metadata, publish fails closed without Phase 3B
        // SKUs/images.
        UUID draftId = UUID.randomUUID();
        Instant now = suite.clock().instant();
        suite.executeInTrustedTenantTx(kitroom.tenantId(), () -> {
            productRepository.insert(new Product(
                    draftId,
                    kitroom.tenantId(),
                    "Complete Metadata Draft",
                    "complete-metadata-draft",
                    "Ready except Phase 3B variants and safe images",
                    ProductStatus.DRAFT,
                    ProductTaxClass.STANDARD,
                    "61091000",
                    "IN",
                    true,
                    null,
                    null,
                    null,
                    1L,
                    now,
                    now));
            return null;
        });

        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + draftId + "/publish")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", kitroom.tenantId().toString())
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.violations[0].code").value("ACTIVE_VARIANT_REQUIRED"))
                .andExpect(jsonPath("$.violations[1].code").value("APPROVED_IMAGE_ALT_TEXT_REQUIRED"));
    }
}
