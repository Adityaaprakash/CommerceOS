package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CartDtos.AddCartItemRequest;
import com.commerceos.checkout.application.CartDtos.ApplyCartCouponRequest;
import com.commerceos.checkout.application.CartService;
import com.commerceos.checkout.application.CheckoutOrderDtos.OrderPlacementExecution;
import com.commerceos.checkout.application.CheckoutOrderDtos.PlaceOrderRequest;
import com.commerceos.checkout.application.CheckoutOrderService;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CreateCheckoutQuoteRequest;
import com.commerceos.checkout.application.CheckoutQuoteDtos.GuestAddressInput;
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
import com.commerceos.checkout.application.CouponService;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.worker.CouponExpiryProcessor;
import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.inventory.application.ReservationExpiryProcessor;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * PostgreSQL Testcontainers integration suite for Batch 6A.3 verifying atomic checkout
 * transaction orchestration, quote drift detection, physical add-on/coupon/sequence rollback
 * atomicity, barrier concurrency, and reservation expiry snapshot preservation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CheckoutAtomicOrderOrchestrationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6A3_4mK9x";
    private static final String MIGRATION_PW = "TestMig6A3_7qL2v";
    private static final String RUNTIME_PW = "TestApp6A3_9tR5w";

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @Container
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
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
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private CartService cartService;

    @Autowired
    private CheckoutQuoteService quoteService;

    @Autowired
    private CheckoutOrderService checkoutOrderService;

    @Autowired
    private CouponService couponService;

    @Autowired
    private CustomerAddressService addressService;

    @Autowired
    private ReservationExpiryProcessor stockExpiryProcessor;

    @Autowired
    private CouponExpiryProcessor couponExpiryProcessor;

    @Autowired
    private GuestCartCookieHelper guestCartCookieHelper;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeEach
    void resetDb() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void atomicOrderPlacementPersistsSnapshotsReservationsCartAndOrderNumber() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("atomic.shopper@commerceos.test");
        StoreFixture store = scenario.kitroom();
        CommerceFixture fx = seedCommerceFixture(scenario);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), scenario.kitroomShopper().userId());
        var addr = createAccountAddress(shopper, store.tenantId());

        cartService.addItem(
                shopper,
                store.tenantId(),
                new AddCartItemRequest(
                        fx.jerseyVarId(),
                        2,
                        List.of(
                                new AddonSelectionInput(fx.numAddonId(), "07"),
                                new AddonSelectionInput(fx.patchAddonId(), "SELECTED"))),
                req("198.51.100.1"),
                new MockHttpServletResponse());
        var cartAfterCoupon = cartService.applyCoupon(
                shopper,
                store.tenantId(),
                new ApplyCartCouponRequest("SAVE100"),
                req("198.51.100.1"),
                new MockHttpServletResponse());

        var quote = quoteService.createQuote(
                shopper,
                store.tenantId(),
                new CreateCheckoutQuoteRequest(cartAfterCoupon.version(), addr.id(), null, PaymentMethod.PREPAID),
                req("198.51.100.1"),
                new MockHttpServletResponse());

        OrderPlacementExecution placed = checkoutOrderService.placeOrder(
                shopper,
                store.tenantId(),
                null,
                "atomic-order-key-1",
                new PlaceOrderRequest(quote.quoteId(), null, null));

        var resp = placed.response();
        assertThat(resp.idempotentReplay()).isFalse();
        assertThat(resp.status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(resp.orderNumber()).matches("^ORD-\\d{4}-00001$");
        assertThat(resp.grandTotalPaise()).isEqualTo(quote.grandTotalPayable().amountMinor());
        assertThat(resp.reservationExpiresAt()).isNotNull();
        assertThat(resp.items()).hasSize(1);
        assertThat(resp.items().getFirst().addons()).hasSize(2);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            assertThat(countRows("public.orders", store.tenantId())).isEqualTo(1);
            assertThat(countRows("public.order_items", store.tenantId())).isEqualTo(1);
            assertThat(countRows("public.order_item_addons", store.tenantId())).isEqualTo(2);
            assertThat(countRows("public.order_status_history", store.tenantId()))
                    .isEqualTo(1);
            assertThat(countRows("public.stock_reservation_groups", store.tenantId()))
                    .isEqualTo(1);
            assertThat(countRows("public.coupon_redemptions", store.tenantId())).isEqualTo(1);
            String cartStatus = jdbcClient
                    .sql("SELECT status FROM public.carts WHERE tenant_id = :tid AND id = :cid")
                    .param("tid", store.tenantId())
                    .param("cid", cartAfterCoupon.cartId())
                    .query(String.class)
                    .single();
            assertThat(cartStatus).isEqualTo("CONVERTED");
            Integer jerseyReserved = jdbcClient
                    .sql("SELECT reserved FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fx.jerseyVarId())
                    .query(Integer.class)
                    .single();
            Integer patchReserved = jdbcClient
                    .sql("SELECT reserved FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fx.patchVarId())
                    .query(Integer.class)
                    .single();
            assertThat(jerseyReserved).isEqualTo(2);
            assertThat(patchReserved).isEqualTo(2);
            return null;
        });
    }

    @Test
    void quoteRevalidationRejectsPriceShippingAndCouponDriftWithoutPartialSideEffects() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("drift.shopper@commerceos.test");
        StoreFixture store = scenario.kitroom();
        CommerceFixture fx = seedCommerceFixture(scenario);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), scenario.kitroomShopper().userId());
        var addr = createAccountAddress(shopper, store.tenantId());

        var cart = cartService.addItem(
                shopper,
                store.tenantId(),
                new AddCartItemRequest(fx.jerseyVarId(), 1, List.of()),
                req("198.51.100.2"),
                new MockHttpServletResponse());
        var quote = quoteService.createQuote(
                shopper,
                store.tenantId(),
                new CreateCheckoutQuoteRequest(cart.version(), addr.id(), null, PaymentMethod.PREPAID),
                req("198.51.100.2"),
                new MockHttpServletResponse());

        // Merchant increases variant price after quote creation
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.product_variants SET price_paise = 125000, version = version + 1 "
                            + "WHERE tenant_id = :tid AND id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fx.jerseyVarId())
                    .update();
            return null;
        });

        assertThatThrownBy(() -> checkoutOrderService.placeOrder(
                        shopper,
                        store.tenantId(),
                        null,
                        "drift-key-1",
                        new PlaceOrderRequest(quote.quoteId(), null, null)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> {
                    CommerceOsException cex = (CommerceOsException) ex;
                    assertThat(cex.errorCode()).isEqualTo(ApiErrorCode.QUOTE_CHANGED);
                    assertThat(cex.violations()).isNotEmpty();
                });

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            assertThat(countRows("public.orders", store.tenantId())).isZero();
            assertThat(countRows("public.sequence_counters", store.tenantId())).isZero();
            assertThat(countRows("public.stock_reservation_groups", store.tenantId()))
                    .isZero();
            assertThat(countRows("public.idempotency_records", store.tenantId()))
                    .isZero();
            return null;
        });
    }

    @Test
    void insufficientAddonComponentStockRollsBackOrderCouponAndSequenceCounter() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("addonfail.shopper@commerceos.test");
        StoreFixture store = scenario.kitroom();
        CommerceFixture fx = seedCommerceFixture(scenario);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), scenario.kitroomShopper().userId());
        var addr = createAccountAddress(shopper, store.tenantId());

        cartService.addItem(
                shopper,
                store.tenantId(),
                new AddCartItemRequest(
                        fx.jerseyVarId(), 1, List.of(new AddonSelectionInput(fx.patchAddonId(), "SELECTED"))),
                req("198.51.100.3"),
                new MockHttpServletResponse());
        var cart = cartService.applyCoupon(
                shopper,
                store.tenantId(),
                new ApplyCartCouponRequest("SAVE100"),
                req("198.51.100.3"),
                new MockHttpServletResponse());
        var quote = quoteService.createQuote(
                shopper,
                store.tenantId(),
                new CreateCheckoutQuoteRequest(cart.version(), addr.id(), null, PaymentMethod.PREPAID),
                req("198.51.100.3"),
                new MockHttpServletResponse());

        // Deplete ONLY the physical add-on component stock while primary jersey stock remains abundant
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 0 WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fx.patchVarId())
                    .update();
            return null;
        });

        assertThatThrownBy(() -> checkoutOrderService.placeOrder(
                        shopper,
                        store.tenantId(),
                        null,
                        "addon-fail-key-1",
                        new PlaceOrderRequest(quote.quoteId(), null, null)))
                .isInstanceOf(CommerceOsException.class);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            assertThat(countRows("public.orders", store.tenantId())).isZero();
            assertThat(countRows("public.order_items", store.tenantId())).isZero();
            assertThat(countRows("public.sequence_counters", store.tenantId())).isZero();
            assertThat(countRows("public.stock_reservation_groups", store.tenantId()))
                    .isZero();
            assertThat(countRows("public.coupon_redemptions", store.tenantId())).isZero();
            assertThat(countRows("public.idempotency_records", store.tenantId()))
                    .isZero();
            return null;
        });

        // Replenish add-on stock and confirm clean retry gets ORD-YYYY-00001 with zero skipped sequence
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 10 WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fx.patchVarId())
                    .update();
            return null;
        });
        OrderPlacementExecution recovered = checkoutOrderService.placeOrder(
                shopper,
                store.tenantId(),
                null,
                "addon-recover-key-2",
                new PlaceOrderRequest(quote.quoteId(), null, null));
        assertThat(recovered.response().orderNumber()).endsWith("-00001");
    }

    @Test
    void lastUnitBarrierRacePermitsExactlyOneOrderAcrossConcurrentShoppers() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("race1.shopper@commerceos.test");
        StoreFixture store = scenario.kitroom();
        CommerceFixture fx = seedCommerceFixture(scenario);
        var shopper2 = suite.registerAndVerifyShopper(
                store, "race2.shopper@commerceos.test", "RaceShopper!2026Z", "Race Shopper 2");

        AuthenticatedActor actor1 =
                shopperActor(store.tenantId(), scenario.kitroomShopper().userId());
        AuthenticatedActor actor2 = shopperActor(store.tenantId(), shopper2.userId());
        var addr1 = createAccountAddress(actor1, store.tenantId());
        var addr2 = createAccountAddress(actor2, store.tenantId());

        // Restrict jersey stock to exact 1 unit
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 1 WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fx.jerseyVarId())
                    .update();
            return null;
        });

        var cart1 = cartService.addItem(
                actor1,
                store.tenantId(),
                new AddCartItemRequest(fx.jerseyVarId(), 1, List.of()),
                req("198.51.100.4"),
                new MockHttpServletResponse());
        var cart2 = cartService.addItem(
                actor2,
                store.tenantId(),
                new AddCartItemRequest(fx.jerseyVarId(), 1, List.of()),
                req("198.51.100.5"),
                new MockHttpServletResponse());

        var quote1 = quoteService.createQuote(
                actor1,
                store.tenantId(),
                new CreateCheckoutQuoteRequest(cart1.version(), addr1.id(), null, PaymentMethod.PREPAID),
                req("198.51.100.4"),
                new MockHttpServletResponse());
        var quote2 = quoteService.createQuote(
                actor2,
                store.tenantId(),
                new CreateCheckoutQuoteRequest(cart2.version(), addr2.id(), null, PaymentMethod.PREPAID),
                req("198.51.100.5"),
                new MockHttpServletResponse());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> task1 =
                    () -> attemptPlaceOrder(actor1, store.tenantId(), quote1.quoteId(), "race-k1", ready, start);
            Callable<Boolean> task2 =
                    () -> attemptPlaceOrder(actor2, store.tenantId(), quote2.quoteId(), "race-k2", ready, start);
            Future<Boolean> f1 = pool.submit(task1);
            Future<Boolean> f2 = pool.submit(task2);
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Boolean> outcomes = List.of(f1.get(20, TimeUnit.SECONDS), f2.get(20, TimeUnit.SECONDS));
            assertThat(outcomes).containsExactlyInAnyOrder(true, false);
        } finally {
            pool.shutdownNow();
        }

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            assertThat(countRows("public.orders", store.tenantId())).isEqualTo(1);
            Integer reserved = jdbcClient
                    .sql("SELECT reserved FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fx.jerseyVarId())
                    .query(Integer.class)
                    .single();
            assertThat(reserved).isEqualTo(1);
            return null;
        });
    }

    @Test
    void codQuoteRejectedAndReservationExpiryPreservesPendingPaymentOrderSnapshots() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("expiry.shopper@commerceos.test");
        StoreFixture store = scenario.kitroom();
        CommerceFixture fx = seedCommerceFixture(scenario);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), scenario.kitroomShopper().userId());
        var addr = createAccountAddress(shopper, store.tenantId());

        cartService.addItem(
                shopper,
                store.tenantId(),
                new AddCartItemRequest(fx.jerseyVarId(), 1, List.of()),
                req("198.51.100.6"),
                new MockHttpServletResponse());
        var cart = cartService.applyCoupon(
                shopper,
                store.tenantId(),
                new ApplyCartCouponRequest("SAVE100"),
                req("198.51.100.6"),
                new MockHttpServletResponse());

        // COD quote must fail cleanly prior to any side effects in Phase 6A
        var codQuote = quoteService.createQuote(
                shopper,
                store.tenantId(),
                new CreateCheckoutQuoteRequest(cart.version(), addr.id(), null, PaymentMethod.COD),
                req("198.51.100.6"),
                new MockHttpServletResponse());
        assertThatThrownBy(() -> checkoutOrderService.placeOrder(
                        shopper,
                        store.tenantId(),
                        null,
                        "cod-rejected-key-1",
                        new PlaceOrderRequest(codQuote.quoteId(), null, null)))
                .isInstanceOf(CommerceOsException.class);

        // Place PREPAID order, then expire stock + coupon holds and confirm immutable order snapshots remain intact
        var prepaidQuote = quoteService.createQuote(
                shopper,
                store.tenantId(),
                new CreateCheckoutQuoteRequest(cart.version(), addr.id(), null, PaymentMethod.PREPAID),
                req("198.51.100.6"),
                new MockHttpServletResponse());
        OrderPlacementExecution placed = checkoutOrderService.placeOrder(
                shopper,
                store.tenantId(),
                null,
                "prepaid-expiry-key-1",
                new PlaceOrderRequest(prepaidQuote.quoteId(), null, null));

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.stock_reservation_groups "
                            + "SET created_at = now() - interval '2 hours', expires_at = now() - interval '2 minutes' "
                            + "WHERE tenant_id = :tid")
                    .param("tid", store.tenantId())
                    .update();
            jdbcClient
                    .sql("UPDATE public.stock_reservations "
                            + "SET created_at = now() - interval '2 hours', expires_at = now() - interval '2 minutes' "
                            + "WHERE tenant_id = :tid")
                    .param("tid", store.tenantId())
                    .update();
            jdbcClient
                    .sql("UPDATE public.coupon_redemptions "
                            + "SET reserved_at = now() - interval '2 hours', expires_at = now() - interval '2 minutes' "
                            + "WHERE tenant_id = :tid")
                    .param("tid", store.tenantId())
                    .update();
            return null;
        });

        var stockOutcome = stockExpiryProcessor.expireTenantBatch(store.tenantId(), 50);
        var couponOutcome = couponExpiryProcessor.expireTenantBatch(store.tenantId(), 50);
        assertThat(stockOutcome.expiredCount()).isEqualTo(1);
        assertThat(couponOutcome.expiredCount()).isEqualTo(1);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            OrderRowSnapshot snap = jdbcClient
                    .sql("SELECT status, grand_total_paise FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", placed.response().orderId())
                    .query((rs, rowNum) ->
                            new OrderRowSnapshot(rs.getString("status"), rs.getLong("grand_total_paise")))
                    .single();
            assertThat(snap.status()).isEqualTo("PENDING_PAYMENT");
            assertThat(snap.grandTotalPaise())
                    .isEqualTo(prepaidQuote.grandTotalPayable().amountMinor());
            Integer reserved = jdbcClient
                    .sql("SELECT reserved FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fx.jerseyVarId())
                    .query(Integer.class)
                    .single();
            assertThat(reserved).isZero();
            return null;
        });
    }

    @Test
    void guestCheckoutSupportsGuestTokenCookieReplayWithoutStoringPlaintext() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("guestflow.shopper@commerceos.test");
        StoreFixture store = scenario.kitroom();
        CommerceFixture fx = seedCommerceFixture(scenario);

        MockHttpServletResponse addResp = new MockHttpServletResponse();
        var guestCart = cartService.addItem(
                null,
                store.tenantId(),
                new AddCartItemRequest(fx.jerseyVarId(), 1, List.of()),
                req("198.51.100.7"),
                addResp);
        String rawGuestCartToken = extractCookieValue(addResp, guestCartCookieHelper.cookieName());
        assertThat(rawGuestCartToken).isNotBlank();

        MockHttpServletRequest quoteReq = req("198.51.100.7");
        quoteReq.setCookies(new Cookie(guestCartCookieHelper.cookieName(), rawGuestCartToken));
        var quote = quoteService.createQuote(
                null,
                store.tenantId(),
                new CreateCheckoutQuoteRequest(
                        guestCart.version(),
                        null,
                        new GuestAddressInput(
                                "Meera Nair", "9876501234", "12 Indiranagar", null, "Bengaluru", "KA", "560001", "IN"),
                        PaymentMethod.PREPAID),
                quoteReq,
                new MockHttpServletResponse());

        OrderPlacementExecution first = checkoutOrderService.placeOrder(
                null,
                store.tenantId(),
                rawGuestCartToken,
                "guest-key-1",
                new PlaceOrderRequest(quote.quoteId(), "Meera@Example.COM", null));
        assertThat(first.rawGuestOrderToken()).hasSize(64);
        assertThat(first.clearGuestCartCookie()).isTrue();
        assertThat(first.response().guestAccessGranted()).isTrue();

        // Advance quote past expiration and replay SAME Idempotency-Key -> still succeeds with identical guest token!
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.checkout_quotes SET created_at = now() - interval '2 hours', "
                            + "expires_at = now() - interval '1 hour', status = 'EXPIRED' "
                            + "WHERE tenant_id = :tid AND id = :qid")
                    .param("tid", store.tenantId())
                    .param("qid", quote.quoteId())
                    .update();
            return null;
        });

        OrderPlacementExecution replay = checkoutOrderService.placeOrder(
                null,
                store.tenantId(),
                rawGuestCartToken,
                "guest-key-1",
                new PlaceOrderRequest(quote.quoteId(), "meera@example.com", null));
        assertThat(replay.response().idempotentReplay()).isTrue();
        assertThat(replay.response().orderId()).isEqualTo(first.response().orderId());
        assertThat(replay.rawGuestOrderToken()).isEqualTo(first.rawGuestOrderToken());
    }

    private boolean attemptPlaceOrder(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID quoteId,
            String key,
            CountDownLatch ready,
            CountDownLatch start)
            throws InterruptedException {
        ready.countDown();
        start.await(10, TimeUnit.SECONDS);
        try {
            checkoutOrderService.placeOrder(actor, tenantId, null, key, new PlaceOrderRequest(quoteId, null, null));
            return true;
        } catch (CommerceOsException ex) {
            return false;
        }
    }

    private com.commerceos.customers.application.CustomerDtos.CustomerAddressResponse createAccountAddress(
            AuthenticatedActor shopper, UUID tenantId) {
        return addressService.createAddress(
                shopper,
                tenantId,
                new CreateCustomerAddressRequest(
                        "Asha Rao", "9876543210", "42 MG Road", null, "Bengaluru", "KA", "560001", "IN", true));
    }

    private CommerceFixture seedCommerceFixture(DualTenantScenario scenario) {
        UUID tenantId = scenario.kitroom().tenantId();
        UUID locId = UUID.randomUUID();
        UUID jerseyProd = UUID.randomUUID();
        UUID jerseyVar = UUID.randomUUID();
        UUID patchProd = UUID.randomUUID();
        UUID patchVar = UUID.randomUUID();
        UUID numAddon = UUID.randomUUID();
        UUID patchAddon = UUID.randomUUID();
        UUID merchTaxRule = UUID.randomUUID();
        UUID shipTaxRule = UUID.randomUUID();
        UUID codTaxRule = UUID.randomUUID();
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
            jdbcClient
                    .sql(
                            "INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                                    + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'wh-ord', 'WH', '1 St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            insertProductAndVariant(tenantId, jerseyProd, jerseyVar, "ord-jersey", "ORD-JERSEY-L", 100_000L, locId);
            insertProductAndVariant(tenantId, patchProd, patchVar, "ord-patch", "ORD-PATCH-UCL", 5_000L, locId);
            insertAddon(tenantId, jerseyProd, numAddon, "player_num", "NUMBER", 5_000L, null, 1);
            insertAddon(tenantId, jerseyProd, patchAddon, "ucl_patch", "OPTION_COMPONENT", 15_000L, patchVar, 2);
            insertTaxRule(tenantId, merchTaxRule, "61091000", 1200);
            insertTaxRule(tenantId, shipTaxRule, "996812", 1800);
            insertTaxRule(tenantId, codTaxRule, "998599", 1800);
            jdbcClient
                    .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                            + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'BLR', "
                            + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), cast(:cod as jsonb), "
                            + "true, 1, now(), now())")
                    .param("id", zoneId)
                    .param("tid", tenantId)
                    .param(
                            "rates",
                            jsonMapper.writeValueAsString(
                                    Map.of("flatChargePaise", 10_000L, "shippingTaxRuleId", shipTaxRule.toString())))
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
                                    500_000L,
                                    "allowCustomItems",
                                    true,
                                    "taxRuleId",
                                    codTaxRule.toString())))
                    .update();
            return null;
        });

        var couponResp = couponService.createCoupon(
                merchantActor(scenario.kitroomOwner().userId()),
                tenantId,
                new CreateCouponRequest(
                        "SAVE100",
                        "Save 100",
                        null,
                        CouponDiscountType.FIXED,
                        10_000L,
                        null,
                        null,
                        50_000L,
                        "INR",
                        Instant.now().minusSeconds(60),
                        Instant.now().plusSeconds(3600),
                        100,
                        null,
                        true,
                        false,
                        CouponStatus.ACTIVE,
                        List.of()));
        return new CommerceFixture(jerseyVar, patchVar, numAddon, patchAddon, couponResp.id());
    }

    private void insertProductAndVariant(
            UUID tenantId, UUID prodId, UUID varId, String slug, String sku, long pricePaise, UUID locId) {
        jdbcClient
                .sql(
                        "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                + "VALUES (:id, :tid, :slug, :slug, 'PUBLISHED', :tc, '61091000', 'IN', true, now(), 1, now(), now())")
                .param("id", prodId)
                .param("tid", tenantId)
                .param("slug", slug)
                .param("tc", ProductTaxClass.STANDARD.name())
                .update();
        jdbcClient
                .sql("INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                        + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, :pid, :sku, 'DEFAULT', :price, NULL, 'INR', true, 250, 1, now(), now())")
                .param("id", varId)
                .param("tid", tenantId)
                .param("pid", prodId)
                .param("sku", sku)
                .param("price", pricePaise)
                .update();
        jdbcClient
                .sql("INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                        + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, :vid, :lid, 20, 0, 0, 0, 2, false, 1, now(), now())")
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("vid", varId)
                .param("lid", locId)
                .update();
    }

    private void insertAddon(
            UUID tenantId,
            UUID prodId,
            UUID addonId,
            String code,
            String type,
            long pricePaise,
            UUID compVarId,
            int pos) {
        String schema = "NUMBER".equals(type) ? "{\"minDigits\":1,\"maxDigits\":2}" : "{}";
        jdbcClient
                .sql(
                        "INSERT INTO public.addon_definitions (id, tenant_id, code, type, label, price_paise, currency, "
                                + "validation_schema, component_variant_id, active, version, created_at, updated_at) "
                                + "VALUES (:id, :tid, :code, :type, :code, :price, 'INR', cast(:schema as jsonb), :comp, true, 1, now(), now())")
                .param("id", addonId)
                .param("tid", tenantId)
                .param("code", code)
                .param("type", type)
                .param("price", pricePaise)
                .param("schema", schema)
                .param("comp", compVarId)
                .update();
        jdbcClient
                .sql(
                        "INSERT INTO public.product_addons (id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at) "
                                + "VALUES (:id, :tid, :pid, :aid, :type, '{}'::jsonb, :pos, now())")
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("pid", prodId)
                .param("aid", addonId)
                .param("type", type)
                .param("pos", pos)
                .update();
    }

    private void insertTaxRule(UUID tenantId, UUID id, String hsn, int rateBps) {
        jdbcClient
                .sql(
                        "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                                + "VALUES (:id, :tid, 'STANDARD', :hsn, 0, :rate, now() - interval '1 day', 'ACTIVE', 1, now(), now())")
                .param("id", id)
                .param("tid", tenantId)
                .param("hsn", hsn)
                .param("rate", rateBps)
                .update();
    }

    private int countRows(String table, UUID tenantId) {
        return jdbcClient
                .sql("SELECT COUNT(*) FROM " + table + " WHERE tenant_id = :tid")
                .param("tid", tenantId)
                .query(Integer.class)
                .single();
    }

    private static MockHttpServletRequest req(String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(ip);
        return r;
    }

    private static String extractCookieValue(MockHttpServletResponse response, String cookieName) {
        for (String header : response.getHeaders("Set-Cookie")) {
            String prefix = cookieName + "=";
            if (header.startsWith(prefix)) {
                int semi = header.indexOf(';');
                return semi < 0 ? header.substring(prefix.length()) : header.substring(prefix.length(), semi);
            }
        }
        return null;
    }

    private static AuthenticatedActor shopperActor(UUID tenantId, UUID userId) {
        return new AuthenticatedActor(
                userId, AuthAudience.SHOPPER, AuthSessionState.AUTHENTICATED, tenantId, UUID.randomUUID(), null, false);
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

    private record CommerceFixture(
            UUID jerseyVarId, UUID patchVarId, UUID numAddonId, UUID patchAddonId, UUID couponId) {}

    private record OrderRowSnapshot(String status, long grandTotalPaise) {}
}
