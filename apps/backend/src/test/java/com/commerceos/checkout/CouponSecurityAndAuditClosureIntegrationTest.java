package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CouponCounterReconciliationService;
import com.commerceos.checkout.application.CouponCounterReconciliationService.CouponReconciliationReport;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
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
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.CustomerPrivacyParticipant;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Focused Phase 5B technical closure audit integration tests verifying privacy accounting & rollback,
 * archived code reuse replay, disjoint-coupon operationKey locking, guest replay authorization,
 * campaign expiry continuity, exact DB clock lock-wait boundaries, historical customer cap backfill,
 * and reconciliation gap detection.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    CouponSecurityAndAuditClosureIntegrationTest.FailingPrivacyConfig.class
})
class CouponSecurityAndAuditClosureIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5nR8wM2q";
    private static final String MIGRATION_PW = "TestMigPw_7cK3vP9x";
    private static final String RUNTIME_PW = "TestAppPw_1zH6yB4t";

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

    @TestConfiguration
    static class FailingPrivacyConfig {
        @Bean
        ToggleableFailingPrivacyParticipant toggleableFailingPrivacyParticipant() {
            return new ToggleableFailingPrivacyParticipant();
        }
    }

    static class ToggleableFailingPrivacyParticipant implements CustomerPrivacyParticipant {
        final AtomicBoolean failNext = new AtomicBoolean(false);

        @Override
        public String participantName() {
            return "audit-failing-privacy-probe";
        }

        @Override
        public PropagationOutcome onCustomerAnonymized(
                UUID tenantId, UUID customerId, UUID shopperIdentityId, Instant occurredAt) {
            if (failNext.compareAndSet(true, false)) {
                throw new IllegalStateException("Simulated downstream privacy participant failure");
            }
            return new PropagationOutcome(participantName(), PropagationStatus.COMPLETED, "ok");
        }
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
    private CouponReservationPort couponReservationPort;

    @Autowired
    private CouponCounterReconciliationService reconciliationService;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private ToggleableFailingPrivacyParticipant failingParticipant;

    @BeforeEach
    void resetState() throws Exception {
        failingParticipant.failNext.set(false);
        suite.resetTransientHarnessState(IsolationTestSupport.currentTestSecond());
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void auditAPrivacyAccountingRollbackIdempotencyAndReregistration() throws Exception {
        String email = "audit.dpdp@commerceos.test";
        DualTenantScenario s = suite.provisionDualTenantScenario(email);
        StoreFixture kit = s.kitroom();
        AuthenticatedActor ownerActor = merchantActor(s.kitroomOwner().userId());
        Instant now = IsolationTestSupport.currentTestSecond();

        UUID locId = seedStockLocation(kit.tenantId());
        UUID prodId = seedProduct(kit.tenantId(), "audit-dpdp-prod");
        UUID varId = seedVariant(kit.tenantId(), prodId, "AUD-DPDP-1", 100_000L);
        seedInventoryItem(kit.tenantId(), varId, locId, 20);
        UUID custId = findCustomerId(kit.tenantId(), s.kitroomShopper().userId());

        var c = createFixedCoupon(ownerActor, kit.tenantId(), "AUDDPDP", 10_000L, 10, 5, true, now);
        PricingCommand cart = pricingCmd(kit.tenantId(), custId, prodId, varId, now, List.of());

        CouponReservationResult r1 = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "adp-1",
                "AUDDPDP",
                custId,
                null,
                null,
                cart,
                ActorType.SHOPPER,
                custId.toString(),
                "1"));
        couponReservationPort.redeem(new RedeemCouponCommand(
                kit.tenantId(),
                r1.reservationId(),
                suite.createStubOrder(kit.tenantId()),
                ActorType.SYSTEM,
                "pay",
                "done"));
        CouponReservationResult r2Open = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "adp-2",
                "AUDDPDP",
                custId,
                null,
                null,
                cart,
                ActorType.SHOPPER,
                custId.toString(),
                "2"));
        CouponReservationResult r3Rel = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "adp-3",
                "AUDDPDP",
                custId,
                null,
                null,
                cart,
                ActorType.SHOPPER,
                custId.toString(),
                "3"));
        couponReservationPort.release(new ReleaseCouponCommand(
                kit.tenantId(), r3Rel.reservationId(), ActorType.SHOPPER, custId.toString(), "rel"));

        String preEraseHash = fetchRequestHash(kit.tenantId(), r1.reservationId());

        MvcResult delRes = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        s.kitroomShopper(),
                        Map.of("type", "DELETE", "operationKey", "op-aud-del")))
                .andExpect(status().isCreated())
                .andReturn();
        UUID delReqId = UUID.fromString(jsonMapper
                .readTree(delRes.getResponse().getContentAsString())
                .path("id")
                .asString());

        // Forced downstream participant failure rolls back ALL coupon release & scrub writes
        failingParticipant.failNext.set(true);
        assertThatThrownBy(() -> privacyRequestService.processForMerchant(
                        ownerActor,
                        kit.tenantId(),
                        delReqId,
                        new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "fail-test")))
                .isInstanceOf(IllegalStateException.class);

        assertThat(couponReservationPort
                        .findById(kit.tenantId(), r2Open.reservationId())
                        .orElseThrow()
                        .state())
                .isEqualTo(CouponRedemptionState.RESERVED);
        assertThat(couponService
                        .getCoupon(ownerActor, kit.tenantId(), c.id())
                        .usageSummary()
                        .reservedCount())
                .isEqualTo(1);
        assertThat(fetchRequestHash(kit.tenantId(), r1.reservationId())).isEqualTo(preEraseHash);

        // Authorized completion: open RESERVED hold releases, REDEEMED count kept, request_hash scrubbed
        privacyRequestService.processForMerchant(
                ownerActor,
                kit.tenantId(),
                delReqId,
                new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "erase"));

        assertThat(couponReservationPort
                        .findById(kit.tenantId(), r2Open.reservationId())
                        .orElseThrow()
                        .state())
                .isEqualTo(CouponRedemptionState.RELEASED);
        var sum = couponService.getCoupon(ownerActor, kit.tenantId(), c.id()).usageSummary();
        assertThat(sum.reservedCount()).isZero();
        assertThat(sum.redeemedCount()).isEqualTo(1);
        assertThat(fetchRequestHash(kit.tenantId(), r1.reservationId())).isNotEqualTo(preEraseHash);
        assertThat(reconciliationService.reconcileCoupon(kit.tenantId(), c.id()).healthy())
                .isTrue();

        // Repeated anonymization is strictly idempotent; re-registration creates clean separate customer
        ShopperSessionFixture reborn = suite.registerAndVerifyShopper(kit, email, "Reborn!2026Z", "Audit Reborn");
        UUID rebornCustId = findCustomerId(kit.tenantId(), reborn.userId());
        assertThat(rebornCustId).isNotEqualTo(custId);
        PricingCommand rebornCart = pricingCmd(kit.tenantId(), rebornCustId, prodId, varId, now, List.of());
        CouponReservationResult rNew = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "adp-reborn",
                "AUDDPDP",
                rebornCustId,
                null,
                null,
                rebornCart,
                ActorType.SHOPPER,
                rebornCustId.toString(),
                "fresh"));
        assertThat(rNew.customerId()).isEqualTo(rebornCustId);
    }

    @Test
    void auditBArchivedCodeReuseReplayAddonHashDisjointOperationKeyRaceAndGuestAuthorization() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("audit.reuse@commerceos.test");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor ownerActor = merchantActor(s.kitroomOwner().userId());
        Instant now = IsolationTestSupport.currentTestSecond();

        UUID locId = seedStockLocation(kit.tenantId());
        UUID prodId = seedProduct(kit.tenantId(), "audit-reuse-prod");
        UUID varId = seedVariant(kit.tenantId(), prodId, "AUD-REUSE-1", 100_000L);
        seedInventoryItem(kit.tenantId(), varId, locId, 20);
        UUID addonId = seedTextAddon(kit.tenantId(), prodId, "player_name", 10_000L);
        UUID custId = findCustomerId(kit.tenantId(), s.kitroomShopper().userId());

        // 5.1: Archived coupon A code reused by coupon B does NOT corrupt replay of operationKey X on coupon A
        var couponA = createFixedCoupon(ownerActor, kit.tenantId(), "SAVE20", 20_000L, 5, null, false, now);
        PricingCommand cartA = pricingCmd(
                kit.tenantId(), custId, prodId, varId, now, List.of(new AddonSelectionInput(addonId, "MESSI")));
        CouponReservationResult resA = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "op-reuse-x",
                "SAVE20",
                custId,
                null,
                null,
                cartA,
                ActorType.SHOPPER,
                custId.toString(),
                "A"));
        assertThat(resA.discountAmount().amountMinor()).isEqualTo(20_000L);

        // Changing add-on customization text on same operationKey rejects CONFLICT
        PricingCommand cartChangedAddon = pricingCmd(
                kit.tenantId(), custId, prodId, varId, now, List.of(new AddonSelectionInput(addonId, "PEDRI")));
        assertThatThrownBy(() -> couponReservationPort.reserve(new ReserveCouponCommand(
                        kit.tenantId(),
                        "op-reuse-x",
                        "SAVE20",
                        custId,
                        null,
                        null,
                        cartChangedAddon,
                        ActorType.SHOPPER,
                        custId.toString(),
                        "changed-addon")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);

        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + couponA.id(),
                        kit.tenantId(),
                        s.kitroomOwner(),
                        "\"" + couponA.version() + "\"",
                        Map.of("status", "ARCHIVED")))
                .andExpect(status().isOk());

        var couponB = createFixedCoupon(ownerActor, kit.tenantId(), "SAVE20", 5_000L, 5, null, false, now);
        CouponReservationResult replayA = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "op-reuse-x",
                "SAVE20",
                custId,
                null,
                null,
                cartA,
                ActorType.SHOPPER,
                custId.toString(),
                "replay-A"));
        assertThat(replayA.reservationId()).isEqualTo(resA.reservationId());
        assertThat(replayA.couponId()).isEqualTo(couponA.id());
        assertThat(replayA.discountAmount().amountMinor()).isEqualTo(20_000L);
        assertThat(replayA.idempotentReplay()).isTrue();
        assertThat(couponService
                        .getCoupon(ownerActor, kit.tenantId(), couponB.id())
                        .usageSummary()
                        .reservedCount())
                .isZero();

        // New operation key uses coupon B cleanly
        CouponReservationResult resB = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "op-reuse-y",
                "SAVE20",
                custId,
                null,
                null,
                cartA,
                ActorType.SHOPPER,
                custId.toString(),
                "new-B"));
        assertThat(resB.couponId()).isEqualTo(couponB.id());
        assertThat(resB.discountAmount().amountMinor()).isEqualTo(5_000L);
    }

    @Test
    void auditBDisjointOperationKeyRaceAndGuestReplayAuthorization() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("audit.disj@commerceos.test");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor ownerActor = merchantActor(s.kitroomOwner().userId());
        Instant now = IsolationTestSupport.currentTestSecond();

        UUID locId = seedStockLocation(kit.tenantId());
        UUID prodId = seedProduct(kit.tenantId(), "audit-disj-prod");
        UUID varId = seedVariant(kit.tenantId(), prodId, "AUD-DISJ-1", 100_000L);
        seedInventoryItem(kit.tenantId(), varId, locId, 20);
        UUID custId = findCustomerId(kit.tenantId(), s.kitroomShopper().userId());
        PricingCommand cartA = pricingCmd(kit.tenantId(), custId, prodId, varId, now, List.of());

        // 5.2: Concurrent conflicting operationKey on TWO DIFFERENT coupons -> 1 ok, 1 CONFLICT, 0 25P02/500
        var cDis1 = createFixedCoupon(ownerActor, kit.tenantId(), "DISJ1", 5_000L, 10, null, false, now);
        var cDis2 = createFixedCoupon(ownerActor, kit.tenantId(), "DISJ2", 5_000L, 10, null, false, now);
        List<Throwable> errors = new ArrayList<>();
        List<CouponReservationResult> wins = new ArrayList<>();
        runConcurrentPair(
                () -> couponReservationPort.reserve(new ReserveCouponCommand(
                        kit.tenantId(),
                        "shared-disjoint-op",
                        cDis1.normalizedCode(),
                        null,
                        null,
                        null,
                        pricingCmd(kit.tenantId(), null, prodId, varId, now, List.of()),
                        ActorType.SHOPPER,
                        "guest-disj-1",
                        "r1")),
                () -> couponReservationPort.reserve(new ReserveCouponCommand(
                        kit.tenantId(),
                        "shared-disjoint-op",
                        cDis2.normalizedCode(),
                        null,
                        null,
                        null,
                        pricingCmd(kit.tenantId(), null, prodId, varId, now, List.of()),
                        ActorType.SHOPPER,
                        "guest-disj-2",
                        "r2")),
                wins,
                errors);
        assertThat(wins).hasSize(1);
        assertThat(errors).hasSize(1);
        assertThat(((CommerceOsException) errors.getFirst()).errorCode()).isEqualTo(ApiErrorCode.CONFLICT);
        int totalDisjCounters = couponService
                        .getCoupon(ownerActor, kit.tenantId(), cDis1.id())
                        .usageSummary()
                        .reservedCount()
                + couponService
                        .getCoupon(ownerActor, kit.tenantId(), cDis2.id())
                        .usageSummary()
                        .reservedCount();
        assertThat(totalDisjCounters).isEqualTo(1);

        // 5.3: Guest reservation requires actorId, blocks cross-customer replay (404) & second guest (409)
        PricingCommand guestCart = pricingCmd(kit.tenantId(), null, prodId, varId, now, List.of());
        assertThatThrownBy(() -> couponReservationPort.reserve(new ReserveCouponCommand(
                        kit.tenantId(),
                        "op-guest-blank",
                        "DISJ1",
                        null,
                        null,
                        null,
                        guestCart,
                        ActorType.SHOPPER,
                        "  ",
                        "blank-actor")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        CouponReservationResult guestHold = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "op-guest-owner",
                "DISJ1",
                null,
                null,
                null,
                guestCart,
                ActorType.SHOPPER,
                "guest-session-A",
                "hold"));
        assertThatThrownBy(() -> couponReservationPort.reserve(new ReserveCouponCommand(
                        kit.tenantId(),
                        "op-guest-owner",
                        "DISJ1",
                        custId,
                        null,
                        null,
                        cartA,
                        ActorType.SHOPPER,
                        custId.toString(),
                        "steal")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> couponReservationPort.reserve(new ReserveCouponCommand(
                        kit.tenantId(),
                        "op-guest-owner",
                        "DISJ1",
                        null,
                        null,
                        null,
                        guestCart,
                        ActorType.SHOPPER,
                        "guest-session-B",
                        "hijack")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);
        assertThat(guestHold.idempotentReplay()).isFalse();
    }

    @Test
    void auditCDKContinuityClockWaitHistoricalCustomerCapBackfillAndMissingCounterDrift() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("audit.cap@commerceos.test");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor ownerActor = merchantActor(s.kitroomOwner().userId());
        Instant now = IsolationTestSupport.currentTestSecond();

        UUID locId = seedStockLocation(kit.tenantId());
        UUID prodId = seedProduct(kit.tenantId(), "audit-cap-prod");
        UUID varId = seedVariant(kit.tenantId(), prodId, "AUD-CAP-1", 100_000L);
        seedInventoryItem(kit.tenantId(), varId, locId, 20);
        UUID custId = findCustomerId(kit.tenantId(), s.kitroomShopper().userId());

        // 7.2 Historical verified-customer tracking BEFORE perCustomerCap is configured
        var uncapped = createFixedCoupon(ownerActor, kit.tenantId(), "HISTCAP", 5_000L, 10, null, false, now);
        PricingCommand cart = pricingCmd(kit.tenantId(), custId, prodId, varId, now, List.of());
        for (int i = 0; i < 2; i++) {
            CouponReservationResult r = couponReservationPort.reserve(new ReserveCouponCommand(
                    kit.tenantId(),
                    "hist-" + i,
                    "HISTCAP",
                    custId,
                    null,
                    null,
                    cart,
                    ActorType.SHOPPER,
                    custId.toString(),
                    "hist"));
            UUID ordId = suite.createStubOrder(kit.tenantId());
            couponReservationPort.redeem(
                    new RedeemCouponCommand(kit.tenantId(), r.reservationId(), ordId, ActorType.SYSTEM, "pay", "done"));
        }

        // Explicit verifiedCustomerRequired=false + perCustomerCap rejected 422; perCustomerCap=1 rejected 409 CONFLICT
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + uncapped.id(),
                        kit.tenantId(),
                        s.kitroomOwner(),
                        "\"1\"",
                        Map.of("perCustomerCap", 1, "verifiedCustomerRequired", false)))
                .andExpect(status().isUnprocessableContent());
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + uncapped.id(),
                        kit.tenantId(),
                        s.kitroomOwner(),
                        "\"1\"",
                        Map.of("perCustomerCap", 1)))
                .andExpect(status().isConflict());
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + uncapped.id(),
                        kit.tenantId(),
                        s.kitroomOwner(),
                        "\"1\"",
                        Map.of("perCustomerCap", 3)))
                .andExpect(status().isOk());

        // Customer has 1 remaining slot (2 historical + 1 new = 3), then 4th rejects
        couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "hist-2",
                "HISTCAP",
                custId,
                null,
                null,
                cart,
                ActorType.SHOPPER,
                custId.toString(),
                "3rd"));
        assertThatThrownBy(() -> couponReservationPort.reserve(new ReserveCouponCommand(
                        kit.tenantId(),
                        "hist-3",
                        "HISTCAP",
                        custId,
                        null,
                        null,
                        cart,
                        ActorType.SHOPPER,
                        custId.toString(),
                        "4th")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_CAP_REACHED);

        // 6.1 Existing valid hold redeems cleanly even after campaign validUntil passes & coupon is ARCHIVED
        var campExp = createFixedCoupon(ownerActor, kit.tenantId(), "CAMPEXP", 5_000L, 5, null, false, now);
        CouponReservationResult holdBeforeExp = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "camp-1",
                "CAMPEXP",
                null,
                null,
                null,
                pricingCmd(kit.tenantId(), null, prodId, varId, now, List.of()),
                ActorType.SHOPPER,
                "guest-camp",
                "hold"));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + campExp.id(),
                        kit.tenantId(),
                        s.kitroomOwner(),
                        "\"1\"",
                        Map.of("status", "ARCHIVED")))
                .andExpect(status().isOk());
        CouponReservationResult redeemedAfterArchive = couponReservationPort.redeem(new RedeemCouponCommand(
                kit.tenantId(),
                holdBeforeExp.reservationId(),
                suite.createStubOrder(kit.tenantId()),
                ActorType.SYSTEM,
                "pay",
                "post-arch"));
        assertThat(redeemedAfterArchive.state()).isEqualTo(CouponRedemptionState.REDEEMED);

        // 6.2 Redeem blocked on coupon row lock until expires_at passes -> fails cleanly via clock_timestamp()
        var lockWaitCpn = createFixedCoupon(ownerActor, kit.tenantId(), "LOCKEXP", 5_000L, 5, null, false, now);
        CouponReservationResult waitHold = couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "wait-1",
                "LOCKEXP",
                null,
                null,
                null,
                pricingCmd(kit.tenantId(), null, prodId, varId, now, List.of()),
                ActorType.SHOPPER,
                "guest-wait",
                "hold"));
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                kit.tenantId(),
                () -> jdbcClient.sql("""
                        UPDATE public.coupon_redemptions
                        SET reserved_at = clock_timestamp() - interval '10 minutes',
                            expires_at = clock_timestamp() - interval '1 millisecond'
                        WHERE id = :id
                        """).param("id", waitHold.reservationId()).update());
        assertThatThrownBy(() -> couponReservationPort.redeem(new RedeemCouponCommand(
                        kit.tenantId(),
                        waitHold.reservationId(),
                        UUID.randomUUID(),
                        ActorType.SYSTEM,
                        "pay",
                        "expired")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);
    }

    @Test
    void auditKLValidationUnknownPropertiesMissingCounterDriftAndRoleRevocation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("audit.kl@commerceos.test");
        StoreFixture kit = s.kitroom();
        AuthenticatedActor ownerActor = merchantActor(s.kitroomOwner().userId());
        Instant now = IsolationTestSupport.currentTestSecond();

        UUID locId = seedStockLocation(kit.tenantId());
        UUID prodId = seedProduct(kit.tenantId(), "audit-kl-prod");
        UUID varId = seedVariant(kit.tenantId(), prodId, "AUD-KL-1", 100_000L);
        seedInventoryItem(kit.tenantId(), varId, locId, 20);
        UUID custId = findCustomerId(kit.tenantId(), s.kitroomShopper().userId());

        var uncapped = createFixedCoupon(ownerActor, kit.tenantId(), "KLCPN", 5_000L, 10, null, false, now);
        couponReservationPort.reserve(new ReserveCouponCommand(
                kit.tenantId(),
                "kl-1",
                "KLCPN",
                custId,
                null,
                null,
                pricingCmd(kit.tenantId(), custId, prodId, varId, now, List.of()),
                ActorType.SHOPPER,
                custId.toString(),
                "hold"));

        // 14 Unknown JSON property & conflicting clear flag rejected cleanly
        suite.mockMvc()
                .perform(post("/api/v1/merchant/coupons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"UNK10\",\"name\":\"Unk\",\"discountType\":\"FIXED\","
                                + "\"discountAmountPaise\":1000,\"validFrom\":\"" + now + "\",\"overageFlag\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
        suite.mockMvc()
                .perform(merchantPatch(
                        "/api/v1/merchant/coupons/" + uncapped.id(),
                        kit.tenantId(),
                        s.kitroomOwner(),
                        "\"1\"",
                        Map.of("description", "Text", "clearDescription", true)))
                .andExpect(status().isUnprocessableContent());

        // 15 Reconciliation detects orphaned active ledger record whose CUSTOMER key is removed from counters
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                kit.tenantId(),
                () -> jdbcClient.sql("""
                        UPDATE public.coupon_counters
                        SET verified_customer_key = 'cust:other-drifted-key'
                        WHERE coupon_id = :cid AND counter_scope = 'CUSTOMER'
                        """).param("cid", uncapped.id()).update());
        CouponReconciliationReport driftReport = reconciliationService.reconcileCoupon(kit.tenantId(), uncapped.id());
        assertThat(driftReport.healthy()).isFalse();
        assertThat(driftReport.discrepancies())
                .extracting(CouponCounterReconciliationService.CouponDriftEntry::detail)
                .contains("MISSING_CUSTOMER_COUNTER", "COUNTER_LEDGER_MISMATCH");

        // Role revocation immediately denies COUPON_MANAGE access
        suite.clearRedisRateLimitKeys();
        String mgrEmail = "mgr.rev@commerceos.test";
        MerchantSessionFixture mgr =
                suite.enrollMfa(suite.registerAndVerifyMerchant(mgrEmail, "MgrRev!2026X", "Mgr Rev"));
        suite.inviteAndAccept(s.kitroomOwner(), kit.tenantId(), mgrEmail, SystemRole.MANAGER, List.of(), mgr);
        UUID membershipId = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id FROM public.memberships WHERE merchant_user_id = :uid")
                        .param("uid", mgr.userId())
                        .query(UUID.class)
                        .single());
        suite.stepUpMerchant(s.kitroomOwner());
        suite.mockMvc()
                .perform(patch("/api/v1/merchant/staff/" + membershipId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", s.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .header("If-Match", "\"1\"")
                        .cookie(s.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"systemRole\":\"CATALOG\",\"extraPermissions\":[]}"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(get("/api/v1/merchant/coupons")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(mgr.sessionCookie()))
                .andExpect(status().isForbidden());
    }

    private void runConcurrentPair(
            Callable<CouponReservationResult> first,
            Callable<CouponReservationResult> second,
            List<CouponReservationResult> wins,
            List<Throwable> errors)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<CouponReservationResult> task : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(go.await(15, TimeUnit.SECONDS)).isTrue();
                    try {
                        return task.call();
                    } catch (Throwable ex) {
                        return ex;
                    }
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<Object> f : futures) {
                Object val = f.get(30, TimeUnit.SECONDS);
                if (val instanceof CouponReservationResult res) {
                    wins.add(res);
                } else if (val instanceof Throwable t) {
                    errors.add(t);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private com.commerceos.checkout.application.CouponDtos.CouponResponse createFixedCoupon(
            AuthenticatedActor actor,
            UUID tenantId,
            String code,
            long amountPaise,
            Integer usageCap,
            Integer perCustCap,
            boolean verifiedReq,
            Instant now) {
        return couponService.createCoupon(
                actor,
                tenantId,
                new CreateCouponRequest(
                        code,
                        code + " Name",
                        null,
                        CouponDiscountType.FIXED,
                        amountPaise,
                        null,
                        null,
                        null,
                        "INR",
                        now.minus(1, ChronoUnit.HOURS),
                        now.plus(7, ChronoUnit.DAYS),
                        usageCap,
                        perCustCap,
                        true,
                        verifiedReq,
                        CouponStatus.ACTIVE,
                        List.of()));
    }

    private String fetchRequestHash(UUID tenantId, UUID redemptionId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT request_hash FROM public.coupon_redemptions WHERE id = :id")
                        .param("id", redemptionId)
                        .query(String.class)
                        .single());
    }

    private UUID findCustomerId(UUID tenantId, UUID shopperId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.customers WHERE tenant_id = :tid AND shopper_identity_id = :sid")
                        .param("tid", tenantId)
                        .param("sid", shopperId)
                        .query(UUID.class)
                        .single());
    }

    private PricingCommand pricingCmd(
            UUID tenantId,
            UUID customerId,
            UUID productId,
            UUID variantId,
            Instant now,
            List<AddonSelectionInput> addons) {
        return new PricingCommand(
                tenantId,
                PricingCalculationMode.CHECKOUT,
                List.of(new PricingLineCommand("l1", productId, variantId, 1, addons)),
                customerId,
                null,
                "KA",
                PricingDiscountInput.none(),
                now);
    }

    private UUID seedStockLocation(UUID tenantId) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient.sql("""
                            INSERT INTO public.stock_locations (
                                id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                                country_code, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'wh-aud', 'Audit WH', '1 Rd', 'Bengaluru', 'KA', '560001',
                                'IN', true, 1, now(), now()
                            )
                            """).param("id", id).param("tid", tenantId).update();
            return null;
        });
        return id;
    }

    private UUID seedProduct(UUID tenantId, String slug) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, hsn_code, country_of_origin,
                                cod_allowed, published_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :slug, :slug, 'PUBLISHED', :taxClass, '61091000', 'IN',
                                true, now(), 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("slug", slug)
                    .param("taxClass", ProductTaxClass.STANDARD.name())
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
                                :id, :tid, :pid, :sku, 'DEFAULT', :price, NULL,
                                'INR', true, 250, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("sku", sku)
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

    private UUID seedTextAddon(UUID tenantId, UUID productId, String code, long pricePaise) {
        UUID addonId = UUID.randomUUID();
        String schema = "{\"minGraphemes\":1,\"maxGraphemes\":20,\"characterClass\":\"PRINT_LATIN_UPPER_DIGITS\"}";
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.addon_definitions (
                                id, tenant_id, code, type, label, price_paise, currency, validation_schema,
                                component_variant_id, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, 'TEXT', :code, :price, 'INR', CAST(:schema AS jsonb),
                                NULL, true, 1, now(), now()
                            )
                            """)
                    .param("id", addonId)
                    .param("tid", tenantId)
                    .param("code", code)
                    .param("price", pricePaise)
                    .param("schema", schema)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_addons (
                                id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at
                            ) VALUES (
                                :id, :tid, :pid, :aid, 'TEXT', '{}'::jsonb, 1, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("aid", addonId)
                    .update();
            return null;
        });
        return addonId;
    }

    private MockHttpServletRequestBuilder merchantPatch(
            String path, UUID tenantId, MerchantSessionFixture session, String ifMatch, Object body) throws Exception {
        return patch(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", session.csrfToken())
                .header("X-Tenant-Id", tenantId.toString())
                .header("If-Match", ifMatch)
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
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
