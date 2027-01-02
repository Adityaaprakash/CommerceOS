package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.catalog.application.MediaService;
import com.commerceos.catalog.application.MediaService.ClaimOutcome;
import com.commerceos.catalog.application.MediaService.ClaimResult;
import com.commerceos.catalog.internal.media.SafeImageProcessor.SanitizedDerivative;
import com.commerceos.checkout.application.CartDtos.AddCartItemRequest;
import com.commerceos.checkout.application.CartService;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CreateCheckoutQuoteRequest;
import com.commerceos.checkout.application.CheckoutQuoteDtos.GuestAddressInput;
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.IsolationTestSupport.MutableIsolationClock;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.payments.application.TestPaymentInitiationPort;
import com.commerceos.payments.application.TestPaymentInitiationPort.ConnectionReadinessSummary;
import com.commerceos.payments.application.TestPaymentInitiationPort.TestPaymentOutcome;
import com.commerceos.payments.domain.PaymentConnectionStatus;
import com.commerceos.payments.domain.PaymentConnectionValidationStatus;
import com.commerceos.platformops.internal.entitlement.EntitlementCacheService;
import com.commerceos.platformops.internal.entitlement.UsageCounterReconciliationService;
import com.commerceos.platformops.internal.retention.RetentionCoordinator;
import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.SystemRole;
import jakarta.servlet.http.Cookie;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 10E.2 end-to-end integration tests verifying atomic PostgreSQL quota serialization via
 * {@code public.usage_counters (SELECT ... FOR UPDATE)}, exact media storage byte arithmetic &
 * expiry cleanup, staff downgrade safety, monthly commercial vs TEST order separation, analytics
 * retention windows, CSV export access, dynamic storefront platform badge visibility, downgrade
 * non-deletion guarantees ({@code BR-SAAS-03}), and zero-drift counter reconciliation.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class UsageQuotaEnforcementAndConcurrencyIntegrationTests {

    private static final UUID STARTER_PLAN_ID = UUID.fromString("a1000000-0000-0000-0000-000000000001");
    private static final UUID GROWTH_PLAN_ID = UUID.fromString("a1000000-0000-0000-0000-000000000002");
    private static final UUID PRO_PLAN_ID = UUID.fromString("a1000000-0000-0000-0000-000000000003");
    private static final String QUARANTINE_BUCKET = "commerceos-quarantine-10e2";
    private static final String MEDIA_BUCKET = "commerceos-media-10e2";
    private static final String S3_ACCESS_KEY = "commerceos_10e2_s3";
    private static final String S3_SECRET_KEY = IsolationTestSupport.randomSecretBase64();
    private static final long STARTER_STORAGE_LIMIT_BYTES = 1024L * 1_048_576L;

    private static final String BOOTSTRAP_PW = "TestBootPw_8mN4vP2x";
    private static final String MIGRATION_PW = "TestMigPw_3qK7wR9z";
    private static final String RUNTIME_PW = "TestAppPw_6tY2cB5n";

    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();
    static final GenericContainer<?> S3 = IsolationTestSupport.createS3Container(S3_ACCESS_KEY, S3_SECRET_KEY);

    static {
        POSTGRES.start();
        REDIS.start();
        S3.start();
        IsolationTestSupport.ensurePrivateBucketsExist(
                "http://" + S3.getHost() + ":" + S3.getMappedPort(9000),
                S3_ACCESS_KEY,
                S3_SECRET_KEY,
                QUARANTINE_BUCKET,
                MEDIA_BUCKET);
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
        registry.add("commerceos.auth.mfa-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.auth.csrf-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-control-token", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.catalog.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.checkout.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.guest-token-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.master-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.storage.endpoint", () -> "http://" + S3.getHost() + ":" + S3.getMappedPort(9000));
        registry.add("commerceos.storage.region", () -> "ap-south-1");
        registry.add("commerceos.storage.access-key", () -> S3_ACCESS_KEY);
        registry.add("commerceos.storage.secret-key", () -> S3_SECRET_KEY);
        registry.add("commerceos.storage.quarantine-bucket", () -> QUARANTINE_BUCKET);
        registry.add("commerceos.storage.media-bucket", () -> MEDIA_BUCKET);
        registry.add("commerceos.storage.path-style-access", () -> "true");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private EntitlementCacheService entitlementCacheService;

    @Autowired
    private UsageCounterReconciliationService reconciliationService;

    @Autowired
    private MediaService mediaService;

    @Autowired
    private RetentionCoordinator retentionCoordinator;

    @Autowired
    private CartService cartService;

    @Autowired
    private CheckoutQuoteService quoteService;

    @Autowired
    private GuestCartCookieHelper guestCartCookieHelper;

    @Autowired
    private MutableIsolationClock clock;

    @MockitoBean
    private TestPaymentInitiationPort testPaymentPort;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        IsolationTestSupport.clearS3Bucket(
                "http://" + S3.getHost() + ":" + S3.getMappedPort(9000),
                S3_ACCESS_KEY,
                S3_SECRET_KEY,
                QUARANTINE_BUCKET);
        IsolationTestSupport.clearS3Bucket(
                "http://" + S3.getHost() + ":" + S3.getMappedPort(9000), S3_ACCESS_KEY, S3_SECRET_KEY, MEDIA_BUCKET);
    }

    @Test
    void concurrentCatalogAddonAndCouponQuotasEnforcedWithoutOvershootAndSupportRelease() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("qcat@commerceos.test", "QuotaCat!2026", "Quota Cat Owner"));
        StoreFixture store = suite.provisionPublishedStore("qcat", "Quota Cat Store", owner.userId());
        UUID tenantId = store.tenantId();
        MerchantSessionFixture steppedOwner = suite.stepUpMerchant(owner);

        verifyProductRaceAndArchiveRelease(steppedOwner, tenantId);
        verifySkuRaceAndActiveToggle(steppedOwner, tenantId);
        verifyAddonRaceAndActiveToggle(steppedOwner, tenantId);
        verifyCouponRaceAndArchiveTransition(steppedOwner, tenantId);
    }

    @Test
    void concurrentStaffSeatsCustomDomainsAndDowngradeSafeAcceptanceEnforced() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("qstaff@commerceos.test", "QuotaStaff!2026", "Quota Staff Owner"));
        StoreFixture store = suite.provisionPublishedStore("qstaff", "Quota Staff Store", owner.userId());
        UUID tenantId = store.tenantId();
        MerchantSessionFixture steppedOwner = suite.stepUpMerchant(owner);

        verifyStaffInvitationRaceAndExpiredCleanup(steppedOwner, tenantId);
        verifyDowngradeSafeStaffAcceptanceAndUnblock(steppedOwner, tenantId);
        verifyCustomDomainRaceAndDowngradeDisconnect(steppedOwner, tenantId);
    }

    @Test
    void storageBytesExactArithmeticReaperAndMonthlyOrderQuotaConcurrencyVerified() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("qmedia@commerceos.test", "QuotaMedia!2026", "Quota Media Owner"));
        StoreFixture store = suite.provisionPublishedStore("qmedia", "Quota Media Store", owner.userId());
        UUID tenantId = store.tenantId();
        MerchantSessionFixture steppedOwner = suite.stepUpMerchant(owner);

        verifyStorageBytePrecisionLifecycleAndReaper(steppedOwner, tenantId);
        verifyMonthlyCommercialOrderRaceAndTestExemption(store, steppedOwner, tenantId);
    }

    @Test
    void analyticsRetentionCsvExportsPlatformBadgeDowngradeRetentionAndZeroDriftReconciliation() throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("qplan@commerceos.test", "QuotaPlan!2026", "Quota Plan Owner"));
        StoreFixture store = suite.provisionPublishedStore("qplan", "Quota Plan Store", owner.userId());
        UUID tenantId = store.tenantId();
        MerchantSessionFixture steppedOwner = suite.stepUpMerchant(owner);

        LocalDate today = LocalDate.now(clock.withZone(ZoneId.of("Asia/Kolkata")));

        assertAnalyticsStatus(steppedOwner, tenantId, today.minusDays(89), today, 200);
        assertAnalyticsStatus(steppedOwner, tenantId, today.minusDays(91), today, 409);
        assertThat(fetchStorefrontBadgeFlag(store)).isTrue();
        assertExportAllowed(steppedOwner, tenantId, "idem-exp-starter");

        setTenantPlan(tenantId, GROWTH_PLAN_ID, "GROWTH", 149_900L);
        assertAnalyticsStatus(steppedOwner, tenantId, today.minusDays(364), today.minusDays(335), 200);
        assertAnalyticsStatus(steppedOwner, tenantId, today.minusDays(366), today.minusDays(337), 409);
        assertThat(fetchStorefrontBadgeFlag(store)).isFalse();
        assertExportAllowed(steppedOwner, tenantId, "idem-exp-growth");

        setTenantPlan(tenantId, PRO_PLAN_ID, "PRO", 299_900L);
        assertAnalyticsStatus(steppedOwner, tenantId, today.minusDays(729), today.minusDays(700), 200);
        assertAnalyticsStatus(steppedOwner, tenantId, today.minusDays(731), today.minusDays(702), 409);
        assertThat(fetchStorefrontBadgeFlag(store)).isFalse();
        assertExportAllowed(steppedOwner, tenantId, "idem-exp-pro");

        seedProducts(tenantId, 120);
        seedActiveCoupons(tenantId, 12);
        MerchantSessionFixture s1 = suite.registerAndVerifyMerchant("ds1@commerceos.test", "Downgrade!2026A", "DS1");
        MerchantSessionFixture s2 = suite.registerAndVerifyMerchant("ds2@commerceos.test", "Downgrade!2026B", "DS2");
        UUID ds1Membership =
                suite.inviteAndAccept(steppedOwner, tenantId, s1.email(), SystemRole.CATALOG, List.of(), s1);
        suite.inviteAndAccept(steppedOwner, tenantId, s2.email(), SystemRole.FULFILMENT, List.of(), s2);

        Map<QuotaResource, Long> preDowngrade = reconciliationService.reconcileAllForTenant(tenantId);
        assertThat(preDowngrade.get(QuotaResource.PRODUCTS)).isEqualTo(120L);
        assertThat(preDowngrade.get(QuotaResource.COUPONS)).isEqualTo(12L);
        assertThat(preDowngrade.get(QuotaResource.STAFF_SEATS)).isEqualTo(3L);

        setTenantPlan(tenantId, STARTER_PLAN_ID, "STARTER", 79_900L);

        assertThat(fetchStorefrontBadgeFlag(store)).isTrue();
        assertThat(countTenantRows(tenantId, "public.products", "status <> 'ARCHIVED'"))
                .isEqualTo(120);
        assertThat(countTenantRows(tenantId, "public.coupons", "status = 'ACTIVE'"))
                .isEqualTo(12);
        assertThat(countTenantRows(tenantId, "public.memberships", "status = 'ACTIVE'"))
                .isEqualTo(3);

        assertThat(performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/products",
                                Map.of(
                                        "title", "Blocked Expansion",
                                        "slug", "blocked-expansion",
                                        "taxClass", "STANDARD",
                                        "codAllowed", true))
                        .getResponse()
                        .getStatus())
                .isEqualTo(409);

        suite.mockMvc()
                .perform(delete("/api/v1/merchant/staff/" + ds1Membership)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .cookie(steppedOwner.sessionCookie()))
                .andExpect(status().isOk());

        UUID prodToArchive = findProductIdBySlug(tenantId, "seed-prod-0");
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + prodToArchive + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", "1")
                        .cookie(steppedOwner.sessionCookie()))
                .andExpect(status().isOk());

        setCounter(tenantId, QuotaResource.PRODUCTS, QuotaResource.PERIOD_LIFETIME, 999L);
        Map<QuotaResource, Long> healed = reconciliationService.reconcileAllForTenant(tenantId);
        assertThat(healed.get(QuotaResource.PRODUCTS)).isEqualTo(119L);
        assertThat(readCounter(tenantId, QuotaResource.PRODUCTS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(119L);
        assertThat(readCounter(tenantId, QuotaResource.STAFF_SEATS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(2L);
        assertThat(readCounter(tenantId, QuotaResource.COUPONS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(12L);
    }

    private void verifyProductRaceAndArchiveRelease(MerchantSessionFixture steppedOwner, UUID tenantId)
            throws Exception {
        seedProducts(tenantId, 98);
        setCounter(tenantId, QuotaResource.PRODUCTS, QuotaResource.PERIOD_LIFETIME, 98L);

        List<Integer> prodStatuses = runRace(
                20,
                idx -> performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/products",
                                Map.of(
                                        "title",
                                        "Race Product " + idx,
                                        "slug",
                                        "race-product-" + idx,
                                        "taxClass",
                                        "STANDARD",
                                        "codAllowed",
                                        true))
                        .getResponse()
                        .getStatus());
        assertThat(prodStatuses.stream().filter(s -> s == 201).count()).isEqualTo(2);
        assertThat(prodStatuses.stream().filter(s -> s == 409).count()).isEqualTo(18);
        assertThat(readCounter(tenantId, QuotaResource.PRODUCTS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(100L);

        UUID targetProdId = findFirstProductBySlugPrefix(tenantId, "race-product-%");
        VariantAxisFixture archOpts = createVariantAxisOptions(steppedOwner, tenantId, "arch_size", 3);
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, tenantId, "/api/v1/merchant/products/" + targetProdId + "/variants")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "sku",
                                "ARCH-ACT-1",
                                "pricePaise",
                                10000L,
                                "weightG",
                                100,
                                "active",
                                true,
                                "options",
                                archOpts.selection(0)))))
                .andExpect(status().isCreated());
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, tenantId, "/api/v1/merchant/products/" + targetProdId + "/variants")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "sku",
                                "ARCH-ACT-2",
                                "pricePaise",
                                10000L,
                                "weightG",
                                100,
                                "active",
                                true,
                                "options",
                                archOpts.selection(1)))))
                .andExpect(status().isCreated());
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, tenantId, "/api/v1/merchant/products/" + targetProdId + "/variants")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "sku",
                                "ARCH-INACT-3",
                                "pricePaise",
                                10000L,
                                "weightG",
                                100,
                                "active",
                                false,
                                "options",
                                archOpts.selection(2)))))
                .andExpect(status().isCreated());
        assertThat(readCounter(tenantId, QuotaResource.SKUS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(2L);

        long prodVersion = findProductVersion(tenantId, targetProdId);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/products/" + targetProdId + "/archive")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", Long.toString(prodVersion))
                        .cookie(steppedOwner.sessionCookie()))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.PRODUCTS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(99L);
        assertThat(readCounter(tenantId, QuotaResource.SKUS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(0L);
    }

    private void verifySkuRaceAndActiveToggle(MerchantSessionFixture steppedOwner, UUID tenantId) throws Exception {
        MvcResult holderProdRes = performMerchantPost(
                steppedOwner,
                tenantId,
                "/api/v1/merchant/products",
                Map.of("title", "SKU Holder", "slug", "sku-holder", "taxClass", "STANDARD", "codAllowed", true));
        assertThat(holderProdRes.getResponse().getStatus()).isEqualTo(201);
        UUID holderProdId = UUID.fromString(jsonMapper
                .readTree(holderProdRes.getResponse().getContentAsString())
                .path("id")
                .asString());

        VariantAxisFixture skuOpts = createVariantAxisOptions(steppedOwner, tenantId, "sku_race_axis", 15);
        MvcResult inactiveSkuRes = performMerchantPost(
                steppedOwner,
                tenantId,
                "/api/v1/merchant/products/" + holderProdId + "/variants",
                Map.of(
                        "sku",
                        "INACTIVE-HOLD",
                        "pricePaise",
                        10000L,
                        "weightG",
                        100,
                        "active",
                        false,
                        "options",
                        skuOpts.selection(0)));
        assertThat(inactiveSkuRes.getResponse().getStatus()).isEqualTo(201);
        JsonNode inactiveSkuNode =
                jsonMapper.readTree(inactiveSkuRes.getResponse().getContentAsString());
        UUID inactiveSkuId = UUID.fromString(inactiveSkuNode.path("id").asString());
        long inactiveSkuVer = inactiveSkuNode.path("version").asLong();
        assertThat(readCounter(tenantId, QuotaResource.SKUS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(0L);

        seedVariants(tenantId, holderProdId, 498);
        setCounter(tenantId, QuotaResource.SKUS, QuotaResource.PERIOD_LIFETIME, 498L);
        List<Integer> skuStatuses = runRace(
                12,
                idx -> performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/products/" + holderProdId + "/variants",
                                Map.of(
                                        "sku",
                                        "RACE-SKU-" + idx,
                                        "pricePaise",
                                        15000L,
                                        "weightG",
                                        150,
                                        "active",
                                        true,
                                        "options",
                                        skuOpts.selection(idx + 1)))
                        .getResponse()
                        .getStatus());
        assertThat(skuStatuses.stream().filter(s -> s == 201).count()).isEqualTo(2);
        assertThat(skuStatuses.stream().filter(s -> s == 409).count()).isEqualTo(10);
        assertThat(readCounter(tenantId, QuotaResource.SKUS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(500L);

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + holderProdId + "/variants/" + inactiveSkuId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", Long.toString(inactiveSkuVer))
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", true))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PLAN_LIMIT_REACHED"));

        UUID activeSkuId = findAnyActiveVariantId(tenantId, holderProdId);
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + holderProdId + "/variants/" + activeSkuId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", "1")
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.SKUS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(499L);

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + holderProdId + "/variants/" + inactiveSkuId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", Long.toString(inactiveSkuVer))
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", true))))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.SKUS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(500L);
    }

    private void verifyAddonRaceAndActiveToggle(MerchantSessionFixture steppedOwner, UUID tenantId) throws Exception {
        seedAddons(tenantId, 3);
        setCounter(tenantId, QuotaResource.ADDONS, QuotaResource.PERIOD_LIFETIME, 3L);
        List<Integer> addonStatuses = runRace(
                10,
                idx -> performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/addons",
                                Map.of(
                                        "code",
                                        "race_addon_" + idx,
                                        "type",
                                        "TEXT",
                                        "label",
                                        "Race Addon " + idx,
                                        "pricePaise",
                                        2000L,
                                        "currency",
                                        "INR",
                                        "validationSchema",
                                        Map.of("maxGraphemes", 20, "characterClass", "PRINT_LATIN_UPPER_DIGITS"),
                                        "active",
                                        true))
                        .getResponse()
                        .getStatus());
        assertThat(addonStatuses.stream().filter(s -> s == 201).count()).isEqualTo(2);
        assertThat(addonStatuses.stream().filter(s -> s == 409).count()).isEqualTo(8);
        assertThat(readCounter(tenantId, QuotaResource.ADDONS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(5L);

        UUID addonId = findAnyActiveAddonId(tenantId);
        MvcResult deactAddon = suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + addonId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", "1")
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(readCounter(tenantId, QuotaResource.ADDONS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(4L);
        long addonVer = jsonMapper
                .readTree(deactAddon.getResponse().getContentAsString())
                .path("version")
                .asLong();
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/addons/" + addonId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", Long.toString(addonVer))
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", true))))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.ADDONS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(5L);
    }

    private void verifyCouponRaceAndArchiveTransition(MerchantSessionFixture steppedOwner, UUID tenantId)
            throws Exception {
        seedActiveCoupons(tenantId, 8);
        setCounter(tenantId, QuotaResource.COUPONS, QuotaResource.PERIOD_LIFETIME, 8L);
        Instant validFrom = clock.instant().minusSeconds(60);
        Instant validUntil = clock.instant().plusSeconds(86_400);
        List<Integer> couponStatuses = runRace(
                10,
                idx -> performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/coupons",
                                Map.of(
                                        "code",
                                        "RACECPN" + idx,
                                        "name",
                                        "Race Coupon " + idx,
                                        "discountType",
                                        "FIXED",
                                        "discountAmountPaise",
                                        1000L,
                                        "minSubtotalPaise",
                                        5000L,
                                        "currency",
                                        "INR",
                                        "validFrom",
                                        validFrom.toString(),
                                        "validUntil",
                                        validUntil.toString(),
                                        "appliesToAll",
                                        true,
                                        "status",
                                        "ACTIVE"))
                        .getResponse()
                        .getStatus());
        assertThat(couponStatuses.stream().filter(s -> s == 201).count()).isEqualTo(2);
        assertThat(couponStatuses.stream().filter(s -> s == 409).count()).isEqualTo(8);
        assertThat(readCounter(tenantId, QuotaResource.COUPONS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(10L);

        MvcResult draftCouponRes = performMerchantPost(
                steppedOwner,
                tenantId,
                "/api/v1/merchant/coupons",
                Map.of(
                        "code",
                        "DRAFTCAP",
                        "name",
                        "Draft Cap",
                        "discountType",
                        "FIXED",
                        "discountAmountPaise",
                        1000L,
                        "minSubtotalPaise",
                        5000L,
                        "currency",
                        "INR",
                        "validFrom",
                        validFrom.toString(),
                        "validUntil",
                        validUntil.toString(),
                        "appliesToAll",
                        true,
                        "status",
                        "DRAFT"));
        assertThat(draftCouponRes.getResponse().getStatus()).isEqualTo(201);
        JsonNode draftNode = jsonMapper.readTree(draftCouponRes.getResponse().getContentAsString());
        UUID draftId = UUID.fromString(draftNode.path("id").asString());
        long draftVer = draftNode.path("version").asLong();

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/coupons/" + draftId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", Long.toString(draftVer))
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("status", "ACTIVE"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PLAN_LIMIT_REACHED"));

        UUID activeCouponId = findAnyActiveCouponId(tenantId);
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/coupons/" + activeCouponId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", "1")
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("status", "ARCHIVED"))))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.COUPONS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(9L);

        suite.mockMvc()
                .perform(patch("/api/v1/merchant/coupons/" + draftId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", Long.toString(draftVer))
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("status", "ACTIVE"))))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.COUPONS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(10L);
    }

    private void verifyStaffInvitationRaceAndExpiredCleanup(MerchantSessionFixture steppedOwner, UUID tenantId)
            throws Exception {
        List<Integer> inviteStatuses = runRace(
                10,
                idx -> performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/staff/invitations",
                                Map.of(
                                        "email",
                                        "staff.race." + idx + "@commerceos.test",
                                        "systemRole",
                                        "CATALOG",
                                        "extraPermissions",
                                        List.of()))
                        .getResponse()
                        .getStatus());
        assertThat(inviteStatuses.stream().filter(s -> s == 201).count()).isEqualTo(1);
        assertThat(inviteStatuses.stream().filter(s -> s == 409).count()).isEqualTo(9);
        assertThat(readCounter(tenantId, QuotaResource.STAFF_SEATS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(2L);

        UUID pendingId = findSinglePendingInvitationId(tenantId);
        suite.mockMvc()
                .perform(delete("/api/v1/merchant/staff/invitations/" + pendingId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .cookie(steppedOwner.sessionCookie()))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.STAFF_SEATS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(1L);

        MvcResult invToExpire = performMerchantPost(
                steppedOwner,
                tenantId,
                "/api/v1/merchant/staff/invitations",
                Map.of(
                        "email",
                        "stale.invite@commerceos.test",
                        "systemRole",
                        "CATALOG",
                        "extraPermissions",
                        List.of()));
        assertThat(invToExpire.getResponse().getStatus()).isEqualTo(201);
        UUID staleInviteId = UUID.fromString(jsonMapper
                .readTree(invToExpire.getResponse().getContentAsString())
                .path("invitationId")
                .asString());
        OffsetDateTime pastCreated =
                OffsetDateTime.ofInstant(clock.instant().minus(Duration.ofDays(8)), ZoneOffset.UTC);
        OffsetDateTime pastExpiry =
                OffsetDateTime.ofInstant(clock.instant().minus(Duration.ofHours(1)), ZoneOffset.UTC);
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.staff_invitations SET created_at = :created, expires_at = :exp WHERE id = :id")
                    .param("created", pastCreated)
                    .param("exp", pastExpiry)
                    .param("id", staleInviteId)
                    .update();
            return null;
        });
        assertThat(performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/staff/invitations",
                                Map.of(
                                        "email", "fresh.invite@commerceos.test",
                                        "systemRole", "CATALOG",
                                        "extraPermissions", List.of()))
                        .getResponse()
                        .getStatus())
                .isEqualTo(201);
        assertThat(readCounter(tenantId, QuotaResource.STAFF_SEATS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(2L);
    }

    private void verifyDowngradeSafeStaffAcceptanceAndUnblock(MerchantSessionFixture steppedOwner, UUID tenantId)
            throws Exception {
        setTenantPlan(tenantId, GROWTH_PLAN_ID, "GROWTH", 149_900L);
        MerchantSessionFixture m2 =
                suite.registerAndVerifyMerchant("m2@commerceos.test", "MemberTwo!2026", "Member Two");
        MerchantSessionFixture m3 =
                suite.registerAndVerifyMerchant("m3@commerceos.test", "MemberThree!2026", "Member Three");
        UUID m2MembershipId =
                suite.inviteAndAccept(steppedOwner, tenantId, m2.email(), SystemRole.CATALOG, List.of(), m2);
        String inv3RawToken = suite.createInvitation(steppedOwner, tenantId, m3.email(), SystemRole.CATALOG, List.of())
                .rawToken();
        assertThat(readCounter(tenantId, QuotaResource.STAFF_SEATS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(4L);

        UUID freshPending = findPendingInvitationByEmail(tenantId, "fresh.invite@commerceos.test");
        suite.mockMvc()
                .perform(delete("/api/v1/merchant/staff/invitations/" + freshPending)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .cookie(steppedOwner.sessionCookie()))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.STAFF_SEATS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(3L);

        setTenantPlan(tenantId, STARTER_PLAN_ID, "STARTER", 79_900L);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", m3.csrfToken())
                        .cookie(m3.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", inv3RawToken))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PLAN_LIMIT_REACHED"));

        suite.mockMvc()
                .perform(delete("/api/v1/merchant/staff/" + m2MembershipId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .cookie(steppedOwner.sessionCookie()))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/staff/invitations/accept")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", m3.csrfToken())
                        .cookie(m3.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", inv3RawToken))))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.STAFF_SEATS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(2L);
    }

    private void verifyCustomDomainRaceAndDowngradeDisconnect(MerchantSessionFixture steppedOwner, UUID tenantId)
            throws Exception {
        assertThat(performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/domains",
                                Map.of("hostname", "shop-starter.example"))
                        .getResponse()
                        .getStatus())
                .isEqualTo(403);

        setTenantPlan(tenantId, GROWTH_PLAN_ID, "GROWTH", 149_900L);
        List<Integer> domStatuses = runRace(
                5,
                idx -> performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/domains",
                                Map.of("hostname", "shop-race-" + idx + ".example"))
                        .getResponse()
                        .getStatus());
        assertThat(domStatuses.stream().filter(s -> s == 201).count()).isEqualTo(1);
        assertThat(domStatuses.stream().filter(s -> s == 409).count()).isEqualTo(4);
        assertThat(readCounter(tenantId, QuotaResource.CUSTOM_DOMAINS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(1L);

        UUID registeredDomainId = findActiveCustomDomainId(tenantId);
        setTenantPlan(tenantId, STARTER_PLAN_ID, "STARTER", 79_900L);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/domains/" + registeredDomainId + "/disconnect")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", "1")
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Downgraded cleanly"))))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.CUSTOM_DOMAINS, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(0L);
    }

    private void verifyStorageBytePrecisionLifecycleAndReaper(MerchantSessionFixture steppedOwner, UUID tenantId)
            throws Exception {
        MvcResult pRes = performMerchantPost(
                steppedOwner,
                tenantId,
                "/api/v1/merchant/products",
                Map.of(
                        "title",
                        "Media Quota Item",
                        "slug",
                        "media-quota-item",
                        "taxClass",
                        "STANDARD",
                        "codAllowed",
                        true));
        UUID productId = UUID.fromString(jsonMapper
                .readTree(pRes.getResponse().getContentAsString())
                .path("id")
                .asString());

        long preseededBytes = seedExactPublishedStorageBytes(tenantId, productId, 1_073_740_000L);
        setCounter(tenantId, QuotaResource.STORAGE_BYTES, QuotaResource.PERIOD_LIFETIME, preseededBytes);

        List<Integer> uploadInitStatuses = runRace(
                6,
                idx -> performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/media/uploads",
                                Map.of(
                                        "productId",
                                        productId.toString(),
                                        "contentType",
                                        "image/png",
                                        "sizeBytes",
                                        1000L,
                                        "altText",
                                        "Race img " + idx,
                                        "sortOrder",
                                        idx + 1))
                        .getResponse()
                        .getStatus());
        assertThat(uploadInitStatuses.stream().filter(s -> s == 201).count()).isEqualTo(1);
        assertThat(uploadInitStatuses.stream().filter(s -> s == 409).count()).isEqualTo(5);
        assertThat(readCounter(tenantId, QuotaResource.STORAGE_BYTES, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(1_073_741_000L);

        assertThat(performMerchantPost(
                                steppedOwner,
                                tenantId,
                                "/api/v1/merchant/media/uploads",
                                Map.of(
                                        "productId",
                                        productId.toString(),
                                        "contentType",
                                        "image/png",
                                        "sizeBytes",
                                        825L,
                                        "altText",
                                        "Too big by 1",
                                        "sortOrder",
                                        20))
                        .getResponse()
                        .getStatus())
                .isEqualTo(409);

        MvcResult exactInitRes = performMerchantPost(
                steppedOwner,
                tenantId,
                "/api/v1/merchant/media/uploads",
                Map.of(
                        "productId",
                        productId.toString(),
                        "contentType",
                        "image/png",
                        "sizeBytes",
                        824L,
                        "altText",
                        "Exact byte boundary",
                        "sortOrder",
                        21));
        assertThat(exactInitRes.getResponse().getStatus()).isEqualTo(201);
        assertThat(readCounter(tenantId, QuotaResource.STORAGE_BYTES, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(STARTER_STORAGE_LIMIT_BYTES);

        JsonNode initNode = jsonMapper.readTree(exactInitRes.getResponse().getContentAsString());
        UUID exactMediaId = UUID.fromString(initNode.path("mediaId").asString());
        long exactVer = initNode.path("version").asLong();
        byte[] smallPng = createTinyPngBytes();
        assertThat((long) smallPng.length).isLessThan(824L);
        executePresignedUpload(initNode.path("uploadAuthorization"), "tiny.png", "image/png", smallPng);

        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads/" + exactMediaId + "/complete")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", Long.toString(exactVer))
                        .cookie(steppedOwner.sessionCookie()))
                .andExpect(status().isAccepted());
        assertThat(readCounter(tenantId, QuotaResource.STORAGE_BYTES, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(1_073_741_000L + smallPng.length);

        UUID attempt1 = UUID.randomUUID();
        ClaimResult claim1 = mediaService.claimForProcessing(tenantId, exactMediaId, attempt1, Duration.ofMinutes(2));
        assertThat(claim1.outcome()).isEqualTo(ClaimOutcome.CLAIMED);
        byte[] derivativeBytes = new byte[250];
        String derSha =
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(derivativeBytes));
        String objectKey = "media/" + tenantId + "/" + productId + "/" + exactMediaId + "/derived.png";
        assertThat(mediaService.finalizePublishedDerivative(
                        tenantId,
                        exactMediaId,
                        attempt1,
                        objectKey,
                        new SanitizedDerivative(derivativeBytes, "image/png", "png", 64, 64, derSha)))
                .isTrue();
        assertThat(readCounter(tenantId, QuotaResource.STORAGE_BYTES, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(1_073_741_000L + 250L);

        long currentImageVer = findImageVersion(tenantId, exactMediaId);
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/products/" + productId + "/images/" + exactMediaId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("If-Match", Long.toString(currentImageVer))
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("active", false))))
                .andExpect(status().isOk());
        assertThat(readCounter(tenantId, QuotaResource.STORAGE_BYTES, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(1_073_741_000L);

        verifyRejectedMediaReleaseAndStaleReaper(steppedOwner, tenantId, productId, preseededBytes, smallPng);
    }

    private void verifyRejectedMediaReleaseAndStaleReaper(
            MerchantSessionFixture steppedOwner, UUID tenantId, UUID productId, long preseededBytes, byte[] smallPng)
            throws Exception {
        MvcResult rejectInitRes = performMerchantPost(
                steppedOwner,
                tenantId,
                "/api/v1/merchant/media/uploads",
                Map.of(
                        "productId",
                        productId.toString(),
                        "contentType",
                        "image/png",
                        "sizeBytes",
                        500L,
                        "altText",
                        "Will fail scan",
                        "sortOrder",
                        22));
        assertThat(rejectInitRes.getResponse().getStatus()).isEqualTo(201);
        JsonNode rejInitNode = jsonMapper.readTree(rejectInitRes.getResponse().getContentAsString());
        UUID rejectMediaId = UUID.fromString(rejInitNode.path("mediaId").asString());
        executePresignedUpload(rejInitNode.path("uploadAuthorization"), "bad.png", "image/png", smallPng);
        suite.mockMvc()
                .perform(post("/api/v1/merchant/media/uploads/" + rejectMediaId + "/complete")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header(
                                "If-Match",
                                Long.toString(rejInitNode.path("version").asLong()))
                        .cookie(steppedOwner.sessionCookie()))
                .andExpect(status().isAccepted());
        UUID attemptRej = UUID.randomUUID();
        assertThat(mediaService
                        .claimForProcessing(tenantId, rejectMediaId, attemptRej, Duration.ofMinutes(2))
                        .outcome())
                .isEqualTo(ClaimOutcome.CLAIMED);
        assertThat(mediaService.markContentRejected(tenantId, rejectMediaId, attemptRej, "INFECTED", "Rejected"))
                .isTrue();
        assertThat(readCounter(tenantId, QuotaResource.STORAGE_BYTES, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(1_073_741_000L);

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.product_images SET upload_expires_at = now() - interval '5 minutes' "
                            + "WHERE tenant_id = :tid AND status = 'UPLOADING'")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        retentionCoordinator.runForTenant(tenantId);
        assertThat(readCounter(tenantId, QuotaResource.STORAGE_BYTES, QuotaResource.PERIOD_LIFETIME))
                .isEqualTo(preseededBytes);
    }

    private void verifyMonthlyCommercialOrderRaceAndTestExemption(
            StoreFixture store, MerchantSessionFixture steppedOwner, UUID tenantId) throws Exception {
        UUID testVariantId = seedOrderReadyVariantShippingAndTax(tenantId);
        String monthPeriod = YearMonth.from(clock.instant().atZone(ZoneId.of("Asia/Kolkata")))
                .toString();
        seedHistoricalMonthlyOrders(tenantId, 248);
        setCounter(tenantId, QuotaResource.MONTHLY_ORDERS, monthPeriod, 248L);

        var guestCsrf = suite.fetchCsrf(store.storefrontOrigin(), store);
        List<PreparedGuestQuote> quotes = prepareDistinctGuestQuotes(tenantId, testVariantId, 8);
        List<Integer> orderStatuses = runRace(8, idx -> {
            PreparedGuestQuote q = quotes.get(idx);
            MockHttpServletRequestBuilder req = suite.signedStorefrontPost(
                            store,
                            "/api/v1/checkout/orders",
                            null,
                            Map.of(
                                    "quoteId",
                                    q.quoteId().toString(),
                                    "contactEmail",
                                    "race." + idx + "@buyer.test",
                                    "contactPhone",
                                    "9876543210",
                                    "paymentMethod",
                                    "COD"))
                    .header("X-CSRF-Token", guestCsrf.token())
                    .cookie(guestCsrf.cookie(), q.guestCartCookie())
                    .header("Idempotency-Key", "race-order-idem-" + idx);
            return suite.mockMvc().perform(req).andReturn().getResponse().getStatus();
        });
        assertThat(orderStatuses.stream().filter(s -> s == 201).count()).isEqualTo(2);
        assertThat(orderStatuses.stream().filter(s -> s == 409).count()).isEqualTo(6);
        assertThat(readCounter(tenantId, QuotaResource.MONTHLY_ORDERS, monthPeriod))
                .isEqualTo(250L);

        int winIdx = orderStatuses.indexOf(201);
        PreparedGuestQuote winQuote = quotes.get(winIdx);
        suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                                store,
                                "/api/v1/checkout/orders",
                                null,
                                Map.of(
                                        "quoteId",
                                        winQuote.quoteId().toString(),
                                        "contactEmail",
                                        "race." + winIdx + "@buyer.test",
                                        "contactPhone",
                                        "9876543210",
                                        "paymentMethod",
                                        "COD"))
                        .header("X-CSRF-Token", guestCsrf.token())
                        .cookie(guestCsrf.cookie(), winQuote.guestCartCookie())
                        .header("Idempotency-Key", "race-order-idem-" + winIdx))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.idempotentReplay").value(true));
        assertThat(readCounter(tenantId, QuotaResource.MONTHLY_ORDERS, monthPeriod))
                .isEqualTo(250L);

        UUID testConnId = UUID.randomUUID();
        when(testPaymentPort.findTestConnectionSummary(tenantId))
                .thenReturn(Optional.of(new ConnectionReadinessSummary(
                        testConnId,
                        "pconn_test_10e2",
                        "rzp_test_****10e2",
                        PaymentConnectionStatus.ACTIVE,
                        PaymentConnectionValidationStatus.VERIFIED,
                        clock.instant().minusSeconds(60),
                        clock.instant().minusSeconds(60))));
        when(testPaymentPort.initiateTestOrderPayment(eq(tenantId), any(), any(Long.class), eq("INR"), any()))
                .thenReturn(new TestPaymentOutcome(
                        true, UUID.randomUUID(), "order_test_10e2", testConnId, "pconn_test_10e2", null, null));

        suite.mockMvc()
                .perform(post("/api/v1/merchant/onboarding/test-checkout")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", steppedOwner.csrfToken())
                        .header("Idempotency-Key", "test-checkout-exempt-10e2")
                        .cookie(steppedOwner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("variantId", testVariantId.toString(), "quantity", 1, "postalCode", "560001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"));
        assertThat(readCounter(tenantId, QuotaResource.MONTHLY_ORDERS, monthPeriod))
                .isEqualTo(250L);
    }

    private MvcResult performMerchantPost(
            MerchantSessionFixture actor, UUID tenantId, String path, Map<String, Object> body) throws Exception {
        return suite.mockMvc()
                .perform(merchantPost(actor, tenantId, path).content(jsonMapper.writeValueAsString(body)))
                .andReturn();
    }

    private static MockHttpServletRequestBuilder merchantPost(
            MerchantSessionFixture actor, UUID tenantId, String path) {
        return post(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-CSRF-Token", actor.csrfToken())
                .cookie(actor.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON);
    }

    private List<Integer> runRace(int threads, IntAction action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                Callable<Integer> task = () -> {
                    ready.countDown();
                    start.await(15, TimeUnit.SECONDS);
                    return action.run(idx);
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = new ArrayList<>(threads);
            for (Future<Integer> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS));
            }
            return statuses;
        } finally {
            pool.shutdownNow();
        }
    }

    private void setTenantPlan(UUID tenantId, UUID planId, String planCode, long monthlyPricePaise) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.subscriptions
                            SET plan_id = :planId,
                                plan_code_snapshot = :planCode,
                                unit_price_paise = :price,
                                version = version + 1,
                                updated_at = :now
                            WHERE tenant_id = :tenantId
                            """)
                    .param("planId", planId)
                    .param("planCode", planCode)
                    .param("price", monthlyPricePaise)
                    .param("tenantId", tenantId)
                    .param("now", OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                    .update();
            return null;
        });
        entitlementCacheService.invalidateTenant(tenantId);
    }

    private void setCounter(UUID tenantId, QuotaResource resource, String period, long value) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.usage_counters (
                                tenant_id, entitlement_key, period, used_value, updated_at
                            ) VALUES (
                                :tid, :key, :period, :val, now()
                            )
                            ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE
                                SET used_value = EXCLUDED.used_value,
                                    updated_at = now()
                            """)
                    .param("tid", tenantId)
                    .param("key", resource.counterKey())
                    .param("period", period)
                    .param("val", value)
                    .update();
            return null;
        });
    }

    private long readCounter(UUID tenantId, QuotaResource resource, String period) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT used_value FROM public.usage_counters WHERE tenant_id = :tid "
                                + "AND entitlement_key = :key AND period = :period")
                        .param("tid", tenantId)
                        .param("key", resource.counterKey())
                        .param("period", period)
                        .query(Long.class)
                        .single());
    }

    private int countTenantRows(UUID tenantId, String table, String predicate) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT COUNT(*) FROM " + table + " WHERE tenant_id = :tid AND " + predicate)
                        .param("tid", tenantId)
                        .query(Integer.class)
                        .single());
    }

    private void seedProducts(UUID tenantId, int count) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            for (int i = 0; i < count; i++) {
                jdbcClient
                        .sql("""
                                INSERT INTO public.products (
                                    id, tenant_id, title, slug, status, tax_class, hsn_code,
                                    country_of_origin, cod_allowed, version, created_at, updated_at
                                ) VALUES (
                                    :id, :tid, :title, :slug, 'DRAFT', 'STANDARD', '61091000',
                                    'IN', true, 1, now(), now()
                                )
                                """)
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("title", "Seed Prod " + i)
                        .param("slug", "seed-prod-" + i)
                        .update();
            }
            return null;
        });
    }

    private void seedVariants(UUID tenantId, UUID productId, int count) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            for (int i = 0; i < count; i++) {
                jdbcClient
                        .sql("""
                                INSERT INTO public.product_variants (
                                    id, tenant_id, product_id, sku, option_signature, price_paise,
                                    currency, active, weight_g, version, created_at, updated_at
                                ) VALUES (
                                    :id, :tid, :pid, :sku, :sig, 10000,
                                    'INR', true, 100, 1, now(), now()
                                )
                                """)
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("pid", productId)
                        .param("sku", "SEED-SKU-" + i)
                        .param("sig", "seed=" + i)
                        .update();
            }
            return null;
        });
    }

    private void seedAddons(UUID tenantId, int count) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            for (int i = 0; i < count; i++) {
                jdbcClient
                        .sql("""
                                INSERT INTO public.addon_definitions (
                                    id, tenant_id, code, type, label, price_paise,
                                    currency, validation_schema, active, version, created_at, updated_at
                                ) VALUES (
                                    :id, :tid, :code, 'TEXT', :label, 1000,
                                    'INR', '{}'::jsonb, true, 1, now(), now()
                                )
                                """)
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("code", "seed_addon_" + i)
                        .param("label", "Seed Addon " + i)
                        .update();
            }
            return null;
        });
    }

    private void seedActiveCoupons(UUID tenantId, int count) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            for (int i = 0; i < count; i++) {
                jdbcClient
                        .sql("""
                                INSERT INTO public.coupons (
                                    id, tenant_id, normalized_code, name, discount_type,
                                    discount_amount_paise, min_subtotal_paise, currency,
                                    valid_from, valid_until, applies_to_all, verified_customer_required,
                                    status, version, created_at, updated_at
                                ) VALUES (
                                    :id, :tid, :code, :name, 'FIXED',
                                    1000, 5000, 'INR',
                                    now() - interval '1 hour', now() + interval '1 day', true, false,
                                    'ACTIVE', 1, now(), now()
                                )
                                """)
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("code", "SEEDCPN" + i)
                        .param("name", "Seed Coupon " + i)
                        .update();
            }
            return null;
        });
    }

    private long seedExactPublishedStorageBytes(UUID tenantId, UUID productId, long targetTotalBytes) {
        long chunkSize = 10_400_000L;
        suite.executeInTrustedTenantTx(tenantId, () -> {
            long remaining = targetTotalBytes;
            int idx = 0;
            while (remaining > 0) {
                long part = Math.min(chunkSize, remaining);
                UUID id = UUID.randomUUID();
                UUID upId = UUID.randomUUID();
                String qKey = "quarantine/" + tenantId + "/" + id + "/u.png";
                String objKey = "media/" + tenantId + "/" + productId + "/" + id + "/v1.png";
                jdbcClient
                        .sql("""
                                INSERT INTO public.product_images (
                                    id, tenant_id, product_id, upload_id, object_key, quarantine_key,
                                    alt_text, sort_order, status, active, expected_content_type,
                                    expected_size_bytes, upload_expires_at, verified_content_type,
                                    verified_size_bytes, checksum, derivative_width, derivative_height,
                                    version, created_at, updated_at
                                ) VALUES (
                                    :id, :tid, :pid, :uid, :objKey, :qKey,
                                    :alt, :sortOrder, 'PUBLISHED', true, 'image/png',
                                    :sizeBytes, now() + interval '1 hour', 'image/png',
                                    :sizeBytes, :checksum, 64, 64,
                                    1, now(), now()
                                )
                                """)
                        .param("id", id)
                        .param("tid", tenantId)
                        .param("pid", productId)
                        .param("uid", upId)
                        .param("objKey", objKey)
                        .param("qKey", qKey)
                        .param("alt", "Preseed image " + idx++)
                        .param("sortOrder", idx)
                        .param("sizeBytes", part)
                        .param("checksum", "0".repeat(64))
                        .update();
                remaining -= part;
            }
            return null;
        });
        return targetTotalBytes;
    }

    private UUID seedOrderReadyVariantShippingAndTax(UUID tenantId) {
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        UUID locId = UUID.randomUUID();
        UUID merchTax = UUID.randomUUID();
        UUID shipTax = UUID.randomUUID();
        UUID codTax = UUID.randomUUID();
        UUID zoneId = UUID.randomUUID();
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
            jdbcClient.sql("""
                            INSERT INTO public.stock_locations (
                                id, tenant_id, code, name, address_line1, city, state_code,
                                postal_code, country_code, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'wh-10e2', 'Main WH', '1 St', 'Bengaluru', 'KA',
                                '560001', 'IN', true, 1, now(), now()
                            )
                            """).param("id", locId).param("tid", tenantId).update();
            jdbcClient.sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, hsn_code,
                                country_of_origin, cod_allowed, published_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'Order Product', 'order-product', 'PUBLISHED', 'STANDARD',
                                '61091000', 'IN', true, now(), 1, now(), now()
                            )
                            """).param("id", prodId).param("tid", tenantId).update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pid, 'ORD-SKU-1', 'DEFAULT', 50000,
                                'INR', true, 200, 1, now(), now()
                            )
                            """)
                    .param("id", varId)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.inventory_items (
                                id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                                quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :vid, :locId, 200, 0, 0,
                                0, 2, false, 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", varId)
                    .param("locId", locId)
                    .update();
            for (UUID taxId : List.of(merchTax, shipTax, codTax)) {
                String hsn = taxId.equals(merchTax) ? "61091000" : "996812";
                jdbcClient
                        .sql("""
                                INSERT INTO public.tax_rules (
                                    id, tenant_id, tax_class, hsn_code, min_unit_price_paise, gst_rate_bps,
                                    effective_from, status, version, created_at, updated_at
                                ) VALUES (
                                    :id, :tid, 'STANDARD', :hsn, 0, 1200,
                                    now() - interval '1 day', 'ACTIVE', 1, now(), now()
                                )
                                ON CONFLICT DO NOTHING
                                """)
                        .param("id", taxId)
                        .param("tid", tenantId)
                        .param("hsn", hsn)
                        .update();
            }
            jdbcClient
                    .sql("""
                            INSERT INTO public.shipping_zones (
                                id, tenant_id, name, postal_rules, method, rate_rules, cod_rules,
                                active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'BLR', '{"pins":["560001"]}'::jsonb, 'FLAT',
                                cast(:rates as jsonb), cast(:cod as jsonb), true, 1, now(), now()
                            )
                            """)
                    .param("id", zoneId)
                    .param("tid", tenantId)
                    .param("rates", "{\"flatChargePaise\":0,\"shippingTaxRuleId\":\"" + shipTax + "\"}")
                    .param(
                            "cod",
                            "{\"enabled\":true,\"feePaise\":0,\"minimumPaise\":1000,"
                                    + "\"maximumPaise\":500000,\"allowCustomItems\":true,\"taxRuleId\":\""
                                    + codTax
                                    + "\"}")
                    .update();
            return null;
        });
        return varId;
    }

    private void seedHistoricalMonthlyOrders(UUID tenantId, int count) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            OffsetDateTime ts = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            for (int i = 0; i < count; i++) {
                jdbcClient
                        .sql("""
                                INSERT INTO public.orders (
                                    id, tenant_id, display_number, payment_method, is_test,
                                    contact_snapshot, address_snapshot, policy_snapshot,
                                    currency, subtotal_paise, taxable_paise, tax_paise, grand_total_paise,
                                    status, version, created_at, updated_at
                                ) VALUES (
                                    :id, :tid, :disp, 'COD', false,
                                    '{}'::jsonb, '{}'::jsonb, '{}'::jsonb,
                                    'INR', 50000, 50000, 0, 50000,
                                    'CONFIRMED', 1, :ts, :ts
                                )
                                """)
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("disp", "ORD-2027-" + String.format("%05d", i + 1001))
                        .param("ts", ts)
                        .update();
            }
            return null;
        });
    }

    private List<PreparedGuestQuote> prepareDistinctGuestQuotes(UUID tenantId, UUID variantId, int count) {
        List<PreparedGuestQuote> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            MockHttpServletRequest addReq = new MockHttpServletRequest("POST", "/api/v1/cart/items");
            addReq.setRemoteAddr("198.51.100." + (10 + i));
            MockHttpServletResponse addRes = new MockHttpServletResponse();
            var cart = cartService.addItem(
                    null, tenantId, new AddCartItemRequest(variantId, 1, List.of()), addReq, addRes);
            Cookie rawCookie = addRes.getCookie(guestCartCookieHelper.cookieName());
            assertThat(rawCookie).isNotNull();

            MockHttpServletRequest qReq = new MockHttpServletRequest("POST", "/api/v1/checkout/quotes");
            qReq.setRemoteAddr("198.51.100." + (10 + i));
            qReq.setCookies(rawCookie);
            MockHttpServletResponse qRes = new MockHttpServletResponse();
            GuestAddressInput addr = new GuestAddressInput(
                    "Buyer " + i, "9876543210", "1 MG Road", null, "Bengaluru", "KA", "560001", "IN");
            var quote = quoteService.createQuote(
                    null,
                    tenantId,
                    new CreateCheckoutQuoteRequest(cart.version(), null, addr, PaymentMethod.COD),
                    qReq,
                    qRes);
            out.add(new PreparedGuestQuote(quote.quoteId(), rawCookie));
        }
        return out;
    }

    private void assertAnalyticsStatus(
            MerchantSessionFixture owner, UUID tenantId, LocalDate start, LocalDate end, int expectedStatus)
            throws Exception {
        suite.mockMvc()
                .perform(get("/api/v1/merchant/analytics")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .param("startDate", start.toString())
                        .param("endDate", end.toString())
                        .param("timezone", "Asia/Kolkata"))
                .andExpect(status().is(expectedStatus));
    }

    private void assertExportAllowed(MerchantSessionFixture owner, UUID tenantId, String idemKey) throws Exception {
        suite.mockMvc()
                .perform(post("/api/v1/merchant/exports")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("Idempotency-Key", idemKey)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("type", "SALES"))))
                .andExpect(status().isAccepted());
    }

    private boolean fetchStorefrontBadgeFlag(StoreFixture store) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/storefront/config").header("Origin", store.storefrontOrigin()),
                        "GET",
                        "/api/v1/storefront/config",
                        store.primaryHost()))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("showPlatformBadge")
                .asBoolean();
    }

    private void executePresignedUpload(JsonNode authNode, String fileName, String contentType, byte[] bytes)
            throws Exception {
        String boundary = "----Quota10E2Boundary" + Long.toHexString(System.nanoTime());
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        JsonNode fields = authNode.path("formFields");
        for (var it = fields.properties().iterator(); it.hasNext(); ) {
            var entry = it.next();
            body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(("Content-Disposition: form-data; name=\"" + entry.getKey() + "\"\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            body.write(entry.getValue().asString().getBytes(StandardCharsets.UTF_8));
            body.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        body.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        body.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(bytes);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest req = HttpRequest.newBuilder(URI.create(authNode.path("url").asString()))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isBetween(200, 299);
    }

    private static byte[] createTinyPngBytes() throws Exception {
        BufferedImage img = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    private UUID findProductIdBySlug(UUID tenantId, String slug) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.products WHERE tenant_id = :tid AND slug = :slug")
                        .param("tid", tenantId)
                        .param("slug", slug)
                        .query(UUID.class)
                        .single());
    }

    private UUID findFirstProductBySlugPrefix(UUID tenantId, String slugPrefix) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.products WHERE tenant_id = :tid AND slug LIKE :prefix "
                                + "ORDER BY created_at LIMIT 1")
                        .param("tid", tenantId)
                        .param("prefix", slugPrefix)
                        .query(UUID.class)
                        .single());
    }

    private long findProductVersion(UUID tenantId, UUID productId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT version FROM public.products WHERE tenant_id = :tid AND id = :id")
                        .param("tid", tenantId)
                        .param("id", productId)
                        .query(Long.class)
                        .single());
    }

    private UUID findAnyActiveVariantId(UUID tenantId, UUID productId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.product_variants WHERE tenant_id = :tid AND product_id = :pid "
                                + "AND active = true LIMIT 1")
                        .param("tid", tenantId)
                        .param("pid", productId)
                        .query(UUID.class)
                        .single());
    }

    private UUID findAnyActiveAddonId(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.addon_definitions WHERE tenant_id = :tid AND active = true LIMIT 1")
                        .param("tid", tenantId)
                        .query(UUID.class)
                        .single());
    }

    private UUID findAnyActiveCouponId(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.coupons WHERE tenant_id = :tid AND status = 'ACTIVE' LIMIT 1")
                        .param("tid", tenantId)
                        .query(UUID.class)
                        .single());
    }

    private UUID findSinglePendingInvitationId(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.staff_invitations WHERE tenant_id = :tid AND status = 'PENDING'")
                        .param("tid", tenantId)
                        .query(UUID.class)
                        .single());
    }

    private UUID findPendingInvitationByEmail(UUID tenantId, String email) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.staff_invitations WHERE tenant_id = :tid "
                                + "AND normalized_email = :email AND status = 'PENDING'")
                        .param("tid", tenantId)
                        .param("email", email)
                        .query(UUID.class)
                        .single());
    }

    private UUID findActiveCustomDomainId(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.tenant_domains WHERE tenant_id = :tid "
                                + "AND domain_type = 'CUSTOM' AND status <> 'DISCONNECTED' LIMIT 1")
                        .param("tid", tenantId)
                        .query(UUID.class)
                        .single());
    }

    private long findImageVersion(UUID tenantId, UUID mediaId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT version FROM public.product_images WHERE tenant_id = :tid AND id = :id")
                        .param("tid", tenantId)
                        .param("id", mediaId)
                        .query(Long.class)
                        .single());
    }

    private VariantAxisFixture createVariantAxisOptions(
            MerchantSessionFixture actor, UUID tenantId, String code, int valueCount) throws Exception {
        List<Map<String, Object>> values = new ArrayList<>(valueCount);
        for (int i = 0; i < valueCount; i++) {
            values.add(Map.of("code", "opt_" + i, "label", "Option " + i, "sortOrder", i + 1));
        }
        MvcResult res = performMerchantPost(
                actor,
                tenantId,
                "/api/v1/merchant/attributes",
                Map.of(
                        "code",
                        code,
                        "label",
                        "Axis " + code,
                        "type",
                        "SELECT",
                        "filterable",
                        true,
                        "variantAxis",
                        true,
                        "values",
                        values));
        assertThat(res.getResponse().getStatus()).isEqualTo(201);
        JsonNode root = jsonMapper.readTree(res.getResponse().getContentAsString());
        UUID attrId = UUID.fromString(root.path("id").asString());
        List<UUID> valIds = new ArrayList<>(valueCount);
        for (JsonNode valNode : root.path("values")) {
            valIds.add(UUID.fromString(valNode.path("id").asString()));
        }
        return new VariantAxisFixture(attrId, valIds);
    }

    @FunctionalInterface
    private interface IntAction {
        int run(int index) throws Exception;
    }

    private record PreparedGuestQuote(UUID quoteId, Cookie guestCartCookie) {}

    private record VariantAxisFixture(UUID attributeId, List<UUID> valueIds) {
        List<Map<String, String>> selection(int index) {
            return List.of(Map.of(
                    "attributeId",
                    attributeId.toString(),
                    "attributeValueId",
                    valueIds.get(index).toString()));
        }
    }
}
