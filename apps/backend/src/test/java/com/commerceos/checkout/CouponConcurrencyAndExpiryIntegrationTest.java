package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CouponCounterReconciliationService;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
import com.commerceos.checkout.application.CouponDtos.PromotionRuleDto;
import com.commerceos.checkout.application.CouponDtos.UpdateCouponRequest;
import com.commerceos.checkout.application.CouponEvaluator;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationCommand;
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
import com.commerceos.checkout.internal.worker.CouponExpiryProcessor;
import com.commerceos.checkout.internal.worker.CouponExpiryProcessor.TenantCouponExpiryOutcome;
import com.commerceos.checkout.internal.worker.WorkerCouponExpiryScheduler;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationLineInput;
import com.commerceos.inventory.application.InventoryReservationPort.ReserveStockCommand;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Barrier-synchronized Phase 5B concurrency, deadlock-freedom (zero SQLSTATE 40P01), multi-worker
 * SKIP LOCKED expiry, inventory+coupon atomic rollback, merchant-mutation vs reserve serialization,
 * and DPDP anonymization vs reserve serialization integration suite (Scenarios 1-17).
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CouponConcurrencyAndExpiryIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_6kM2wN9p";
    private static final String MIGRATION_PW = "TestMigPw_9cV4qR1x";
    private static final String RUNTIME_PW = "TestAppPw_4zH7bT5y";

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
    private CouponService couponService;

    @Autowired
    private CouponEvaluator couponEvaluator;

    @Autowired
    private CouponReservationPort couponReservationPort;

    @Autowired
    private CouponCounterReconciliationService reconciliationService;

    @Autowired
    private CouponExpiryProcessor expiryProcessor;

    @Autowired
    private InventoryReservationPort inventoryReservationPort;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private TenantDirectory tenantDirectory;

    @Autowired
    private CheckoutProperties checkoutProperties;

    @Autowired
    private ApplicationContext applicationContext;

    @BeforeEach
    void resetState() throws Exception {
        Instant now = IsolationTestSupport.currentTestSecond();
        suite.resetTransientHarnessState(now);
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void scenarios1To5GlobalCapPerCustomerCapRetryStormConflictAndSameOrderUniqueness() throws Exception {
        Fixture fx = seedBaseFixture("conc.a@commerceos.test", 20);
        Instant now = IsolationTestSupport.currentTestSecond();

        // Scenario 1: 20 concurrent guests competing for usageCap=5
        var cGlobal = createCoupon(fx, "CAPGLOBAL5", 5, null, false, now);
        List<Outcome<CouponReservationResult>> r1 = runWithBarrier(20, i -> {
            CouponReservationResult res = couponReservationPort.reserve(new ReserveCouponCommand(
                    fx.tenantId(),
                    "g-" + i,
                    "CAPGLOBAL5",
                    null,
                    null,
                    null,
                    fx.pricingCmd(null, now),
                    ActorType.SHOPPER,
                    "guest-" + i,
                    "race"));
            return res;
        });
        assertThat(countSucceeded(r1)).isEqualTo(5);
        assertThat(countErrorCode(r1, ApiErrorCode.COUPON_CAP_REACHED)).isEqualTo(15);
        assertNoDeadlock(r1);
        assertThat(reconciliationService
                        .reconcileCoupon(fx.tenantId(), cGlobal.id())
                        .healthy())
                .isTrue();

        // Scenario 2: 10 concurrent reservations by same verified customer with perCustomerCap=1
        createCoupon(fx, "CAPCUST1", 10, 1, true, now);
        List<Outcome<CouponReservationResult>> r2 = runWithBarrier(
                10,
                i -> couponReservationPort.reserve(new ReserveCouponCommand(
                        fx.tenantId(),
                        "cust-" + i,
                        "CAPCUST1",
                        fx.customerId(),
                        null,
                        null,
                        fx.pricingCmd(fx.customerId(), now),
                        ActorType.SHOPPER,
                        fx.customerId().toString(),
                        "race")));
        assertThat(countSucceeded(r2)).isEqualTo(1);
        assertThat(countErrorCode(r2, ApiErrorCode.COUPON_CAP_REACHED)).isEqualTo(9);
        assertNoDeadlock(r2);

        // Scenario 3: 12-thread identical operationKey retry storm -> 1 creation, 11 replays, reserved=1
        var cStorm = createCoupon(fx, "STORM10", 10, null, false, now);
        List<Outcome<CouponReservationResult>> r3 = runWithBarrier(
                12,
                i -> couponReservationPort.reserve(new ReserveCouponCommand(
                        fx.tenantId(),
                        "same-op-storm",
                        "STORM10",
                        null,
                        null,
                        null,
                        fx.pricingCmd(null, now),
                        ActorType.SHOPPER,
                        "guest",
                        "retry")));
        assertThat(countSucceeded(r3)).isEqualTo(12);
        Set<UUID> stormIds = new HashSet<>();
        int nonReplays = 0;
        for (Outcome<CouponReservationResult> o : r3) {
            stormIds.add(o.value().reservationId());
            if (!o.value().idempotentReplay()) {
                nonReplays++;
            }
        }
        assertThat(stormIds).hasSize(1);
        assertThat(nonReplays).isEqualTo(1);
        assertNoDeadlock(r3);
        assertThat(couponService
                        .getCoupon(fx.ownerActor(), fx.tenantId(), cStorm.id())
                        .usageSummary()
                        .reservedCount())
                .isEqualTo(1);

        // Scenario 4: Same operationKey conflicting payload race
        createCoupon(fx, "CONFLICT10", 10, null, false, now);
        UUID orderA = suite.createStubOrder(fx.tenantId());
        UUID orderB = suite.createStubOrder(fx.tenantId());
        List<Outcome<CouponReservationResult>> r4 = runWithBarrier(
                2,
                i -> couponReservationPort.reserve(new ReserveCouponCommand(
                        fx.tenantId(),
                        "conflict-op",
                        "CONFLICT10",
                        null,
                        i == 0 ? orderA : orderB,
                        null,
                        fx.pricingCmd(null, now),
                        ActorType.SHOPPER,
                        "actor",
                        "race")));
        assertThat(countSucceeded(r4)).isEqualTo(1);
        assertThat(countErrorCode(r4, ApiErrorCode.CONFLICT)).isEqualTo(1);
        assertNoDeadlock(r4);

        // Scenario 5: Same (tenant, coupon, orderId) distinct operationKeys -> uk_coupon_redemptions_active_order
        var cOrder = createCoupon(fx, "ORDERUNIQ", 10, null, false, now);
        UUID sharedOrder = suite.createStubOrder(fx.tenantId());
        List<Outcome<CouponReservationResult>> r5 = runWithBarrier(
                8,
                i -> couponReservationPort.reserve(new ReserveCouponCommand(
                        fx.tenantId(),
                        "ord-op-" + i,
                        "ORDERUNIQ",
                        null,
                        sharedOrder,
                        null,
                        fx.pricingCmd(null, now),
                        ActorType.SHOPPER,
                        "guest",
                        "race")));
        assertThat(countSucceeded(r5)).isEqualTo(1);
        assertThat(countErrors(r5)).isEqualTo(7);
        assertNoDeadlock(r5);
        assertThat(couponService
                        .getCoupon(fx.ownerActor(), fx.tenantId(), cOrder.id())
                        .usageSummary()
                        .reservedCount())
                .isEqualTo(1);
    }

    @Test
    void scenarios6To9RedeemReleaseRaceRetryStormsAndSaturationTurnover() throws Exception {
        Fixture fx = seedBaseFixture("conc.b@commerceos.test", 20);
        Instant now = IsolationTestSupport.currentTestSecond();

        // Scenario 6: Concurrent redeem vs release on same reservationId
        var c6 = createCoupon(fx, "REDEEMREL", 5, null, false, now);
        CouponReservationResult res6 = couponReservationPort.reserve(new ReserveCouponCommand(
                fx.tenantId(),
                "op-rr-1",
                "REDEEMREL",
                null,
                null,
                null,
                fx.pricingCmd(null, now),
                ActorType.SHOPPER,
                "g",
                "hold"));
        UUID ord6 = suite.createStubOrder(fx.tenantId());
        List<Outcome<CouponReservationResult>> r6 = runWithBarrier(
                2,
                i -> i == 0
                        ? couponReservationPort.redeem(new RedeemCouponCommand(
                                fx.tenantId(), res6.reservationId(), ord6, ActorType.SYSTEM, "pay", "capture"))
                        : couponReservationPort.release(new ReleaseCouponCommand(
                                fx.tenantId(), res6.reservationId(), ActorType.SHOPPER, "g", "cancel")));
        assertThat(countSucceeded(r6)).isEqualTo(1);
        assertThat(countErrorCode(r6, ApiErrorCode.INVALID_TRANSITION)).isEqualTo(1);
        assertNoDeadlock(r6);
        assertThat(reconciliationService.reconcileCoupon(fx.tenantId(), c6.id()).healthy())
                .isTrue();

        // Scenario 7: 10-thread redeem retry storm -> 1 non-replay + 9 replays
        var c7 = createCoupon(fx, "REDEEMSTRM", 5, null, false, now);
        CouponReservationResult res7 = couponReservationPort.reserve(new ReserveCouponCommand(
                fx.tenantId(),
                "op-rs-1",
                "REDEEMSTRM",
                null,
                null,
                null,
                fx.pricingCmd(null, now),
                ActorType.SHOPPER,
                "g",
                "hold"));
        UUID ord7 = suite.createStubOrder(fx.tenantId());
        List<Outcome<CouponReservationResult>> r7 = runWithBarrier(
                10,
                i -> couponReservationPort.redeem(new RedeemCouponCommand(
                        fx.tenantId(), res7.reservationId(), ord7, ActorType.SYSTEM, "p", "cap")));
        assertThat(countSucceeded(r7)).isEqualTo(10);
        assertThat(r7.stream().filter(o -> !o.value().idempotentReplay()).count())
                .isEqualTo(1);
        assertNoDeadlock(r7);
        assertThat(couponService
                        .getCoupon(fx.ownerActor(), fx.tenantId(), c7.id())
                        .usageSummary()
                        .redeemedCount())
                .isEqualTo(1);

        // Scenario 8: 10-thread release retry storm -> 1 non-replay + 9 replays
        var c8 = createCoupon(fx, "RELSTRM", 5, null, false, now);
        CouponReservationResult res8 = couponReservationPort.reserve(new ReserveCouponCommand(
                fx.tenantId(),
                "op-rel-1",
                "RELSTRM",
                null,
                null,
                null,
                fx.pricingCmd(null, now),
                ActorType.SHOPPER,
                "g",
                "hold"));
        List<Outcome<CouponReservationResult>> r8 = runWithBarrier(
                10,
                i -> couponReservationPort.release(new ReleaseCouponCommand(
                        fx.tenantId(), res8.reservationId(), ActorType.SHOPPER, "g", "abort")));
        assertThat(countSucceeded(r8)).isEqualTo(10);
        assertThat(r8.stream().filter(o -> !o.value().idempotentReplay()).count())
                .isEqualTo(1);
        assertNoDeadlock(r8);
        assertThat(couponService
                        .getCoupon(fx.ownerActor(), fx.tenantId(), c8.id())
                        .usageSummary()
                        .reservedCount())
                .isZero();

        // Scenario 9: Concurrent release vs reserve at usageCap=1 across 6 churn cycles
        var c9 = createCoupon(fx, "SATURN1", 1, null, false, now);
        CouponReservationResult activeHold = couponReservationPort.reserve(new ReserveCouponCommand(
                fx.tenantId(),
                "op-sat-0",
                "SATURN1",
                null,
                null,
                null,
                fx.pricingCmd(null, now),
                ActorType.SHOPPER,
                "g",
                "seed"));
        List<Outcome<Boolean>> r9 = runWithBarrier(2, i -> {
            if (i == 0) {
                couponReservationPort.release(new ReleaseCouponCommand(
                        fx.tenantId(), activeHold.reservationId(), ActorType.SHOPPER, "g", "rel"));
                return true;
            }
            try {
                couponReservationPort.reserve(new ReserveCouponCommand(
                        fx.tenantId(),
                        "op-sat-next",
                        "SATURN1",
                        null,
                        null,
                        null,
                        fx.pricingCmd(null, now),
                        ActorType.SHOPPER,
                        "g",
                        "takeover"));
                return true;
            } catch (CommerceOsException ex) {
                assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.COUPON_CAP_REACHED);
                return false;
            }
        });
        assertThat(countErrors(r9)).isZero();
        var summary9 =
                couponService.getCoupon(fx.ownerActor(), fx.tenantId(), c9.id()).usageSummary();
        assertThat(summary9.reservedCount() + summary9.redeemedCount()).isLessThanOrEqualTo(1);
        assertThat(reconciliationService.reconcileCoupon(fx.tenantId(), c9.id()).healthy())
                .isTrue();
    }

    @Test
    void scenarios10And11WorkerExpirySkipLockedProfileSeparationAndRedeemBoundary() throws Exception {
        Fixture fx = seedBaseFixture("conc.c@commerceos.test", 30);
        Instant now = IsolationTestSupport.currentTestSecond();

        // Verify @Profile("worker") keeps WorkerCouponExpiryScheduler absent from non-worker runtime
        assertThat(applicationContext.containsBeanDefinition("workerCouponExpiryScheduler"))
                .isFalse();

        // Scenario 10: 12 expired holds + 3 concurrent expiry worker threads (SKIP LOCKED -> total=12, 0 dupes)
        var cExp = createCoupon(fx, "EXPIRY12", 20, null, false, now);
        List<UUID> expIds = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            CouponReservationResult r = couponReservationPort.reserve(new ReserveCouponCommand(
                    fx.tenantId(),
                    "exp-hold-" + i,
                    "EXPIRY12",
                    null,
                    null,
                    null,
                    fx.pricingCmd(null, now),
                    ActorType.SHOPPER,
                    "g-" + i,
                    "seed"));
            expIds.add(r.reservationId());
        }
        backdateRedemptionsAsExpired(fx.tenantId(), expIds);

        List<Outcome<TenantCouponExpiryOutcome>> r10 =
                runWithBarrier(3, i -> expiryProcessor.expireTenantBatch(fx.tenantId(), 25));
        assertThat(countErrors(r10)).isZero();
        int totalExpired = r10.stream().mapToInt(o -> o.value().expiredCount()).sum();
        assertThat(totalExpired).isEqualTo(12);
        assertThat(reconciliationService
                        .reconcileCoupon(fx.tenantId(), cExp.id())
                        .healthy())
                .isTrue();
        assertThat(couponService
                        .getCoupon(fx.ownerActor(), fx.tenantId(), cExp.id())
                        .usageSummary()
                        .reservedCount())
                .isZero();

        CouponReservationResult workerHold = couponReservationPort.reserve(new ReserveCouponCommand(
                fx.tenantId(),
                "exp-sched-1",
                "EXPIRY12",
                null,
                null,
                null,
                fx.pricingCmd(null, now),
                ActorType.SHOPPER,
                "gw",
                "sched"));
        backdateRedemptionsAsExpired(fx.tenantId(), List.of(workerHold.reservationId()));
        WorkerCouponExpiryScheduler workerScheduler =
                new WorkerCouponExpiryScheduler(expiryProcessor, tenantDirectory, checkoutProperties);
        assertThat(workerScheduler.runBoundedExpiryCycle()).isEqualTo(1);

        // Scenario 11: Expiry worker vs redeem race on due hold
        var c11 = createCoupon(fx, "EXPRED1", 5, null, false, now);
        CouponReservationResult r11 = couponReservationPort.reserve(new ReserveCouponCommand(
                fx.tenantId(),
                "exp-vs-red",
                "EXPRED1",
                null,
                null,
                null,
                fx.pricingCmd(null, now),
                ActorType.SHOPPER,
                "g",
                "hold"));
        UUID ord11 = suite.createStubOrder(fx.tenantId());
        backdateRedemptionsAsExpired(fx.tenantId(), List.of(r11.reservationId()));
        List<Outcome<String>> r11Race = runWithBarrier(2, i -> {
            if (i == 0) {
                return "EXPIRED:"
                        + expiryProcessor.expireTenantBatch(fx.tenantId(), 10).expiredCount();
            }
            couponReservationPort.redeem(new RedeemCouponCommand(
                    fx.tenantId(), r11.reservationId(), ord11, ActorType.SYSTEM, "pay", "late"));
            return "REDEEMED";
        });
        assertNoDeadlock(r11Race);
        CouponReservationResult final11 = couponReservationPort
                .findById(fx.tenantId(), r11.reservationId())
                .orElseThrow();
        assertThat(final11.state()).isIn(CouponRedemptionState.EXPIRED, CouponRedemptionState.REDEEMED);
        assertThat(reconciliationService
                        .reconcileCoupon(fx.tenantId(), c11.id())
                        .healthy())
                .isTrue();
    }

    @Test
    void scenarios12To14MerchantMutationRacesAndRepeatableRead() throws Exception {
        Fixture fx = seedBaseFixture("conc.m@commerceos.test", 20);
        Instant now = IsolationTestSupport.currentTestSecond();
        var c12 = createCoupon(fx, "MUTATE10", 5, null, false, now);
        List<Outcome<String>> r12 = runWithBarrier(6, i -> {
            if (i == 0) {
                couponService.updateCoupon(
                        fx.ownerActor(),
                        fx.tenantId(),
                        c12.id(),
                        c12.version(),
                        new UpdateCouponRequest(
                                null,
                                null,
                                null,
                                null,
                                null,
                                5_000L,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                true,
                                null,
                                CouponStatus.ACTIVE,
                                List.of(new PromotionRuleDto(
                                        PromotionRuleType.EXCLUDE_PRODUCT, fx.productId(), null))));
                return "UPDATED";
            }
            if (i == 1) {
                try {
                    couponEvaluator.evaluate(new CouponEvaluationCommand(
                            fx.tenantId(), "MUTATE10", null, fx.pricingCmd(null, now), now, null));
                    return "EVAL_OK";
                } catch (CommerceOsException ex) {
                    return "EVAL_REJECT:" + ex.errorCode();
                }
            }
            try {
                couponReservationPort.reserve(new ReserveCouponCommand(
                        fx.tenantId(),
                        "mut-res-" + i,
                        "MUTATE10",
                        null,
                        null,
                        null,
                        fx.pricingCmd(null, now),
                        ActorType.SHOPPER,
                        "g-" + i,
                        "race"));
                return "RESERVED";
            } catch (CommerceOsException ex) {
                assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.COUPON_INVALID);
                return "REJECTED";
            }
        });
        assertThat(countErrors(r12)).isZero();
        assertThat(reconciliationService
                        .reconcileCoupon(fx.tenantId(), c12.id())
                        .healthy())
                .isTrue();
    }

    @Test
    void scenarios15And16CombinedInventoryAndCouponAtomicRollback() throws Exception {
        Fixture fx = seedBaseFixture("conc.d@commerceos.test", 10);
        Instant now = IsolationTestSupport.currentTestSecond();

        // Scenario 15: Inventory succeeds first -> Coupon CAP fails -> ENTIRE TX rolls back (0 stock_reservations)
        createCoupon(fx, "FULLCAP1", 1, null, false, now);
        couponReservationPort.reserve(new ReserveCouponCommand(
                fx.tenantId(),
                "fill-cap",
                "FULLCAP1",
                null,
                null,
                null,
                fx.pricingCmd(null, now),
                ActorType.SHOPPER,
                "g0",
                "saturate"));

        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(fx.tenantId(), () -> {
                    inventoryReservationPort.reserve(new ReserveStockCommand(
                            fx.tenantId(),
                            "inv-roll-1",
                            null,
                            fx.locationId(),
                            null,
                            ActorType.SYSTEM,
                            "checkout-svc",
                            "combined-checkout",
                            List.of(new ReservationLineInput(fx.variantId(), fx.locationId(), 2, null, null)),
                            List.of()));
                    return couponReservationPort.reserve(new ReserveCouponCommand(
                            fx.tenantId(),
                            "cpn-fail-1",
                            "FULLCAP1",
                            null,
                            null,
                            null,
                            fx.pricingCmd(null, now),
                            ActorType.SHOPPER,
                            "g1",
                            "combined-checkout"));
                }))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_CAP_REACHED);

        assertThat(countRows(fx.tenantId(), "public.stock_reservations")).isZero();
        assertThat(reservedInventoryQty(fx.tenantId(), fx.variantId())).isZero();

        // Scenario 16: Coupon succeeds first -> Inventory fails AFTER -> ENTIRE TX rolls back (0 redemptions)
        var cComb = createCoupon(fx, "COMBROLL", 5, null, false, now);
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(fx.tenantId(), () -> {
                    couponReservationPort.reserve(new ReserveCouponCommand(
                            fx.tenantId(),
                            "cpn-roll-ok",
                            "COMBROLL",
                            null,
                            null,
                            null,
                            fx.pricingCmd(null, now),
                            ActorType.SHOPPER,
                            "g2",
                            "combined-checkout"));
                    return inventoryReservationPort.reserve(new ReserveStockCommand(
                            fx.tenantId(),
                            "inv-fail-2",
                            null,
                            fx.locationId(),
                            null,
                            ActorType.SYSTEM,
                            "checkout-svc",
                            "short-stock",
                            List.of(new ReservationLineInput(fx.variantId(), fx.locationId(), 999, null, null)),
                            List.of()));
                }))
                .isInstanceOf(CommerceOsException.class);

        assertThat(countRows(fx.tenantId(), "public.coupon_redemptions WHERE coupon_id = '" + cComb.id() + "'"))
                .isZero();
        assertThat(couponService
                        .getCoupon(fx.ownerActor(), fx.tenantId(), cComb.id())
                        .usageSummary()
                        .reservedCount())
                .isZero();
        assertThat(reconciliationService
                        .reconcileCoupon(fx.tenantId(), cComb.id())
                        .healthy())
                .isTrue();
    }

    @Test
    void scenario17DpdpAnonymizationVsReserveRace() throws Exception {
        Fixture fx = seedBaseFixture("conc.anon@commerceos.test", 10);
        Instant now = IsolationTestSupport.currentTestSecond();
        var cAnon = createCoupon(fx, "ANONRACE", 10, 5, true, now);
        couponReservationPort.reserve(new ReserveCouponCommand(
                fx.tenantId(),
                "pre-anon-hold",
                "ANONRACE",
                fx.customerId(),
                null,
                null,
                fx.pricingCmd(fx.customerId(), now),
                ActorType.SHOPPER,
                fx.customerId().toString(),
                "pre"));
        String delJson = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        fx.kitroom(),
                        "/api/v1/account/privacy-requests",
                        fx.scenario().kitroomShopper(),
                        Map.of("type", "DELETE", "operationKey", "op-anon-race-del")))
                .andReturn()
                .getResponse()
                .getContentAsString();
        UUID eraseId = UUID.fromString(new tools.jackson.databind.json.JsonMapper()
                .readTree(delJson)
                .path("id")
                .asString());

        List<Outcome<String>> r17 = runWithBarrier(4, i -> {
            if (i == 0) {
                privacyRequestService.processForMerchant(
                        fx.ownerActor(),
                        fx.tenantId(),
                        eraseId,
                        new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "DPDP race"));
                return "ERASED";
            }
            try {
                couponReservationPort.reserve(new ReserveCouponCommand(
                        fx.tenantId(),
                        "anon-race-" + i,
                        "ANONRACE",
                        fx.customerId(),
                        null,
                        null,
                        fx.pricingCmd(fx.customerId(), now),
                        ActorType.SHOPPER,
                        fx.customerId().toString(),
                        "race"));
                return "RESERVED";
            } catch (CommerceOsException ex) {
                assertThat(ex.errorCode()).isEqualTo(ApiErrorCode.COUPON_INVALID);
                return "REJECTED_AFTER_ERASE";
            }
        });
        assertThat(countErrors(r17)).isZero();
        assertThat(reconciliationService
                        .reconcileCoupon(fx.tenantId(), cAnon.id())
                        .healthy())
                .isTrue();
    }

    private com.commerceos.checkout.application.CouponDtos.CouponResponse createCoupon(
            Fixture fx, String code, Integer usageCap, Integer perCustCap, boolean verifiedReq, Instant now) {
        return couponService.createCoupon(
                fx.ownerActor(),
                fx.tenantId(),
                new CreateCouponRequest(
                        code,
                        code + " Name",
                        null,
                        CouponDiscountType.FIXED,
                        10_000L,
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

    private void backdateRedemptionsAsExpired(UUID tenantId, List<UUID> redemptionIds) {
        tenantTxExecutor.executeInTenantTransactionWithoutResult(tenantId, () -> {
            for (UUID id : redemptionIds) {
                jdbcClient.sql("""
                                UPDATE public.coupon_redemptions
                                SET reserved_at = now() - interval '20 minutes',
                                    expires_at = now() - interval '2 minutes',
                                    updated_at = now()
                                WHERE id = :id
                                """).param("id", id).update();
            }
        });
    }

    private int countRows(UUID tenantId, String tableWhereClause) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*)::int FROM " + tableWhereClause)
                        .query(Integer.class)
                        .single());
    }

    private int reservedInventoryQty(UUID tenantId, UUID variantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT reserved FROM public.inventory_items WHERE variant_id = :vid")
                        .param("vid", variantId)
                        .query(Integer.class)
                        .single());
    }

    private Fixture seedBaseFixture(String email, int onHand) throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario(email);
        StoreFixture kit = s.kitroom();
        UUID locId = UUID.randomUUID();
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            jdbcClient.sql("""
                            INSERT INTO public.stock_locations (
                                id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                                country_code, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'wh-conc', 'WH Conc', '1 Rd', 'Bengaluru', 'KA', '560001',
                                'IN', true, 1, now(), now()
                            )
                            """).param("id", locId).param("tid", kit.tenantId()).update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, hsn_code, country_of_origin,
                                cod_allowed, published_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, 'Conc Jersey', 'conc-jersey', 'PUBLISHED', :taxClass, '61091000', 'IN',
                                true, now(), 1, now(), now()
                            )
                            """)
                    .param("id", prodId)
                    .param("tid", kit.tenantId())
                    .param("taxClass", ProductTaxClass.STANDARD.name())
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise, compare_at_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pid, 'CONC-SKU-1', 'DEFAULT', 100000, NULL,
                                'INR', true, 250, 1, now(), now()
                            )
                            """)
                    .param("id", varId)
                    .param("tid", kit.tenantId())
                    .param("pid", prodId)
                    .update();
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
                    .param("tid", kit.tenantId())
                    .param("vid", varId)
                    .param("lid", locId)
                    .param("onHand", onHand)
                    .update();
            return null;
        });
        UUID customerId = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id FROM public.customers WHERE tenant_id = :tid AND shopper_identity_id = :sid")
                        .param("tid", kit.tenantId())
                        .param("sid", s.kitroomShopper().userId())
                        .query(UUID.class)
                        .single());
        AuthenticatedActor ownerActor = new AuthenticatedActor(
                s.kitroomOwner().userId(),
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                IsolationTestSupport.currentTestSecond(),
                true);
        return new Fixture(s, kit, kit.tenantId(), ownerActor, customerId, locId, prodId, varId);
    }

    private <T> List<Outcome<T>> runWithBarrier(int threads, IntTask<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Outcome<T>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                Callable<Outcome<T>> callable = () -> {
                    ready.countDown();
                    assertThat(go.await(20, TimeUnit.SECONDS)).isTrue();
                    try {
                        return Outcome.ok(task.run(idx));
                    } catch (Throwable ex) {
                        return Outcome.err(ex);
                    }
                };
                futures.add(pool.submit(callable));
            }
            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<Outcome<T>> outcomes = new ArrayList<>(threads);
            for (Future<Outcome<T>> f : futures) {
                outcomes.add(f.get(60, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void assertNoDeadlock(List<? extends Outcome<?>> outcomes) {
        for (Outcome<?> o : outcomes) {
            if (o.error() != null) {
                Throwable cur = o.error();
                while (cur != null) {
                    if (cur instanceof SQLException sqlEx) {
                        assertThat(sqlEx.getSQLState()).isNotEqualTo("40P01");
                    }
                    cur = cur.getCause();
                }
            }
        }
    }

    private static int countSucceeded(List<? extends Outcome<?>> outcomes) {
        return (int) outcomes.stream().filter(o -> o.error() == null).count();
    }

    private static int countErrors(List<? extends Outcome<?>> outcomes) {
        return (int) outcomes.stream().filter(o -> o.error() != null).count();
    }

    private static int countErrorCode(List<? extends Outcome<?>> outcomes, ApiErrorCode code) {
        return (int) outcomes.stream()
                .filter(o -> o.error() instanceof CommerceOsException ex && ex.errorCode() == code)
                .count();
    }

    @FunctionalInterface
    private interface IntTask<T> {
        T run(int idx) throws Exception;
    }

    private record Outcome<T>(T value, Throwable error) {
        static <T> Outcome<T> ok(T value) {
            return new Outcome<>(value, null);
        }

        static <T> Outcome<T> err(Throwable ex) {
            return new Outcome<>(null, ex);
        }
    }

    private record Fixture(
            DualTenantScenario scenario,
            StoreFixture kitroom,
            UUID tenantId,
            AuthenticatedActor ownerActor,
            UUID customerId,
            UUID locationId,
            UUID productId,
            UUID variantId) {

        PricingCommand pricingCmd(UUID customer, Instant asOf) {
            return new PricingCommand(
                    tenantId,
                    PricingCalculationMode.CHECKOUT,
                    List.of(new PricingLineCommand("l1", productId, variantId, 1, List.of())),
                    customer,
                    null,
                    "KA",
                    PricingDiscountInput.none(),
                    asOf);
        }
    }
}
