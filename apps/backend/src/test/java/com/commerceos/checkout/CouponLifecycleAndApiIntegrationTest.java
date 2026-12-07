package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CouponCounterReconciliationService;
import com.commerceos.checkout.application.CouponCounterReconciliationService.CouponReconciliationReport;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
import com.commerceos.checkout.application.CouponDtos.PromotionRuleDto;
import com.commerceos.checkout.application.CouponEvaluator;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationCommand;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationResult;
import com.commerceos.checkout.application.CouponReservationPort;
import com.commerceos.checkout.application.CouponReservationPort.CouponReservationResult;
import com.commerceos.checkout.application.CouponReservationPort.RedeemCouponCommand;
import com.commerceos.checkout.application.CouponReservationPort.ReleaseCouponCommand;
import com.commerceos.checkout.application.CouponReservationPort.ReserveCouponCommand;
import com.commerceos.checkout.application.CouponService;
import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.application.PricingModels.PricingDiscountInput;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponRedemptionState;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PromotionRuleType;
import com.commerceos.checkout.internal.config.CheckoutProperties;
import com.commerceos.checkout.internal.ratelimit.RedisCouponProbeRateLimiter;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveStockCommand;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.PlatformSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.SystemRole;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Phase 5B integration suite verifying Golden Lifecycle Scenarios A-J, Merchant REST
 * CRUD + ETag + pagination + RBAC + audit logs, cross-tenant/customer isolation, DPDP privacy
 * export/anonymization, reconciliation drift detection, index plans, and probe rate limiting.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CouponLifecycleAndApiIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_2wN9pK4m";
    private static final String MIGRATION_PW = "TestMigPw_8qR1xV5c";
    private static final String RUNTIME_PW = "TestAppPw_3bT5yH7z";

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
        registry.add("commerceos.auth.mfa-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.auth.csrf-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.tenancy.internal-control-token", IsolationTestSupport::randomSecretBase64);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private CouponService couponService;

    @Autowired
    private CouponEvaluator couponEvaluator;

    @Autowired
    private CouponReservationPort couponReservationPort;

    @Autowired
    private InventoryReservationPort inventoryReservationPort;

    @Autowired
    private CouponCounterReconciliationService reconciliationService;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private RedisCouponProbeRateLimiter probeRateLimiter;

    @Autowired
    private CheckoutProperties checkoutProperties;

    @BeforeEach
    void resetState() throws Exception {
        Instant now = IsolationTestSupport.currentTestSecond();
        suite.resetTransientHarnessState(now);
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void goldenLifecycleScenariosAThroughJEvaluationReservationRedemptionReleaseAndSnapshotImmutability()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("life.buyer@commerceos.test");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor ownerActor = merchantActor(s.kitroomOwner().userId());
        Instant now = IsolationTestSupport.currentTestSecond();

        UUID locId = seedStockLocation(kit.tenantId(), "KA");
        UUID colKit = seedPublishedCollection(kit.tenantId(), "Kits", "kits");
        UUID prodEligible =
                seedProduct(kit.tenantId(), "kit-jersey", "PUBLISHED", ProductTaxClass.STANDARD, "61091000");
        UUID prodOther = seedProduct(kit.tenantId(), "kit-scarf", "PUBLISHED", ProductTaxClass.STANDARD, "61171000");
        linkProductCollection(kit.tenantId(), colKit, prodEligible);
        UUID varEligible = seedVariant(kit.tenantId(), prodEligible, "SKU-E1", 100_000L);
        UUID varOther = seedVariant(kit.tenantId(), prodOther, "SKU-O1", 80_000L);
        seedInventoryItem(kit.tenantId(), varEligible, locId, 20);
        seedInventoryItem(kit.tenantId(), varOther, locId, 20);
        UUID customer1 =
                findCustomerIdByShopper(kit.tenantId(), s.kitroomShopper().userId());
        ShopperSessionFixture secondShopper =
                suite.registerAndVerifyShopper(kit, "life.second@commerceos.test", "Second!2026A", "Second Buyer");
        UUID customer2 = findCustomerIdByShopper(kit.tenantId(), secondShopper.userId());

        // Scenario G & H: Scoped percentage coupon + multi-coupon guard + read-only non-consumption
        var scopedCoupon = couponService.createCoupon(
                ownerActor,
                kit.tenantId(),
                new CreateCouponRequest(
                        "JERSEY20",
                        "20% Off Kits",
                        null,
                        CouponDiscountType.PERCENTAGE,
                        null,
                        2000,
                        30_000L,
                        null,
                        "INR",
                        now.minus(1, ChronoUnit.HOURS),
                        now.plus(7, ChronoUnit.DAYS),
                        2,
                        1,
                        false,
                        true,
                        CouponStatus.ACTIVE,
                        List.of(new PromotionRuleDto(PromotionRuleType.INCLUDE_COLLECTION, null, colKit))));

        PricingCommand multiCart = buildPricingCommand(
                kit.tenantId(),
                customer1,
                now,
                List.of(
                        new PricingLineCommand("l1", prodEligible, varEligible, 1, List.of()),
                        new PricingLineCommand("l2", prodOther, varOther, 1, List.of())));
        assertThatThrownBy(() -> couponEvaluator.evaluateSingleCodeSelection(
                        List.of("JERSEY20", "OTHER10"),
                        new CouponEvaluationCommand(kit.tenantId(), "JERSEY20", customer1, multiCart, now, null)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);

        CouponEvaluationResult eval = couponEvaluator.evaluateSingleCodeSelection(
                List.of("jersey20"),
                new CouponEvaluationCommand(kit.tenantId(), "jersey20", customer1, multiCart, now, null));
        assertThat(eval.normalizedCode()).isEqualTo("JERSEY20");
        assertThat(eval.eligibleBasis().amountMinor()).isEqualTo(100_000L);
        assertThat(eval.discountAmount().amountMinor()).isEqualTo(20_000L);
        assertThat(eval.eligibleLineIds()).containsExactly("l1");
        assertThat(eval.excludedLineIds()).containsExactly("l2");
        assertThat(eval.globalRemainingCapacity()).isEqualTo(2);
        assertThat(eval.customerRemainingCapacity()).isEqualTo(1);
        assertThat(eval.pricingResult().totalOrderDiscount().amountMinor()).isEqualTo(20_000L);
        // Evaluation never consumes capacity
        assertThat(couponService
                        .getCoupon(ownerActor, kit.tenantId(), scopedCoupon.id())
                        .usageSummary()
                        .reservedCount())
                .isZero();

        // Scenario A, C, D: Reserve -> idempotent replay -> conflict -> redeem -> idempotent redeem
        UUID order1 = suite.createStubOrder(kit.tenantId());
        CouponReservationResult r1 = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "op-life-1",
                "jersey20",
                customer1,
                order1,
                10,
                multiCart,
                ActorType.SHOPPER,
                customer1.toString(),
                "checkout-hold"));
        assertThat(r1.state()).isEqualTo(CouponRedemptionState.RESERVED);
        assertThat(r1.idempotentReplay()).isFalse();
        assertThat(r1.discountAmount().amountMinor()).isEqualTo(20_000L);

        assertReplayConflictPerCustomerCapAndRedeem(kit.tenantId(), customer1, customer2, order1, multiCart, r1);
        assertReleaseReuseSaturationAndSnapshotImmutability(
                s, kit, scopedCoupon.id(), scopedCoupon.version(), prodEligible, varEligible, customer2, r1, now);
    }

    private void assertReplayConflictPerCustomerCapAndRedeem(
            UUID tenantId,
            UUID customer1,
            UUID customer2,
            UUID order1,
            PricingCommand multiCart,
            CouponReservationResult r1) {
        CouponReservationResult r1Replay = couponReservationPort.reserve(new ReserveCouponCommand(
                tenantId,
                "op-life-1",
                "JERSEY20",
                customer1,
                order1,
                10,
                multiCart,
                ActorType.SHOPPER,
                customer1.toString(),
                "retry"));
        assertThat(r1Replay.reservationId()).isEqualTo(r1.reservationId());
        assertThat(r1Replay.idempotentReplay()).isTrue();

        assertThatThrownBy(() -> couponReservationPort.reserve(new ReserveCouponCommand(
                        tenantId,
                        "op-life-1",
                        "JERSEY20",
                        customer2,
                        order1,
                        10,
                        multiCart,
                        ActorType.SHOPPER,
                        customer2.toString(),
                        "cross-customer-replay")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.NOT_FOUND);

        assertThatThrownBy(() -> couponReservationPort.reserve(new ReserveCouponCommand(
                        tenantId,
                        "op-life-1",
                        "JERSEY20",
                        customer1,
                        UUID.randomUUID(),
                        10,
                        multiCart,
                        ActorType.SHOPPER,
                        customer1.toString(),
                        "conflict")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);

        // Per-customer cap = 1 prevents second concurrent reservation by customer1
        assertThatThrownBy(() -> couponReservationPort.reserve(new ReserveCouponCommand(
                        tenantId,
                        "op-life-1b",
                        "JERSEY20",
                        customer1,
                        UUID.randomUUID(),
                        null,
                        multiCart,
                        ActorType.SHOPPER,
                        customer1.toString(),
                        "second-try")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_CAP_REACHED);

        CouponReservationResult redeemed1 = couponReservationPort.redeem(
                new RedeemCouponCommand(tenantId, r1.reservationId(), order1, ActorType.SYSTEM, "pay-1", "captured"));
        assertThat(redeemed1.state()).isEqualTo(CouponRedemptionState.REDEEMED);
        assertThat(redeemed1.idempotentReplay()).isFalse();
        assertThat(couponReservationPort
                        .redeem(new RedeemCouponCommand(
                                tenantId, r1.reservationId(), order1, ActorType.SYSTEM, "pay-1", "retry"))
                        .idempotentReplay())
                .isTrue();

        assertThatThrownBy(() -> couponReservationPort.release(
                        new ReleaseCouponCommand(tenantId, r1.reservationId(), ActorType.SYSTEM, "sys", "too-late")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);
    }

    private void assertReleaseReuseSaturationAndSnapshotImmutability(
            DualTenantScenario s,
            StoreFixture kit,
            UUID couponId,
            long couponVersion,
            UUID prodEligible,
            UUID varEligible,
            UUID customer2,
            CouponReservationResult r1,
            Instant now)
            throws Exception {
        // Scenario B & E: Customer 2 reserves slot #2, releases -> frees global slot #2 -> customer 3 reserves!
        PricingCommand c2Cart = buildPricingCommand(
                kit.tenantId(),
                customer2,
                now,
                List.of(new PricingLineCommand("l1", prodEligible, varEligible, 1, List.of())));
        CouponReservationResult r2 = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "op-life-2",
                "JERSEY20",
                customer2,
                null,
                null,
                c2Cart,
                ActorType.SHOPPER,
                customer2.toString(),
                "hold-2"));
        CouponReservationResult released2 = couponReservationPort.release(new ReleaseCouponCommand(
                kit.tenantId(), r2.reservationId(), ActorType.SHOPPER, customer2.toString(), "abandoned"));
        assertThat(released2.state()).isEqualTo(CouponRedemptionState.RELEASED);
        assertThat(released2.releaseReason()).isEqualTo("abandoned");
        assertThat(couponReservationPort
                        .release(new ReleaseCouponCommand(
                                kit.tenantId(),
                                r2.reservationId(),
                                ActorType.SHOPPER,
                                customer2.toString(),
                                "abandoned"))
                        .idempotentReplay())
                .isTrue();
        assertThatThrownBy(() -> couponReservationPort.redeem(new RedeemCouponCommand(
                        kit.tenantId(), r2.reservationId(), UUID.randomUUID(), ActorType.SYSTEM, "pay", "released")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);

        ShopperSessionFixture thirdShopper =
                suite.registerAndVerifyShopper(kit, "life.third@commerceos.test", "Third!2026B", "Third Buyer");
        UUID customer3 = findCustomerIdByShopper(kit.tenantId(), thirdShopper.userId());
        PricingCommand c3Cart = buildPricingCommand(
                kit.tenantId(),
                customer3,
                now,
                List.of(new PricingLineCommand("l1", prodEligible, varEligible, 1, List.of())));
        couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "op-life-3",
                "JERSEY20",
                customer3,
                null,
                null,
                c3Cart,
                ActorType.SHOPPER,
                customer3.toString(),
                "slot-2-reused"));

        // Global cap = 2 now saturated (1 redeemed + 1 reserved)
        ShopperSessionFixture fourthShopper =
                suite.registerAndVerifyShopper(kit, "life.fourth@commerceos.test", "Fourth!2026C", "Fourth Buyer");
        UUID customer4 = findCustomerIdByShopper(kit.tenantId(), fourthShopper.userId());
        PricingCommand c4Cart = buildPricingCommand(
                kit.tenantId(),
                customer4,
                now,
                List.of(new PricingLineCommand("l1", prodEligible, varEligible, 1, List.of())));
        assertThatThrownBy(() -> couponReservationPort.reserve(new ReserveCouponCommand(
                        kit.tenantId(),
                        "op-life-4",
                        "JERSEY20",
                        customer4,
                        null,
                        null,
                        c4Cart,
                        ActorType.SHOPPER,
                        customer4.toString(),
                        "over-cap")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_CAP_REACHED);

        // Scenario J: Renaming an ACTIVE coupon code is rejected; rate updates bump version while keeping snapshots
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + couponId,
                        kit.tenantId(),
                        s.kitroomOwner(),
                        "\"" + couponVersion + "\"",
                        Map.of("code", "JERSEYNEW")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + couponId,
                        kit.tenantId(),
                        s.kitroomOwner(),
                        "\"" + couponVersion + "\"",
                        Map.of("name", "10% Off Kits", "discountRateBps", 1000)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.discountRateBps").value(1000));

        CouponReservationResult snapshotCheck = couponReservationPort
                .findById(kit.tenantId(), r1.reservationId())
                .orElseThrow();
        assertThat(snapshotCheck.normalizedCode()).isEqualTo("JERSEY20");
        assertThat(snapshotCheck.couponVersion()).isEqualTo(1L);
        assertThat(snapshotCheck.discountAmount().amountMinor()).isEqualTo(20_000L);
    }

    @Test
    void merchantApiCrudEtagPaginationRbacValidationAndAuditLogs() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("api.buyer@commerceos.test");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();
        MerchantSessionFixture owner = s.kitroomOwner();
        Instant now = IsolationTestSupport.currentTestSecond();

        UUID kitProd = seedProduct(kit.tenantId(), "api-jersey", "PUBLISHED", ProductTaxClass.STANDARD, "61091000");
        UUID loomProd = seedProduct(loom.tenantId(), "loom-scarf", "PUBLISHED", ProductTaxClass.STANDARD, "61171000");

        // Validation failures: missing include rule when appliesToAll=false, cross-tenant product.
        // product
        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/coupons",
                        kit.tenantId(),
                        owner,
                        Map.of(
                                "code", "FREE10",
                                "name", "Free Ship",
                                "discountType", "FREE_SHIPPING",
                                "validFrom", now.toString())))
                .andExpect(status().isCreated());

        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/coupons",
                        kit.tenantId(),
                        owner,
                        Map.of(
                                "code",
                                "CROSS10",
                                "name",
                                "Cross Tenant",
                                "discountType",
                                "FIXED",
                                "discountAmountPaise",
                                5000,
                                "validFrom",
                                now.toString(),
                                "appliesToAll",
                                false,
                                "rules",
                                List.of(Map.of("ruleType", "INCLUDE_PRODUCT", "productId", loomProd.toString())))))
                .andExpect(status().isUnprocessableContent());

        // Create 3 coupons -> duplicate code -> archive -> recreate archived code
        String id1 = createCouponViaApi(kit.tenantId(), owner, "SAVE10", "Save Ten", 10_000L, now, "ACTIVE");
        createCouponViaApi(kit.tenantId(), owner, "SAVE20", "Save Twenty", 20_000L, now.plusSeconds(1), "DRAFT");
        createCouponViaApi(kit.tenantId(), owner, "FEST15", "Fest Fifteen", 15_000L, now.plusSeconds(2), "ACTIVE");

        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/coupons",
                        kit.tenantId(),
                        owner,
                        Map.of(
                                "code", " save10 ",
                                "name", "Dup",
                                "discountType", "FIXED",
                                "discountAmountPaise", 5000,
                                "validFrom", now.toString())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        // If-Match preconditions + archive + recreate same code
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + id1, kit.tenantId(), owner, null, Map.of("name", "No ETag")))
                .andExpect(status().isPreconditionFailed());
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + id1,
                        kit.tenantId(),
                        owner,
                        "\"99\"",
                        Map.of("name", "Wrong ETag")))
                .andExpect(status().isPreconditionFailed());

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + id1,
                        kit.tenantId(),
                        owner,
                        "\"1\"",
                        Map.of(
                                "appliesToAll",
                                false,
                                "rules",
                                List.of(Map.of("ruleType", "INCLUDE_PRODUCT", "productId", kitProd.toString())))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""));

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + id1,
                        kit.tenantId(),
                        owner,
                        "\"2\"",
                        Map.of("status", "ARCHIVED")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ARCHIVED"));

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + id1, kit.tenantId(), owner, "\"3\"", Map.of("status", "ACTIVE")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        // Recreate SAVE10 now that previous is ARCHIVED + add SAVE30 ACTIVE -> pagination sees 2 ACTIVE SAVE* items
        createCouponViaApi(kit.tenantId(), owner, "SAVE10", "Save Ten Reborn", 12_000L, now.plusSeconds(3), "ACTIVE");
        createCouponViaApi(kit.tenantId(), owner, "SAVE30", "Save Thirty", 30_000L, now.plusSeconds(4), "ACTIVE");

        // Pagination + query filters
        MvcResult page1 = suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/coupons?status=ACTIVE&q=save&limit=1", kit.tenantId(), owner))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        String cursor = jsonMapper
                .readTree(page1.getResponse().getContentAsString())
                .path("nextCursor")
                .asString();
        suite.mockMvc()
                .perform(merchantGet(
                        "/api/v1/merchant/coupons?status=ACTIVE&q=save&limit=1&cursor=" + cursor,
                        kit.tenantId(),
                        owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false));

        // RBAC matrix: MANAGER allowed; FINANCE, CATALOG, FULFILMENT, SUPPORT, SHOPPER, PLATFORM, cross-tenant denied
        verifyCouponRbacMatrix(s, kit, owner, id1, now);

        Integer couponAudits = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT count(*)::int FROM public.audit_logs WHERE action LIKE 'COUPON_%'")
                        .query(Integer.class)
                        .single());
        assertThat(couponAudits).isGreaterThanOrEqualTo(6);
    }

    @Test
    void crossTenantIsolationPrivacyExportAnonymizationReconciliationDriftAndExplainPlans() throws Exception {
        String email = "privacy.coupon@commerceos.test";
        DualTenantScenario s = suite.provisionDualTenantScenario(email);
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();
        Instant now = IsolationTestSupport.currentTestSecond();

        UUID locId = seedStockLocation(kit.tenantId(), "KA");
        UUID prodId = seedProduct(kit.tenantId(), "dpdp-jersey", "PUBLISHED", ProductTaxClass.STANDARD, "61091000");
        UUID varId = seedVariant(kit.tenantId(), prodId, "SKU-DPDP1", 100_000L);
        seedInventoryItem(kit.tenantId(), varId, locId, 10);
        UUID customerId =
                findCustomerIdByShopper(kit.tenantId(), s.kitroomShopper().userId());

        String couponId = createCouponViaApi(
                kit.tenantId(), s.kitroomOwner(), "DPDP10", "Privacy Coupon", 10_000L, now.minusSeconds(60), "ACTIVE");
        PricingCommand cmd = buildPricingCommand(
                kit.tenantId(), customerId, now, List.of(new PricingLineCommand("l1", prodId, varId, 1, List.of())));
        CouponReservationResult res = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "op-dpdp-1",
                "DPDP10",
                customerId,
                suite.createStubOrder(kit.tenantId()),
                null,
                cmd,
                ActorType.SHOPPER,
                customerId.toString(),
                "dpdp"));
        couponReservationPort.redeem(new RedeemCouponCommand(
                kit.tenantId(), res.reservationId(), res.orderId(), ActorType.SYSTEM, "pay", "done"));

        // Cross-tenant service calls under Loomcraft fail cleanly
        assertThat(couponReservationPort.findById(loom.tenantId(), res.reservationId()))
                .isEmpty();
        assertThatThrownBy(() -> couponEvaluator.evaluate(new CouponEvaluationCommand(
                        loom.tenantId(),
                        "DPDP10",
                        null,
                        buildPricingCommand(loom.tenantId(), null, now, cmd.lines()),
                        now,
                        null)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);
        assertThatThrownBy(() -> reconciliationService.reconcileCoupon(loom.tenantId(), UUID.fromString(couponId)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.NOT_FOUND);

        // Counter reconciliation healthy before drift; detects simulated counter drift after manipulation
        CouponReconciliationReport healthy =
                reconciliationService.reconcileCoupon(kit.tenantId(), UUID.fromString(couponId));
        assertThat(healthy.healthy()).isTrue();
        assertThat(healthy.discrepancies()).isEmpty();

        // PostgreSQL EXPLAIN index usability checks on lookup & partial expiry index
        assertIndexPlanUsable(
                kit.tenantId(),
                "uk_coupons_tenant_active_code|idx_coupons_tenant_lookup",
                "EXPLAIN SELECT id FROM public.coupons WHERE tenant_id = ? AND normalized_code = 'DPDP10' AND status = 'ACTIVE'",
                kit.tenantId());
        assertIndexPlanUsable(
                kit.tenantId(),
                "idx_coupon_redemptions_expiry",
                "EXPLAIN SELECT id FROM public.coupon_redemptions WHERE tenant_id = ? AND state = 'RESERVED' AND expires_at <= now() ORDER BY expires_at ASC, id ASC LIMIT 25",
                kit.tenantId());

        // DPDP EXPORT + DELETE anonymizes coupon_redemptions without deleting redeemed counters
        MvcResult exportCreate = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        s.kitroomShopper(),
                        Map.of("type", "EXPORT", "operationKey", "op-cpn-export")))
                .andExpect(status().isCreated())
                .andReturn();
        String exportId = jsonMapper
                .readTree(exportCreate.getResponse().getContentAsString())
                .path("id")
                .asString();
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/account/privacy-requests/" + exportId + "/export")
                                .header("Origin", kit.storefrontOrigin())
                                .cookie(s.kitroomShopper().sessionCookie()),
                        "GET",
                        "/api/v1/account/privacy-requests/" + exportId + "/export",
                        kit.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.coveredModules[4]").value("coupon_redemptions"))
                .andExpect(jsonPath("$.additionalModuleData.coupon_redemptions[0].couponCode")
                        .value("DPDP10"))
                .andExpect(jsonPath("$.additionalModuleData.coupon_redemptions[0].discountAmountPaise")
                        .value(10_000));

        MvcResult delCreate = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        s.kitroomShopper(),
                        Map.of("type", "DELETE", "operationKey", "op-cpn-del")))
                .andExpect(status().isCreated())
                .andReturn();
        String delId = jsonMapper
                .readTree(delCreate.getResponse().getContentAsString())
                .path("id")
                .asString();
        privacyRequestService.processForMerchant(
                merchantActor(s.kitroomOwner().userId()),
                kit.tenantId(),
                UUID.fromString(delId),
                new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erasure"));

        Map<String, Object> anonymizedRow = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT customer_id, anonymized_at FROM public.coupon_redemptions WHERE id = :id")
                        .param("id", res.reservationId())
                        .query((rs, rowNum) -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("customerId", rs.getObject("customer_id"));
                            m.put("anonymizedAt", rs.getTimestamp("anonymized_at"));
                            return m;
                        })
                        .single());
        assertThat(anonymizedRow.get("customerId")).isNull();
        assertThat(anonymizedRow.get("anonymizedAt")).isNotNull();

        // Redeemed counter retained intact & reconciliation still healthy post-anonymization
        CouponReconciliationReport afterErase =
                reconciliationService.reconcileCoupon(kit.tenantId(), UUID.fromString(couponId));
        assertThat(afterErase.healthy()).isTrue();

        // Inject counter drift directly via trusted tenant tx -> reconciliation detects mismatch without mutating
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.coupon_counters SET redeemed_count = redeemed_count + 5 WHERE coupon_id = :cid AND counter_scope = 'GLOBAL'")
                    .param("cid", UUID.fromString(couponId))
                    .update();
            return null;
        });
        CouponReconciliationReport drifted =
                reconciliationService.reconcileCoupon(kit.tenantId(), UUID.fromString(couponId));
        assertThat(drifted.healthy()).isFalse();
        assertThat(drifted.discrepancies()).isNotEmpty();
    }

    @Test
    void probeRateLimiterThrottlesSpoofedXffDoesNotBypassAndRedisOutageFailsClosed() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        int limit = checkoutProperties.couponProbeRateLimit().maxRequestsPerActor();

        MockHttpServletRequest spoofAttempt = new MockHttpServletRequest();
        spoofAttempt.setRemoteAddr("198.51.100.10");
        spoofAttempt.addHeader("X-Forwarded-For", "203.0.113.1");
        for (int i = 0; i < limit; i++) {
            spoofAttempt.removeHeader("X-Forwarded-For");
            spoofAttempt.addHeader("X-Forwarded-For", "203.0.113." + (i + 2));
            probeRateLimiter.checkProbeLimit(tenantA, null, spoofAttempt);
        }

        // Next call even with rotated spoofed XFF hits SAME remoteAddr bucket -> 429 with Retry-After >= 1
        assertThatThrownBy(() -> probeRateLimiter.checkProbeLimit(tenantA, null, spoofAttempt))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> {
                    CommerceOsException cex = (CommerceOsException) ex;
                    assertThat(cex.errorCode()).isEqualTo(ApiErrorCode.RATE_LIMIT_EXCEEDED);
                    assertThat(cex.retryAfterSeconds()).isPositive();
                });

        // Different tenant has independent rate-limit bucket
        probeRateLimiter.checkProbeLimit(tenantB, null, spoofAttempt);

        // Simulated Redis outage under FAIL_CLOSED rejects probes safely rather than opening bypass
        StringRedisTemplate failingRedis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                throw new QueryTimeoutException("Simulated Redis outage");
            }
        };
        CheckoutProperties failClosedProps = new CheckoutProperties(
                null,
                checkoutProperties.couponExpiry(),
                new CheckoutProperties.CouponProbeRateLimitProperties(
                        Duration.ofMinutes(5), 5, OutagePolicy.FAIL_CLOSED));
        RedisCouponProbeRateLimiter failClosedLimiter =
                new RedisCouponProbeRateLimiter(failingRedis, failClosedProps, false, List.of(), null);

        assertThatThrownBy(() -> failClosedLimiter.checkProbeLimit(tenantA, "actor-1", spoofAttempt))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE);
    }

    private void verifyCouponRbacMatrix(
            DualTenantScenario s, StoreFixture kit, MerchantSessionFixture owner, String couponId, Instant now)
            throws Exception {
        suite.clearRedisRateLimitKeys();
        String mgrEmail = "mgr.cpn@commerceos.test";
        MerchantSessionFixture manager =
                suite.enrollMfa(suite.registerAndVerifyMerchant(mgrEmail, "MgrCpn!2026X", "Manager Staff"));
        suite.inviteAndAccept(owner, kit.tenantId(), mgrEmail, SystemRole.MANAGER, List.of(), manager);
        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/coupons", kit.tenantId(), manager))
                .andExpect(status().isOk());

        for (SystemRole denied : List.of(SystemRole.FINANCE, SystemRole.CATALOG, SystemRole.FULFILMENT)) {
            suite.clearRedisRateLimitKeys();
            String email = denied.name().toLowerCase() + ".cpn@commerceos.test";
            MerchantSessionFixture staff =
                    suite.enrollMfa(suite.registerAndVerifyMerchant(email, "StaffCpn!2026X", denied + " Staff"));
            suite.inviteAndAccept(owner, kit.tenantId(), email, denied, List.of(), staff);
            suite.mockMvc()
                    .perform(merchantGet("/api/v1/merchant/coupons", kit.tenantId(), staff))
                    .andExpect(status().isForbidden());
            suite.mockMvc()
                    .perform(merchantPost(
                            "/api/v1/merchant/coupons",
                            kit.tenantId(),
                            staff,
                            Map.of(
                                    "code",
                                    "DENY10",
                                    "name",
                                    "Deny",
                                    "discountType",
                                    "FIXED",
                                    "discountAmountPaise",
                                    1000,
                                    "validFrom",
                                    now.toString())))
                    .andExpect(status().isForbidden());
        }

        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/coupons", kit.tenantId(), s.kitroomSupport()))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/coupons", kit.tenantId(), s.loomcraftOwner()))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(get("/api/v1/merchant/coupons/" + couponId)
                        .header("Origin", kit.storefrontOrigin())
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(s.kitroomShopper().sessionCookie()))
                .andExpect(status().isForbidden());
        PlatformSessionFixture plat = s.platformRequester();
        suite.mockMvc()
                .perform(get("/api/v1/merchant/coupons/" + couponId)
                        .header("Origin", TenantIsolationSuite.PLATFORM_ORIGIN)
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(plat.sessionCookie()))
                .andExpect(status().isForbidden());
    }

    private void assertIndexPlanUsable(UUID tenantId, String expectedRegex, String explainSql, UUID param) {
        String plan = suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient.sql("SET LOCAL enable_seqscan = off").update();
            List<String> lines =
                    jdbcClient.sql(explainSql).param(param).query(String.class).list();
            return String.join("\n", lines);
        });
        assertThat(plan).containsPattern(expectedRegex);
    }

    private String createCouponViaApi(
            UUID tenantId,
            MerchantSessionFixture session,
            String code,
            String name,
            long amountPaise,
            Instant validFrom,
            String status)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/coupons",
                        tenantId,
                        session,
                        Map.of(
                                "code", code,
                                "name", name,
                                "discountType", "FIXED",
                                "discountAmountPaise", amountPaise,
                                "validFrom", validFrom.toString(),
                                "status", status)))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return json.path("id").asString();
    }

    private UUID findCustomerIdByShopper(UUID tenantId, UUID shopperIdentityId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.customers WHERE tenant_id = :tid AND shopper_identity_id = :sid")
                        .param("tid", tenantId)
                        .param("sid", shopperIdentityId)
                        .query(UUID.class)
                        .single());
    }

    private PricingCommand buildPricingCommand(
            UUID tenantId, UUID customerId, Instant asOf, List<PricingLineCommand> lines) {
        return new PricingCommand(
                tenantId,
                PricingCalculationMode.CHECKOUT,
                lines,
                customerId,
                null,
                "KA",
                PricingDiscountInput.none(),
                asOf);
    }

    private UUID seedStockLocation(UUID tenantId, String stateCode) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_locations (
                                id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                                country_code, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'wh-main', 'Main Warehouse', '1 Main Rd', 'Bengaluru', :state, '560001',
                                'IN', true, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("state", stateCode)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedProduct(UUID tenantId, String slug, String status, ProductTaxClass taxClass, String hsn) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, hsn_code, country_of_origin,
                                cod_allowed, published_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :title, :slug, :status, :taxClass, :hsn, 'IN',
                                true, CASE WHEN :status = 'PUBLISHED' THEN now() ELSE NULL END, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("title", "Product " + slug)
                    .param("slug", slug)
                    .param("status", status)
                    .param("taxClass", taxClass.name())
                    .param("hsn", hsn)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedVariant(UUID tenantId, UUID productId, String sku, long pricePaise) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise, compare_at_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pid, :sku, :sig, :price, NULL,
                                'INR', true, 250, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("sku", sku)
                    .param("sig", "DEFAULT-" + sku)
                    .param("price", pricePaise)
                    .update();
            return null;
        });
        return id;
    }

    private void seedInventoryItem(UUID tenantId, UUID variantId, UUID locationId, int onHand) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.inventory_items (
                                id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                                quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :vid, :lid, :onHand, 0, 0,
                                0, 5, false, 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", variantId)
                    .param("lid", locationId)
                    .param("onHand", onHand)
                    .update();
            return null;
        });
    }

    private UUID seedPublishedCollection(UUID tenantId, String title, String slug) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.collections (
                                id, tenant_id, title, slug, status, published_at,
                                revision, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :title, :slug, 'PUBLISHED', now(), 1, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("title", title)
                    .param("slug", slug)
                    .update();
            return null;
        });
        return id;
    }

    private void linkProductCollection(UUID tenantId, UUID collectionId, UUID productId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.collection_products (
                                id, tenant_id, collection_id, product_id, position, created_at
                            ) VALUES (
                                :id, :tid, :cid, :pid, 0, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("cid", collectionId)
                    .param("pid", productId)
                    .update();
            return null;
        });
    }

    private MockHttpServletRequestBuilder merchantGet(String path, UUID tenantId, MerchantSessionFixture session) {
        return get(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(session.sessionCookie());
    }

    @Test
    void shippingZoneValidationOverlapVersionAndTenantIsolation() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("zone.buyer@commerceos.test");
        UUID tenant = scenario.kitroom().tenantId();
        var owner = scenario.kitroomOwner();
        String path = "/api/v1/merchant/shipping-zones";
        String shippingTax = UUID.randomUUID().toString();
        String codTax = UUID.randomUUID().toString();
        Map<String, Object> zone = Map.of(
                "name",
                "North",
                "postalRules",
                Map.of("pins", List.of("110001")),
                "method",
                "FLAT",
                "rateRules",
                Map.of("flatChargePaise", 7900, "shippingTaxRuleId", shippingTax),
                "codRules",
                Map.of("enabled", true, "feePaise", 500, "taxRuleId", codTax));
        var created = suite.mockMvc()
                .perform(merchantPost(path, tenant, owner, zone))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.rateRules.shippingTaxRuleId").value(shippingTax))
                .andExpect(jsonPath("$.codRules.taxRuleId").value(codTax))
                .andReturn();
        String id = jsonMapper
                .readTree(created.getResponse().getContentAsString())
                .get("id")
                .asString();
        suite.mockMvc()
                .perform(merchantPost(
                        path,
                        tenant,
                        owner,
                        Map.of(
                                "name",
                                "Bad",
                                "postalRules",
                                Map.of("pins", List.of("110002")),
                                "method",
                                "FLAT",
                                "rateRules",
                                Map.of("flatChargePaise", -1))))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantPost(
                        path,
                        tenant,
                        owner,
                        Map.of(
                                "name",
                                "Overlap",
                                "postalRules",
                                Map.of("pins", List.of("110001")),
                                "method",
                                "FLAT",
                                "rateRules",
                                Map.of("flatChargePaise", 1))))
                .andExpect(status().isConflict());
        suite.mockMvc()
                .perform(merchantPatch(path + "/" + id, tenant, owner, "\"1\"", Map.of("name", "North updated")))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""));
        suite.mockMvc()
                .perform(merchantPatch(path + "/" + id, tenant, owner, "\"1\"", Map.of("active", false)))
                .andExpect(status().isPreconditionFailed());
        suite.mockMvc()
                .perform(merchantGet(path + "/" + id, scenario.loomcraft().tenantId(), scenario.loomcraftOwner()))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(merchantGet(path, tenant, scenario.loomcraftOwner()))
                .andExpect(status().isForbidden());
    }

    @Test
    void concurrentOverlappingShippingZonesAreSerialized() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("zone.race@commerceos.test");
        UUID tenant = scenario.kitroom().tenantId();
        var owner = scenario.kitroomOwner();
        String path = "/api/v1/merchant/shipping-zones";
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Callable<Integer> first = () -> {
            ready.countDown();
            start.await();
            return suite.mockMvc()
                    .perform(merchantPost(
                            path,
                            tenant,
                            owner,
                            Map.of(
                                    "name",
                                    "Race A",
                                    "postalRules",
                                    Map.of("pins", List.of("110001")),
                                    "method",
                                    "FLAT",
                                    "rateRules",
                                    Map.of("flatChargePaise", 100))))
                    .andReturn()
                    .getResponse()
                    .getStatus();
        };
        java.util.concurrent.Callable<Integer> second = () -> {
            ready.countDown();
            start.await();
            return suite.mockMvc()
                    .perform(merchantPost(
                            path,
                            tenant,
                            owner,
                            Map.of(
                                    "name",
                                    "Race B",
                                    "postalRules",
                                    Map.of("pins", List.of("110001")),
                                    "method",
                                    "FLAT",
                                    "rateRules",
                                    Map.of("flatChargePaise", 200))))
                    .andReturn()
                    .getResponse()
                    .getStatus();
        };
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a = executor.submit(first);
            var b = executor.submit(second);
            assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(
                            a.get(30, java.util.concurrent.TimeUnit.SECONDS),
                            b.get(30, java.util.concurrent.TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void shippingZonePaginationIsTenantBoundAndComplete() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("zone.pages@commerceos.test");
        UUID tenant = scenario.kitroom().tenantId();
        var owner = scenario.kitroomOwner();
        String path = "/api/v1/merchant/shipping-zones";
        suite.mockMvc()
                .perform(merchantGet(path, tenant, owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0))
                .andExpect(jsonPath("$.hasMore").value(false));
        for (int i = 0; i < 3; i++) {
            suite.mockMvc()
                    .perform(merchantPost(
                            path,
                            tenant,
                            owner,
                            Map.of(
                                    "name",
                                    "Page " + i,
                                    "postalRules",
                                    Map.of("pins", List.of("11000" + (i + 1))),
                                    "method",
                                    "FLAT",
                                    "rateRules",
                                    Map.of("flatChargePaise", 100))))
                    .andExpect(status().isCreated());
        }
        var first = suite.mockMvc()
                .perform(merchantGet(path + "?limit=2", tenant, owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        JsonNode page = jsonMapper.readTree(first.getResponse().getContentAsString());
        String cursor = page.get("nextCursor").asString();
        int signatureStart = cursor.indexOf('.') + 1;
        char original = cursor.charAt(signatureStart);
        String tampered = cursor.substring(0, signatureStart)
                + (original == 'A' ? 'B' : 'A')
                + cursor.substring(signatureStart + 1);
        suite.mockMvc()
                .perform(merchantGet(path + "?cursor=" + tampered, tenant, owner))
                .andExpect(status().isBadRequest());
        var second = suite.mockMvc()
                .perform(merchantGet(path + "?limit=2&cursor=" + cursor, tenant, owner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false))
                .andReturn();
        JsonNode last = jsonMapper.readTree(second.getResponse().getContentAsString());
        assertThat(List.of(
                        page.get("items").get(0).get("id").asString(),
                        page.get("items").get(1).get("id").asString(),
                        last.get("items").get(0).get("id").asString()))
                .doesNotHaveDuplicates();
        suite.mockMvc()
                .perform(merchantGet(path + "?limit=101", tenant, owner))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantGet(path + "?cursor=invalid", tenant, owner))
                .andExpect(status().isBadRequest());
        suite.mockMvc()
                .perform(merchantGet(
                        path + "?cursor=" + cursor, scenario.loomcraft().tenantId(), scenario.loomcraftOwner()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void shippingZoneMerchantRoleMatrixIsEnforced() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("zone.roles@commerceos.test");
        UUID tenant = scenario.kitroom().tenantId();
        var owner = scenario.kitroomOwner();
        String path = "/api/v1/merchant/shipping-zones";
        Map<String, Object> body = Map.of(
                "name",
                "Role zone",
                "postalRules",
                Map.of("pins", List.of("110001")),
                "method",
                "FLAT",
                "rateRules",
                Map.of("flatChargePaise", 100));
        suite.mockMvc().perform(merchantGet(path, tenant, owner)).andExpect(status().isOk());
        for (SystemRole role :
                List.of(SystemRole.MANAGER, SystemRole.FINANCE, SystemRole.CATALOG, SystemRole.FULFILMENT)) {
            suite.clearRedisRateLimitKeys();
            String email = "zone." + role.name().toLowerCase(java.util.Locale.ROOT) + "@commerceos.test";
            String password = "Tst!9a" + UUID.randomUUID();
            MerchantSessionFixture staff =
                    suite.enrollMfa(suite.registerAndVerifyMerchant(email, password, "Zone Staff"));
            suite.inviteAndAccept(owner, tenant, email, role, List.of(), staff);
            int expected = role == SystemRole.MANAGER ? 200 : 403;
            suite.mockMvc().perform(merchantGet(path, tenant, staff)).andExpect(status().is(expected));
            int createExpected = role == SystemRole.MANAGER ? 201 : 403;
            suite.mockMvc().perform(merchantPost(path, tenant, staff, body)).andExpect(status().is(createExpected));
        }
        suite.mockMvc()
                .perform(merchantGet(path, tenant, scenario.kitroomSupport()))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(path, tenant, scenario.loomcraftOwner()))
                .andExpect(status().isForbidden());
    }

    @Test
    void storefrontServiceabilityUsesTenantZonesAndActiveOrigin() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("serviceability@commerceos.test");
        UUID tenant = scenario.kitroom().tenantId();
        String path = "/api/v1/storefront/serviceability";
        String zonesPath = "/api/v1/merchant/shipping-zones";
        var owner = scenario.kitroomOwner();
        suite.mockMvc()
                .perform(merchantPost(
                        zonesPath,
                        tenant,
                        owner,
                        Map.of(
                                "name",
                                "COD",
                                "postalRules",
                                Map.of("pins", List.of("110001")),
                                "method",
                                "FLAT",
                                "rateRules",
                                Map.of("flatChargePaise", 100),
                                "codRules",
                                Map.of("enabled", true))))
                .andExpect(status().isCreated());
        suite.mockMvc()
                .perform(merchantPost(
                        zonesPath,
                        tenant,
                        owner,
                        Map.of(
                                "name",
                                "Prepaid",
                                "postalRules",
                                Map.of("pins", List.of("110002")),
                                "method",
                                "FLAT",
                                "rateRules",
                                Map.of("flatChargePaise", 100),
                                "codRules",
                                Map.of("enabled", false))))
                .andExpect(status().isCreated());
        suite.mockMvc()
                .perform(merchantPost(
                        zonesPath,
                        tenant,
                        owner,
                        Map.of(
                                "name",
                                "Inactive",
                                "postalRules",
                                Map.of("pins", List.of("110003")),
                                "method",
                                "FLAT",
                                "rateRules",
                                Map.of("flatChargePaise", 100),
                                "active",
                                false)))
                .andExpect(status().isCreated());
        suite.mockMvc()
                .perform(signedServiceability(scenario.kitroom(), "110001"))
                .andExpect(status().isConflict());
        seedStockLocation(tenant, "KA");
        suite.mockMvc()
                .perform(signedServiceability(scenario.kitroom(), "110001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceable").value(true))
                .andExpect(jsonPath("$.codAvailable").value(true));
        suite.mockMvc()
                .perform(signedServiceability(scenario.kitroom(), "110002"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceable").value(true))
                .andExpect(jsonPath("$.codAvailable").value(false));
        suite.mockMvc()
                .perform(signedServiceability(scenario.kitroom(), "110003"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceable").value(false));
        suite.mockMvc()
                .perform(signedServiceability(scenario.kitroom(), "110004"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceable").value(false));
        suite.mockMvc()
                .perform(signedServiceability(scenario.kitroom(), "invalid"))
                .andExpect(status().isUnprocessableContent());
        seedStockLocation(scenario.loomcraft().tenantId(), "KA");
        suite.mockMvc()
                .perform(signedServiceability(scenario.loomcraft(), "110001"))
                .andExpect(status().isConflict());
        suite.mockMvc()
                .perform(signedServiceability(scenario.kitroom(), "110001").header("X-Tenant-Id", tenant.toString()))
                .andExpect(status().isForbidden());
    }

    private MockHttpServletRequestBuilder signedServiceability(StoreFixture store, String pin) {
        String path = "/api/v1/storefront/serviceability";
        MockHttpServletRequestBuilder request =
                get(path).param("postalCode", pin).header("Host", store.primaryHost());
        suite.applySignedInternalHeaders(request, "GET", path, store.primaryHost());
        return request;
    }

    @Test
    void merchantCanConfigureAndUpdateSingleOrigin() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("origin@commerceos.test");
        UUID tenant = scenario.kitroom().tenantId();
        var owner = scenario.kitroomOwner();
        String path = "/api/v1/merchant/stock-locations/origin";
        Map<String, Object> body = Map.of(
                "name",
                "Origin",
                "addressLine1",
                "1 Main Road",
                "city",
                "Bengaluru",
                "stateCode",
                "KA",
                "postalCode",
                "560001",
                "countryCode",
                "IN");
        var request = put(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", owner.csrfToken())
                .header("X-Tenant-Id", tenant)
                .cookie(owner.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
        var created = suite.mockMvc()
                .perform(request)
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"1\""))
                .andReturn();
        String id = jsonMapper
                .readTree(created.getResponse().getContentAsString())
                .get("id")
                .asString();
        UUID locationId = UUID.fromString(id);
        UUID productId = seedProduct(tenant, "origin-preservation", "PUBLISHED", ProductTaxClass.STANDARD, "61091000");
        UUID variantId = seedVariant(tenant, productId, "ORIGIN-TEST", 10000L);
        seedInventoryItem(tenant, variantId, locationId, 20);
        var reservation = inventoryReservationPort.reserve(new ReserveStockCommand(
                tenant,
                "origin-preservation",
                null,
                locationId,
                null,
                ActorType.SYSTEM,
                "test",
                null,
                List.of(new ReservationLineInput(variantId, locationId, 3, null, null)),
                List.of()));
        UUID inventoryId = reservation.lines().getFirst().inventoryId();
        UUID reservationLineId = reservation.lines().getFirst().id();
        var before = originInventorySnapshot(tenant, inventoryId, reservationLineId);
        assertThat(before.get("on_hand")).isEqualTo(20);
        assertThat(before.get("reserved")).isEqualTo(3);
        assertThat(before.get("allocated")).isEqualTo(0);
        Map<String, Object> updatedBody = Map.of(
                "name",
                "Updated Origin",
                "addressLine1",
                "2 Main Road",
                "city",
                "Bengaluru",
                "stateCode",
                "KA",
                "postalCode",
                "560002",
                "countryCode",
                "IN");
        suite.mockMvc()
                .perform(put(path)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenant)
                        .header("If-Match", "\"1\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(updatedBody)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.name").value("Updated Origin"))
                .andExpect(jsonPath("$.postalCode").value("560002"))
                .andExpect(header().string("ETag", "\"2\""));
        assertThat(originInventorySnapshot(tenant, inventoryId, reservationLineId))
                .isEqualTo(before);
        assertThat(inventoryReservationPort.findById(tenant, reservation.reservationId()))
                .hasValueSatisfying(after -> {
                    assertThat(after.reservationId()).isEqualTo(reservation.reservationId());
                    assertThat(after.status()).isEqualTo(reservation.status());
                    assertThat(after.lines()).isEqualTo(reservation.lines());
                });
        suite.mockMvc()
                .perform(put(path)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenant)
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(body)))
                .andExpect(status().isPreconditionFailed());
        var denied = scenario.kitroomSupport();
        suite.mockMvc()
                .perform(put(path)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", denied.csrfToken())
                        .header("X-Tenant-Id", tenant)
                        .cookie(denied.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(body)))
                .andExpect(status().isForbidden());
    }

    private Map<String, Object> originInventorySnapshot(UUID tenantId, UUID inventoryId, UUID reservationLineId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("""
                SELECT i.id AS inventory_id, i.variant_id, i.location_id, i.on_hand, i.reserved, i.allocated,
                       r.id AS reservation_line_id, r.reservation_id, r.inventory_id AS reservation_inventory_id,
                       r.quantity, r.status
                FROM public.inventory_items i JOIN public.stock_reservations r
                    ON r.tenant_id=i.tenant_id AND r.inventory_id=i.id
                WHERE i.tenant_id=:tenant AND i.id=:inventory AND r.id=:reservation
                """)
                        .param("tenant", tenantId)
                        .param("inventory", inventoryId)
                        .param("reservation", reservationLineId)
                        .query()
                        .singleRow());
    }

    private MockHttpServletRequestBuilder merchantPost(
            String path, UUID tenantId, MerchantSessionFixture session, Object body) throws Exception {
        return post(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", session.csrfToken())
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
    }

    @Test
    void originProvisioningRaceAndValidation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("origin.race@commerceos.test");
        UUID tenant = s.kitroom().tenantId();
        var owner = s.kitroomOwner();
        Map<String, Object> body = Map.of(
                "name",
                "Origin",
                "addressLine1",
                "1 Road",
                "city",
                "Bengaluru",
                "stateCode",
                "KA",
                "postalCode",
                "560001",
                "countryCode",
                "IN");
        suite.mockMvc()
                .perform(originPut(tenant, owner, Map.of("name", "Bad", "city", "X", "postalCode", "123"), null))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(originPut(tenant, s.loomcraftOwner(), body, null))
                .andExpect(status().isForbidden());
        var ready = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Callable<Integer> call = () -> {
            ready.countDown();
            start.await();
            return suite.mockMvc()
                    .perform(originPut(tenant, owner, body, null))
                    .andReturn()
                    .getResponse()
                    .getStatus();
        };
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(call);
            var second = executor.submit(call);
            assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(
                            first.get(30, java.util.concurrent.TimeUnit.SECONDS),
                            second.get(30, java.util.concurrent.TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 412);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        suite.mockMvc().perform(originPut(tenant, owner, body, "\"9\"")).andExpect(status().isPreconditionFailed());
        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/shipping-zones",
                        tenant,
                        owner,
                        Map.of(
                                "name",
                                "Zone",
                                "postalRules",
                                Map.of("pins", List.of("110001")),
                                "method",
                                "FLAT",
                                "rateRules",
                                Map.of("flatChargePaise", 1))))
                .andExpect(status().isCreated());
        suite.mockMvc()
                .perform(signedServiceability(s.kitroom(), "110001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceable").value(true));
    }

    @Test
    void ambiguousZonesAndServiceabilityRateLimitsFailSafely() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("service.rates@commerceos.test");
        UUID tenant = s.kitroom().tenantId();
        seedStockLocation(tenant, "KA");
        seedStockLocation(s.loomcraft().tenantId(), "KA");
        suite.executeInTrustedTenantTx(tenant, () -> {
            for (int i = 0; i < 2; i++) {
                jdbcClient
                        .sql(
                                "INSERT INTO public.shipping_zones(id,tenant_id,name,postal_rules,method,rate_rules,cod_rules,active,version,created_at,updated_at) VALUES (:id,:tenant,:name, '{\"pins\":[\"110001\"]}'::jsonb,'FLAT','{\"flatChargePaise\":1}'::jsonb,'{}'::jsonb,true,1,now(),now())")
                        .param("id", UUID.randomUUID())
                        .param("tenant", tenant)
                        .param("name", "ambiguous-" + i)
                        .update();
            }
            return null;
        });
        suite.mockMvc().perform(signedServiceability(s.kitroom(), "110001")).andExpect(status().isConflict());
        suite.clearRedisRateLimitKeys();
        for (int i = 0; i < 60; i++) {
            suite.mockMvc()
                    .perform(signedServiceability(s.kitroom(), "110001")
                            .header("X-Forwarded-For", "198.51.100." + (i % 200 + 1)))
                    .andExpect(status().isConflict());
        }
        suite.mockMvc()
                .perform(signedServiceability(s.kitroom(), "110001").header("X-Forwarded-For", "203.0.113.2"))
                .andExpect(status().isTooManyRequests());
        suite.mockMvc().perform(signedServiceability(s.loomcraft(), "110001")).andExpect(status().isConflict());
    }

    private MockHttpServletRequestBuilder originPut(
            UUID tenant, MerchantSessionFixture session, Object body, String ifMatch) throws Exception {
        var request = put("/api/v1/merchant/stock-locations/origin")
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", session.csrfToken())
                .header("X-Tenant-Id", tenant)
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
        if (ifMatch != null) {
            request.header("If-Match", ifMatch);
        }
        return request;
    }

    private MockHttpServletRequestBuilder merchantPatch(
            String path, UUID tenantId, MerchantSessionFixture session, String ifMatch, Object body) throws Exception {
        MockHttpServletRequestBuilder req = patch(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", session.csrfToken())
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
        if (ifMatch != null) {
            req.header("If-Match", ifMatch);
        }
        return req;
    }

    private static AuthenticatedActor merchantActor(UUID userId) {
        return new AuthenticatedActor(
                userId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                IsolationTestSupport.currentTestSecond(),
                true);
    }
}
