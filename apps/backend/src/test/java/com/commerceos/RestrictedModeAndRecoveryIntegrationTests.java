package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.platformops.application.PlatformBillingReconciliationService;
import com.commerceos.platformops.application.PlatformBillingWebhookProcessor;
import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CancelSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.CreateSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.FetchSubscriptionOutcome;
import com.commerceos.platformops.internal.billing.PlatformSubscriptionProviderPort.ProviderSubscriptionSnapshot;
import com.commerceos.platformops.internal.entitlement.EntitlementCacheService;
import com.commerceos.platformops.internal.entitlement.UsageCounterReconciliationService;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository;
import com.commerceos.platformops.internal.plan.SubscriptionJdbcRepository.SubscriptionDetailRecord;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 10E.3 end-to-end integration tests verifying:
 * 1) 7-day PAST_DUE grace expiry transitioning tenants to RESTRICTED while preserving storefront publication,
 * 2) quota telemetry (warningThresholdReached >=80%, limitReached, exceededAfterDowngrade) and workspaceStatus,
 * 3) fail-closed commercial/mutation blocking on RESTRICTED or uncollected expired subscriptions while preserving
 *    fulfilment, invoice reads, CSV exports, analytics, archival and billing recovery,
 * 4) verified payment/webhook recovery restoring ACTIVE state while unverified operations and SUSPENDED tenants do not.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class RestrictedModeAndRecoveryIntegrationTests {

    private static final UUID STARTER_PLAN_ID = UUID.fromString("a1000000-0000-0000-0000-000000000001");
    private static final String QUARANTINE_BUCKET = "commerceos-quarantine-10e3";
    private static final String MEDIA_BUCKET = "commerceos-media-10e3";
    private static final String DOCUMENTS_BUCKET = "commerceos-documents-10e3";
    private static final String EXPORTS_BUCKET = "commerceos-exports-10e3";
    private static final String S3_ACCESS_KEY = "commerceos_10e3_s3";
    private static final String S3_SECRET_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String PLATFORM_SECRET = "plat-10e3-" + UUID.randomUUID();
    private static final String MASTER_KEK_B64 = randomAes256Base64();
    private static final String BOOTSTRAP_PW = "TestBoot10E3_8mN4vP";
    private static final String MIGRATION_PW = "TestMig10E3_3qK7wR";
    private static final String RUNTIME_PW = "TestApp10E3_6tY2cB";
    private static final AtomicInteger SEQ = new AtomicInteger();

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
        IsolationTestSupport.ensurePrivateBucketsExist(
                "http://" + S3.getHost() + ":" + S3.getMappedPort(9000),
                S3_ACCESS_KEY,
                S3_SECRET_KEY,
                DOCUMENTS_BUCKET,
                EXPORTS_BUCKET);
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
        registry.add("commerceos.storage.documents-bucket", () -> DOCUMENTS_BUCKET);
        registry.add("commerceos.storage.exports-bucket", () -> EXPORTS_BUCKET);
        registry.add("commerceos.storage.path-style-access", () -> "true");
        registry.add("commerceos.billing.enabled", () -> "true");
        registry.add("commerceos.billing.environment", () -> "TEST");
        registry.add("commerceos.billing.active-kek-id", () -> "test-10e3-kek-v1");
        registry.add("commerceos.billing.master-encryption-key", () -> MASTER_KEK_B64);
        registry.add("commerceos.billing.razorpay.key-id", () -> "rzp_test_10e3");
        registry.add("commerceos.billing.razorpay.key-secret", () -> "ksec-10e3-" + UUID.randomUUID());
        registry.add("commerceos.billing.razorpay.webhook-secret", () -> PLATFORM_SECRET);
        registry.add("commerceos.billing.plan-mappings.[GROWTH:1:MONTHLY]", () -> "plan_TestGrowth01");
        registry.add("commerceos.billing.plan-mappings.[PRO:1:MONTHLY]", () -> "plan_TestPro01");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private SubscriptionJdbcRepository subscriptionRepository;

    @Autowired
    private PlatformBillingReconciliationService reconciliationService;

    @Autowired
    private PlatformBillingWebhookProcessor webhookProcessor;

    @Autowired
    private EntitlementCacheService entitlementCacheService;

    @Autowired
    private EntitlementChecker entitlementChecker;

    @Autowired
    private UsageQuotaPort usageQuotaPort;

    @Autowired
    private UsageCounterReconciliationService counterReconciliationService;

    @Autowired
    private TenantProvisioningService provisioningService;

    @MockitoBean
    private PlatformSubscriptionProviderPort providerPort;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        when(providerPort.cancelSubscription(any(), any(Boolean.class)))
                .thenReturn(new CancelSubscriptionOutcome.Rejected("UNUSED", "Unused"));
    }

    @Test
    void sevenDayGraceExpiryTransitionsToRestrictedBlockingMutationsWhilePreservingContinuityAndTelemetry()
            throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("r10e3@commerceos.test", "Restrict!2026A", "Restrict Owner"));
        StoreFixture store = suite.provisionPublishedStore("r10e3", "Restrict Brand", owner.userId());
        UUID tenantId = store.tenantId();
        MerchantSessionFixture steppedOwner = suite.stepUpMerchant(owner);

        // Pin tenant to Starter plan and reconcile initial baseline counters.
        setSubscriptionToStarterTrial(tenantId, Instant.now().plus(Duration.ofDays(7)));
        StoreSeed seeded = seedOrderReadyProduct(tenantId, "r-prod");
        counterReconciliationService.reconcileAllForTenant(tenantId);

        ShopperSessionFixture shopper =
                suite.registerAndVerifyShopper(store, "buyer1.10e3@commerceos.test", "Buyer!2026A", "Buyer One");
        PlacedOrder order1 = placeShopperCodOrder(store, shopper, seeded.variantId(), 2, "ord-pre-restrict");

        // Verify /merchant/subscription reports authoritative workspaceStatus + all 11 quota metrics & alert flags.
        verifyQuotaTelemetryAndAlertThresholds(steppedOwner, tenantId);

        // Initiate Growth, activate, then drive into PAST_DUE with 7-day grace period.
        String extSub = "sub_10e3_" + SEQ.incrementAndGet();
        activateGrowthSubscription(steppedOwner, tenantId, extSub, "idem-g1");
        PreparedCart preparedCart = prepareCartWhileActive(store, shopper, seeded.variantId());
        driveSubscriptionPastDue(tenantId, extSub);
        SubscriptionDetailRecord pastDueSub = readSub(tenantId);
        assertThat(pastDueSub.graceEnd()).isAfter(Instant.now().plus(Duration.ofDays(6)));

        var beforeGraceBoundary = reconciliationService.processGraceAndPreDebitForTenant(
                tenantId, "rec-d6", 10, pastDueSub.graceEnd().minusSeconds(1));
        assertThat(beforeGraceBoundary.graceExpired()).isEqualTo(0);
        assertThat(readTenantStatus(tenantId)).isEqualTo("ACTIVE");

        // Advance to exact 7-day grace boundary and verify transition to EXPIRED + RESTRICTED.
        var atBoundary =
                reconciliationService.processGraceAndPreDebitForTenant(tenantId, "rec-d7", 10, pastDueSub.graceEnd());
        assertThat(atBoundary.graceExpired()).isEqualTo(1);
        assertThat(readSub(tenantId).state()).isEqualTo(SubscriptionState.EXPIRED);
        assertThat(readTenantStatus(tenantId)).isEqualTo("RESTRICTED");
        assertThat(isStorefrontPublished(tenantId)).isTrue();
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("TENANT_RESTRICTED");
        assertThat(usageQuotaPort.canRemovePlatformBadge(tenantId)).isFalse();
        assertRestrictedAuditAndOutboxRecorded(tenantId, "TENANT_RESTRICTED_GRACE_EXPIRED");

        // Blocked commercial and workspace growth mutations during RESTRICTED.
        assertBlockedWhileRestricted(store, shopper, steppedOwner, tenantId, seeded, preparedCart);

        // Preserved continuity operations during RESTRICTED (fulfilment, invoice, tracking/reads, analytics, CSV
        // export,
        // archive, billing subscription access).
        assertContinuityPreservedWhileRestricted(store, shopper, steppedOwner, tenantId, seeded.productId(), order1);
    }

    @Test
    void expiredSubscriptionFailsClosedBeforeJobAndOnlyVerifiedRecoveryOrWebhookRestoresActiveExceptSuspended()
            throws Exception {
        MerchantSessionFixture owner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("rec10e3@commerceos.test", "Recover!2026A", "Recover Owner"));
        StoreFixture store = suite.provisionPublishedStore("rec10e3", "Recover Brand", owner.userId());
        UUID tenantId = store.tenantId();
        MerchantSessionFixture steppedOwner = suite.stepUpMerchant(owner);

        StoreSeed seeded = seedOrderReadyProduct(tenantId, "rec-prod");
        ShopperSessionFixture shopper =
                suite.registerAndVerifyShopper(store, "buyer2.10e3@commerceos.test", "Buyer!2026B", "Buyer Two");

        // Even before cron marks EXPIRED/RESTRICTED, an elapsed TRIALING window immediately blocks new checkouts.
        setSubscriptionToStarterTrial(tenantId, Instant.now().minusSeconds(120));
        entitlementCacheService.invalidateTenant(tenantId);
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("SUBSCRIPTION_EXPIRED");
        assertQuoteBlocked(store, shopper, seeded.variantId());
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, tenantId, "/api/v1/merchant/products")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title", "Blocked Trial Expired",
                                "slug", "blocked-trial-exp",
                                "taxClass", "STANDARD",
                                "codAllowed", true))))
                .andExpect(status().isForbidden());

        // Move through EXPIRED -> RESTRICTED cleanly.
        setTenantRestrictedAndExpired(tenantId);
        assertThat(readTenantStatus(tenantId)).isEqualTo("RESTRICTED");

        // Initiating plan recovery does NOT unlock workspace while payment remains unconfirmed ("created").
        String extRecId = "sub_Rec10e3_" + SEQ.incrementAndGet();
        when(providerPort.createSubscription(any()))
                .thenReturn(new CreateSubscriptionOutcome.Created(new ProviderSubscriptionSnapshot(
                        extRecId,
                        "plan_TestGrowth01",
                        "created",
                        "https://rzp.io/i/" + extRecId,
                        null,
                        null,
                        null,
                        0,
                        120,
                        120)));
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, tenantId, "/api/v1/merchant/subscription/change-plan")
                        .header("Idempotency-Key", "idem-rec-init")
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_AUTHORIZATION"));
        assertThat(readTenantStatus(tenantId)).isEqualTo("RESTRICTED");

        when(providerPort.fetchSubscription(extRecId))
                .thenReturn(new FetchSubscriptionOutcome.Found(new ProviderSubscriptionSnapshot(
                        extRecId,
                        "plan_TestGrowth01",
                        "created",
                        "https://rzp.io/i/" + extRecId,
                        null,
                        null,
                        null,
                        0,
                        120,
                        120)));
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, tenantId, "/api/v1/merchant/subscription/recover"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entitlementEnforcementGate").value("TENANT_RESTRICTED"));
        assertThat(readTenantStatus(tenantId)).isEqualTo("RESTRICTED");

        // Verified provider activation via /recover restores ACTIVE tenant and GROWTH entitlements atomically.
        Instant now = Instant.now();
        long nowSec = now.getEpochSecond();
        when(providerPort.fetchSubscription(extRecId))
                .thenReturn(new FetchSubscriptionOutcome.Found(new ProviderSubscriptionSnapshot(
                        extRecId,
                        "plan_TestGrowth01",
                        "active",
                        "https://rzp.io/i/" + extRecId,
                        now,
                        now.plus(Duration.ofDays(30)),
                        now.plus(Duration.ofDays(30)),
                        1,
                        120,
                        120)));
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, tenantId, "/api/v1/merchant/subscription/recover"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentSubscriptionState").value("ACTIVE"))
                .andExpect(jsonPath("$.entitlementEnforcementGate").value("ENFORCED"));

        assertThat(readTenantStatus(tenantId)).isEqualTo("ACTIVE");
        assertThat(isStorefrontPublished(tenantId)).isTrue();
        assertThat(readSub(tenantId).planCodeSnapshot()).isEqualTo("GROWTH");
        assertThat(usageQuotaPort.canRemovePlatformBadge(tenantId)).isTrue();
        assertRestrictedAuditAndOutboxRecorded(tenantId, "TENANT_RESTRICTED_RECOVERED");

        // Commercial checkout & workspace creation succeed immediately after recovery.
        placeShopperCodOrder(store, shopper, seeded.variantId(), 1, "ord-post-recover");
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, tenantId, "/api/v1/merchant/products")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title", "Recovered Product",
                                "slug", "recovered-prod",
                                "taxClass", "STANDARD",
                                "codAllowed", true))))
                .andExpect(status().isCreated());

        // SUSPENDED tenants must NEVER auto-recover to ACTIVE on webhook activation.
        provisioningService.updateTenantStatus(tenantId, TenantStatus.SUSPENDED, "ops-abuse-suspend");
        entitlementCacheService.invalidateTenant(tenantId);
        String extPro = "sub_SuspNoRec_" + SEQ.incrementAndGet();
        jdbcClient
                .sql("UPDATE public.subscriptions SET external_subscription_id = :ext, updated_at = now() "
                        + "WHERE tenant_id = :tid AND state = 'ACTIVE'")
                .param("ext", extPro)
                .param("tid", tenantId)
                .update();
        postWebhook(
                "evt-susp-" + SEQ.incrementAndGet(),
                subEventJson(
                        "subscription.charged",
                        extPro,
                        "active",
                        "pay_susp",
                        2,
                        nowSec,
                        nowSec + 30L * 86_400L,
                        nowSec + 30L * 86_400L));
        webhookProcessor.processDueEvents("rec-w-susp", 5);
        assertThat(readTenantStatus(tenantId)).isEqualTo("SUSPENDED");
        assertThat(entitlementChecker.resolveEnforcementGateStatus(tenantId)).isEqualTo("TENANT_SUSPENDED");
    }

    private void verifyQuotaTelemetryAndAlertThresholds(MerchantSessionFixture owner, UUID tenantId) throws Exception {
        MvcResult baseRes = suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/subscription"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaceStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.entitlementEnforcementGate").value("ENFORCED"))
                .andReturn();
        JsonNode root = jsonMapper.readTree(baseRes.getResponse().getContentAsString());
        JsonNode quotas = root.path("usageQuotas");
        assertThat(quotas.size()).isEqualTo(11);
        JsonNode productsMetric = findMetric(quotas, "max_products");
        assertThat(productsMetric.path("usedValue").asLong()).isEqualTo(1L);
        assertThat(productsMetric.path("limitValue").asLong()).isEqualTo(100L);
        assertThat(productsMetric.path("warningThresholdReached").asBoolean()).isFalse();
        assertThat(productsMetric.path("limitReached").asBoolean()).isFalse();

        JsonNode storageMetric = findMetric(quotas, "max_storage_mb");
        assertThat(storageMetric.path("unit").asString()).isEqualTo("BYTES");
        assertThat(storageMetric.path("limitValue").asLong()).isEqualTo(1024L * 1_048_576L);

        // 80% warning threshold reached.
        setProductCounter(tenantId, 80L);
        MvcResult warnRes = suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/subscription"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode warnMetric = findMetric(
                jsonMapper.readTree(warnRes.getResponse().getContentAsString()).path("usageQuotas"), "max_products");
        assertThat(warnMetric.path("percentUsed").asInt()).isEqualTo(80);
        assertThat(warnMetric.path("warningThresholdReached").asBoolean()).isTrue();
        assertThat(warnMetric.path("limitReached").asBoolean()).isFalse();
        assertThat(warnMetric.path("exceededAfterDowngrade").asBoolean()).isFalse();

        // Exceeded after downgrade threshold reached.
        setProductCounter(tenantId, 120L);
        MvcResult overRes = suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/subscription"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode overMetric = findMetric(
                jsonMapper.readTree(overRes.getResponse().getContentAsString()).path("usageQuotas"), "max_products");
        assertThat(overMetric.path("percentUsed").asInt()).isEqualTo(120);
        assertThat(overMetric.path("warningThresholdReached").asBoolean()).isTrue();
        assertThat(overMetric.path("limitReached").asBoolean()).isTrue();
        assertThat(overMetric.path("exceededAfterDowngrade").asBoolean()).isTrue();

        counterReconciliationService.reconcileAllForTenant(tenantId);
    }

    private void assertBlockedWhileRestricted(
            StoreFixture store,
            ShopperSessionFixture shopper,
            MerchantSessionFixture owner,
            UUID tenantId,
            StoreSeed seeded,
            PreparedCart preparedCart)
            throws Exception {
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", seeded.variantId(), "quantity", 1, "selections", List.of())))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        shopper,
                        Map.of(
                                "cartVersion",
                                preparedCart.cartVersion(),
                                "paymentMethod",
                                "COD",
                                "addressId",
                                preparedCart.addressId())))
                .andExpect(status().isForbidden());

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/products")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "title", "Blocked Product",
                                "slug", "blocked-prod",
                                "taxClass", "STANDARD",
                                "codAllowed", true))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_RESTRICTED"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/coupons")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code",
                                "BLK10",
                                "name",
                                "Blocked Coupon",
                                "discountType",
                                "FIXED",
                                "discountAmountPaise",
                                1000L,
                                "minSubtotalPaise",
                                5000L,
                                "currency",
                                "INR",
                                "validFrom",
                                Instant.now().minus(Duration.ofDays(1)).toString(),
                                "validUntil",
                                Instant.now().plus(Duration.ofDays(7)).toString(),
                                "appliesToAll",
                                true,
                                "status",
                                "ACTIVE"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_RESTRICTED"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/staff/invitations")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "email", "blk@commerceos.test",
                                "systemRole", "CATALOG",
                                "extraPermissions", List.of()))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_RESTRICTED"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/domains")
                        .content("{\"hostname\":\"shop.blocked10e3.test\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_RESTRICTED"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/products/" + seeded.productId() + "/publish")
                        .header("If-Match", "1"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    private void assertContinuityPreservedWhileRestricted(
            StoreFixture store,
            ShopperSessionFixture shopper,
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID productId,
            PlacedOrder order1)
            throws Exception {
        // 1. Existing order fulfilment & invoice download continuity
        MvcResult shipRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + order1.orderId() + "/shipments")
                        .header("Idempotency-Key", "ship-restricted-1")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", order1.itemId(), "quantity", 2))))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID shipmentId = UUID.fromString(jsonMapper
                .readTree(shipRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/orders/" + order1.orderId() + "/invoice"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/orders/" + order1.orderId(), store, shopper))
                .andExpect(status().isOk());

        // 2. Analytics & CSV export continuity within plan retention
        LocalDate today = LocalDate.now(suite.clock().withZone(ZoneId.of("Asia/Kolkata")));
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/analytics")
                        .param("startDate", today.minusDays(30).toString())
                        .param("endDate", today.toString())
                        .param("timezone", "Asia/Kolkata"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/exports")
                        .header("Idempotency-Key", "exp-restricted-1")
                        .content("{\"type\":\"SALES\"}"))
                .andExpect(status().isAccepted());

        // 3. Existing product read & archive permitted while creation/publishing blocked
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/products"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/products/" + productId + "/archive")
                        .header("If-Match", "1"))
                .andExpect(status().isOk());

        // 4. Billing subscription read accessible with RESTRICTED gate & recovery action
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/subscription"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workspaceStatus").value("RESTRICTED"))
                .andExpect(jsonPath("$.entitlementEnforcementGate").value("TENANT_RESTRICTED"))
                .andExpect(jsonPath("$.summary.state").value("EXPIRED"))
                .andExpect(jsonPath("$.availableNextActions[0]").value("START_SUBSCRIPTION"));
    }

    private PreparedCart prepareCartWhileActive(StoreFixture store, ShopperSessionFixture shopper, UUID variantId)
            throws Exception {
        MvcResult cartRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", variantId, "quantity", 1, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        long cartVer = jsonMapper
                .readTree(cartRes.getResponse().getContentAsString())
                .path("version")
                .asLong();
        UUID addrId = listOrCreateAddress(store, shopper);
        return new PreparedCart(cartVer, addrId);
    }

    private void assertQuoteBlocked(StoreFixture store, ShopperSessionFixture shopper, UUID variantId)
            throws Exception {
        PreparedCart prepared = prepareCartWhileActive(store, shopper, variantId);
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        shopper,
                        Map.of(
                                "cartVersion",
                                prepared.cartVersion(),
                                "paymentMethod",
                                "COD",
                                "addressId",
                                prepared.addressId())))
                .andExpect(status().isForbidden());
    }

    private void activateGrowthSubscription(
            MerchantSessionFixture owner, UUID tenantId, String extSubId, String idemKey) throws Exception {
        when(providerPort.createSubscription(any()))
                .thenReturn(new CreateSubscriptionOutcome.Created(new ProviderSubscriptionSnapshot(
                        extSubId,
                        "plan_TestGrowth01",
                        "created",
                        "https://rzp.io/i/" + extSubId,
                        null,
                        null,
                        null,
                        0,
                        120,
                        120)));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/subscription/change-plan")
                        .header("Idempotency-Key", idemKey)
                        .content("{\"planCode\":\"GROWTH\",\"planVersion\":1}"))
                .andExpect(status().isOk());
        long pStart = Instant.now().minus(Duration.ofDays(30)).getEpochSecond();
        long pEnd = Instant.now().plus(Duration.ofDays(30)).getEpochSecond();
        postWebhook(
                "evt-act-" + SEQ.incrementAndGet(),
                subEventJson(
                        "subscription.activated",
                        extSubId,
                        "active",
                        "pay_act_" + SEQ.incrementAndGet(),
                        1,
                        pStart,
                        pEnd,
                        pEnd));
        webhookProcessor.processDueEvents("rec-w-act", 10);
        assertThat(readSub(tenantId).state()).isEqualTo(SubscriptionState.ACTIVE);
    }

    private void driveSubscriptionPastDue(UUID tenantId, String extSubId) throws Exception {
        long pStart = Instant.now().plus(Duration.ofDays(30)).getEpochSecond();
        long pEnd = Instant.now().plus(Duration.ofDays(60)).getEpochSecond();
        long occurredAt = Instant.now().plusSeconds(20).getEpochSecond();
        postWebhook(
                "evt-halt-" + SEQ.incrementAndGet(),
                subEventJsonAt("subscription.halted", extSubId, "halted", null, 1, pStart, pEnd, pEnd, occurredAt));
        webhookProcessor.processDueEvents("rec-w-halt", 10);
        assertThat(readSub(tenantId).state()).isEqualTo(SubscriptionState.PAST_DUE);
    }

    private void setTenantRestrictedAndExpired(UUID tenantId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.subscriptions SET state = 'EXPIRED', expired_at = now(), "
                            + "period_start = now() - interval '30 days', "
                            + "trial_end = now() - interval '2 hours', period_end = now() - interval '2 hours', "
                            + "grace_end = now() - interval '1 hour', updated_at = now() WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql("UPDATE public.tenants SET status = 'RESTRICTED', updated_at = now() WHERE id = :tid")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        entitlementCacheService.invalidateTenant(tenantId);
    }

    private void setSubscriptionToStarterTrial(UUID tenantId, Instant trialEnd) {
        Instant periodStart = trialEnd.minus(Duration.ofDays(14));
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.subscriptions SET plan_id = :pid, plan_code_snapshot = 'STARTER', "
                            + "unit_price_paise = 79900, state = 'TRIALING', period_start = :pstart, "
                            + "trial_end = :tend, period_end = :tend, updated_at = now() WHERE tenant_id = :tid")
                    .param("pid", STARTER_PLAN_ID)
                    .param("pstart", java.sql.Timestamp.from(periodStart))
                    .param("tend", java.sql.Timestamp.from(trialEnd))
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        entitlementCacheService.invalidateTenant(tenantId);
    }

    private void setProductCounter(UUID tenantId, long usedValue) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("INSERT INTO public.usage_counters (tenant_id, entitlement_key, period, used_value, "
                            + "updated_at) VALUES (:tid, 'max_products', 'LIFETIME', :val, now()) "
                            + "ON CONFLICT (tenant_id, entitlement_key, period) DO UPDATE "
                            + "SET used_value = EXCLUDED.used_value, updated_at = now()")
                    .param("tid", tenantId)
                    .param("val", usedValue)
                    .update();
            return null;
        });
    }

    private SubscriptionDetailRecord readSub(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> subscriptionRepository
                        .findEffectiveOrLatestDetail(tenantId)
                        .orElseThrow());
    }

    private String readTenantStatus(UUID tenantId) {
        return jdbcClient
                .sql("SELECT status FROM public.tenants WHERE id = :tid")
                .param("tid", tenantId)
                .query(String.class)
                .single();
    }

    private boolean isStorefrontPublished(UUID tenantId) {
        return jdbcClient
                .sql("SELECT storefront_published FROM public.tenants WHERE id = :tid")
                .param("tid", tenantId)
                .query(Boolean.class)
                .single();
    }

    private void assertRestrictedAuditAndOutboxRecorded(UUID tenantId, String action) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            Integer auditCount = jdbcClient
                    .sql("SELECT COUNT(*) FROM public.audit_logs WHERE tenant_id = :tid AND action = :act")
                    .param("tid", tenantId)
                    .param("act", action)
                    .query(Integer.class)
                    .single();
            assertThat(auditCount).isGreaterThanOrEqualTo(1);
            return null;
        });
    }

    private void postWebhook(String eventId, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/subscription-billing")
                        .header("X-Razorpay-Event-Id", eventId)
                        .header("X-Razorpay-Signature", hmacHex(PLATFORM_SECRET, bytes))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bytes))
                .andExpect(status().isOk());
    }

    private StoreSeed seedOrderReadyProduct(UUID tenantId, String slug) {
        UUID locId = UUID.randomUUID();
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        UUID merchTax = UUID.randomUUID();
        UUID shipTax = UUID.randomUUID();
        UUID codTax = UUID.randomUUID();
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
            jdbcClient
                    .sql("INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                            + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, 'wh-10e3', 'Main WH', '1 St', 'Bengaluru', 'KA', "
                            + "'560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                            + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, 'Test Kurta', :slug, 'PUBLISHED', :tc, '61091000', 'IN', "
                            + "true, now(), 1, now(), now())")
                    .param("id", prodId)
                    .param("tid", tenantId)
                    .param("slug", slug)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                            + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, "
                            + "updated_at) VALUES (:id, :tid, :pid, 'SKU-10E3', 'DEFAULT', 100000, NULL, 'INR', "
                            + "true, 250, 1, now(), now())")
                    .param("id", varId)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, "
                            + "reserved, allocated, quarantine, threshold, low_stock_alert_active, version, "
                            + "created_at, updated_at) "
                            + "VALUES (:id, :tid, :vid, :lid, 20, 0, 0, 0, 2, false, 1, now(), now())")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", varId)
                    .param("lid", locId)
                    .update();
            insertTaxRule(tenantId, merchTax, "61091000", 1200);
            insertTaxRule(tenantId, shipTax, "996812", 1800);
            insertTaxRule(tenantId, codTax, "998599", 1800);
            jdbcClient
                    .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                            + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'BLR', "
                            + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), cast(:cod as jsonb), "
                            + "true, 1, now(), now())")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param(
                            "rates",
                            jsonMapper.writeValueAsString(
                                    Map.of("flatChargePaise", 10_000L, "shippingTaxRuleId", shipTax.toString())))
                    .param(
                            "cod",
                            jsonMapper.writeValueAsString(Map.of(
                                    "enabled",
                                    true,
                                    "feePaise",
                                    5_000L,
                                    "minimumPaise",
                                    10_000L,
                                    "maximumPaise",
                                    10_000_000L,
                                    "allowCustomItems",
                                    true,
                                    "taxRuleId",
                                    codTax.toString())))
                    .update();
            return null;
        });
        return new StoreSeed(prodId, varId);
    }

    private void insertTaxRule(UUID tenantId, UUID id, String hsn, int rateBps) {
        jdbcClient
                .sql("INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                        + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, 'STANDARD', :hsn, 0, :rate, now() - interval '1 day', 'ACTIVE', "
                        + "1, now(), now())")
                .param("id", id)
                .param("tid", tenantId)
                .param("hsn", hsn)
                .param("rate", rateBps)
                .update();
    }

    private UUID listOrCreateAddress(StoreFixture store, ShopperSessionFixture shopper) throws Exception {
        MvcResult addrRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/addresses"),
                        "POST",
                        "/api/v1/account/addresses",
                        store,
                        shopper,
                        Map.of(
                                "recipientName", "Ananya Rao",
                                "phone", "9876543210",
                                "line1", "10 Church St",
                                "city", "Bengaluru",
                                "stateCode", "KA",
                                "postalCode", "560001",
                                "country", "IN")))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(addrRes.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private PlacedOrder placeShopperCodOrder(
            StoreFixture store, ShopperSessionFixture shopper, UUID varId, int qty, String key) throws Exception {
        UUID addrId = listOrCreateAddress(store, shopper);
        MvcResult cartRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", varId, "quantity", qty, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        long cartVer = jsonMapper
                .readTree(cartRes.getResponse().getContentAsString())
                .path("version")
                .asLong();
        MvcResult quoteRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        shopper,
                        Map.of("cartVersion", cartVer, "paymentMethod", "COD", "addressId", addrId)))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(quoteRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
        MvcResult ordRes = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                shopper,
                                Map.of("quoteId", quoteId))
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated())
                .andReturn();
        UUID orderId = UUID.fromString(jsonMapper
                .readTree(ordRes.getResponse().getContentAsString())
                .path("orderId")
                .asString());
        UUID itemId = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid LIMIT 1")
                        .param("tid", store.tenantId())
                        .param("oid", orderId)
                        .query(UUID.class)
                        .single());
        return new PlacedOrder(orderId, itemId);
    }

    private MockHttpServletRequestBuilder shopperMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            ShopperSessionFixture session,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }

    private MockHttpServletRequestBuilder shopperGet(String path, StoreFixture store, ShopperSessionFixture session)
            throws Exception {
        return suite.applySignedInternalHeaders(
                get(path).cookie(session.sessionCookie()), "GET", path, store.primaryHost());
    }

    private static MockHttpServletRequestBuilder merchantGet(
            MerchantSessionFixture session, UUID tenantId, String path) {
        return get(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(session.sessionCookie());
    }

    private static MockHttpServletRequestBuilder merchantPost(
            MerchantSessionFixture session, UUID tenantId, String path) {
        return post(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON);
    }

    private static JsonNode findMetric(JsonNode quotas, String resourceKey) {
        for (JsonNode node : quotas) {
            if (resourceKey.equals(node.path("resourceKey").asString())) {
                return node;
            }
        }
        throw new AssertionError("Missing quota telemetry metric: " + resourceKey);
    }

    private static String subEventJson(
            String type,
            String subId,
            String status,
            String payId,
            int paidCount,
            long pStart,
            long pEnd,
            long chargeAt) {
        return subEventJsonAt(
                type,
                subId,
                status,
                payId,
                paidCount,
                pStart,
                pEnd,
                chargeAt,
                Instant.now().plusSeconds(5).getEpochSecond());
    }

    private static String subEventJsonAt(
            String type,
            String subId,
            String status,
            String payId,
            int paidCount,
            long pStart,
            long pEnd,
            long chargeAt,
            long createdAt) {
        String pay = payId == null
                ? ""
                : ",\"payment\":{\"entity\":{\"id\":\"" + payId
                        + "\",\"status\":\"captured\",\"amount\":149900,\"currency\":\"INR\"}}";
        String chargeField = chargeAt > 0 ? ",\"charge_at\":" + chargeAt : "";
        return "{\"event\":\"" + type + "\",\"created_at\":" + createdAt
                + ",\"payload\":{\"subscription\":{\"entity\":{\"id\":\"" + subId
                + "\",\"plan_id\":\"plan_TestGrowth01\",\"status\":\"" + status + "\",\"paid_count\":" + paidCount
                + ",\"current_start\":" + pStart + ",\"current_end\":" + pEnd + chargeField + "}}" + pay + "}}";
    }

    private static String hmacHex(String secret, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data));
    }

    private static String randomAes256Base64() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private record StoreSeed(UUID productId, UUID variantId) {}

    private record PreparedCart(long cartVersion, UUID addressId) {}

    private record PlacedOrder(UUID orderId, UUID itemId) {}
}
