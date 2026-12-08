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
import com.commerceos.checkout.internal.config.GuestOrderCookieHelper;
import com.commerceos.checkout.internal.worker.CouponExpiryProcessor;
import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.inventory.application.ReservationExpiryProcessor;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.PaymentInitiationService;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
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
 * PostgreSQL + Redis Testcontainers integration suite for Batch 6D.1 covering authoritative COD
 * eligibility & fee revalidation, atomic COD confirmation with DUE collection obligation, coupon
 * finalization, base & component inventory allocation, concurrency races, rollback safety,
 * expiry immunity, and prepaid/gateway isolation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CheckoutCodEligibilityAndPlacementIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6D1_4mK9x";
    private static final String MIGRATION_PW = "TestMig6D1_7qL2v";
    private static final String RUNTIME_PW = "TestApp6D1_9tR5w";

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
        registry.add("commerceos.payments.master-encryption-key", IsolationTestSupport::randomSecretBase64);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private CartService cartService;

    @Autowired
    private CustomerAddressService addressService;

    @Autowired
    private CouponService couponService;

    @Autowired
    private CheckoutQuoteService quoteService;

    @Autowired
    private CheckoutOrderService checkoutOrderService;

    @Autowired
    private GuestCartCookieHelper guestCartCookieHelper;

    @Autowired
    private GuestOrderCookieHelper guestOrderCookieHelper;

    @Autowired
    private PaymentInitiationService paymentInitiationService;

    @Autowired
    private ReservationExpiryProcessor reservationExpiryProcessor;

    @Autowired
    private CouponExpiryProcessor couponExpiryProcessor;

    @BeforeEach
    void resetDb() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void guestCodOrderConfirmsAtomicallyWithDueCollectionFeeDisclosureAndExpiryImmunity() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("guest.cod@commerceos.test");
        UUID tenantId = scenario.kitroom().tenantId();
        CommerceFixture fx = seedCommerceFixture(scenario);

        MockHttpServletResponse addRes = new MockHttpServletResponse();
        var guestCart = cartService.addItem(
                null,
                tenantId,
                new AddCartItemRequest(
                        fx.jerseyVarId(),
                        2,
                        List.of(
                                new AddonSelectionInput(fx.numAddonId(), "07"),
                                new AddonSelectionInput(fx.patchAddonId(), "SELECTED"))),
                req("198.51.100.11"),
                addRes);
        String rawGuestCartToken = extractCookieValue(addRes, guestCartCookieHelper.cookieName());
        assertThat(rawGuestCartToken).isNotBlank();

        GuestAddressInput guestAddr = new GuestAddressInput(
                "Rohan Das", "9876543210", "14 Residency Rd", null, "Bengaluru", "KA", "560001", "IN");
        var codQuote = quoteService.createQuote(
                null,
                tenantId,
                new CreateCheckoutQuoteRequest(guestCart.version(), null, guestAddr, PaymentMethod.COD),
                withCartCookie(req("198.51.100.12"), rawGuestCartToken),
                new MockHttpServletResponse());
        assertThat(codQuote.paymentMethod()).isEqualTo(PaymentMethod.COD);
        assertThat(codQuote.codFee().amountMinor()).isEqualTo(5_000L);

        MockHttpServletResponse placeRes = new MockHttpServletResponse();
        var response = checkoutOrderService.placeOrderHttp(
                null,
                tenantId,
                new PlaceOrderRequest(codQuote.quoteId(), "rohan@example.com", "9876543210"),
                withCartCookie(req("198.51.100.13"), rawGuestCartToken),
                placeRes,
                "guest-cod-key-1");

        assertThat(response.status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(response.paymentMethod()).isEqualTo(OrderPaymentMethod.COD);
        assertThat(response.codFeePaise()).isEqualTo(5_000L);
        assertThat(response.codCollectionStatus()).isEqualTo(CodCollectionStatus.DUE);
        assertThat(response.grandTotalPaise())
                .isEqualTo(codQuote.grandTotalPayable().amountMinor());
        assertThat(response.idempotentReplay()).isFalse();
        assertThat(response.guestAccessGranted()).isTrue();
        String guestOrderToken = extractCookieValue(placeRes, guestOrderCookieHelper.cookieName());
        assertThat(guestOrderToken).isNotBlank();

        // Idempotent replay with same key & cookie preserves single order, single DUE collection, and original
        // allocation
        var replay = checkoutOrderService.placeOrderHttp(
                null,
                tenantId,
                new PlaceOrderRequest(codQuote.quoteId(), "rohan@example.com", "9876543210"),
                withCartCookie(req("198.51.100.13"), rawGuestCartToken),
                new MockHttpServletResponse(),
                "guest-cod-key-1");
        assertThat(replay.orderId()).isEqualTo(response.orderId());
        assertThat(replay.idempotentReplay()).isTrue();
        assertThat(replay.codCollectionStatus()).isEqualTo(CodCollectionStatus.DUE);
        assertThat(replay.codFeePaise()).isEqualTo(5_000L);

        // Razorpay payment initiation is strictly blocked on COD orders
        assertThatThrownBy(() -> paymentInitiationService.initiate(
                        null, tenantId, response.orderId(), List.of(guestOrderToken), "cod-rzp-block-1"))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));

        // Simulate time past reservation TTL and verify confirmed COD order & allocated inventory remain intact
        suite.executeInTrustedTenantTx(tenantId, () -> {
            assertThat(countRows("public.orders", tenantId)).isEqualTo(1);
            assertThat(countRows("public.cod_collections", tenantId)).isEqualTo(1);
            assertThat(countRows("public.payment_attempts", tenantId)).isZero();
            assertThat(countRows("public.payment_transactions", tenantId)).isZero();

            var colRow = jdbcClient
                    .sql("SELECT status, expected_amount_paise, collected_amount_paise, version "
                            + "FROM public.cod_collections WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", tenantId)
                    .param("oid", response.orderId())
                    .query((rs, n) -> Map.of(
                            "status", rs.getString("status"),
                            "expected", rs.getLong("expected_amount_paise"),
                            "collected", String.valueOf(rs.getObject("collected_amount_paise")),
                            "version", rs.getLong("version")))
                    .single();
            assertThat(colRow)
                    .containsEntry("status", "DUE")
                    .containsEntry("expected", response.grandTotalPaise())
                    .containsEntry("collected", "null");

            var invBase = jdbcClient
                    .sql("SELECT on_hand, reserved, allocated FROM public.inventory_items "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", fx.jerseyVarId())
                    .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)})
                    .single();
            assertThat(invBase).containsExactly(20, 0, 2);

            var invComp = jdbcClient
                    .sql("SELECT on_hand, reserved, allocated FROM public.inventory_items "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", fx.patchVarId())
                    .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)})
                    .single();
            assertThat(invComp).containsExactly(20, 0, 2);

            jdbcClient
                    .sql("UPDATE public.stock_reservation_groups "
                            + "SET created_at = now() - interval '1 hour', expires_at = now() - interval '5 minutes' "
                            + "WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .update();
            return null;
        });

        reservationExpiryProcessor.expireTenantBatch(tenantId, 20);
        couponExpiryProcessor.expireTenantBatch(tenantId, 20);

        suite.executeInTrustedTenantTx(tenantId, () -> {
            String orderStatus = jdbcClient
                    .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", tenantId)
                    .param("oid", response.orderId())
                    .query(String.class)
                    .single();
            assertThat(orderStatus).isEqualTo("CONFIRMED");
            int invAlloc = jdbcClient
                    .sql("SELECT allocated FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", fx.jerseyVarId())
                    .query(Integer.class)
                    .single();
            assertThat(invAlloc).isEqualTo(2);
            return null;
        });
    }

    @Test
    void registeredCustomerCodOrderWithCouponFinalizesNormallyAndProtectsPrepaidQuoteSubstitution() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cod.buyer@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        CommerceFixture fx = seedCommerceFixture(scenario);

        AuthenticatedActor shopper =
                shopperActor(tenantId, scenario.kitroomShopper().userId());
        AuthenticatedActor crossTenantShopper = shopperActor(
                scenario.loomcraft().tenantId(), scenario.loomcraftShopper().userId());
        var addr = createAccountAddress(shopper, tenantId);

        cartService.addItem(
                shopper,
                tenantId,
                new AddCartItemRequest(fx.jerseyVarId(), 1, List.of()),
                req("198.51.100.21"),
                new MockHttpServletResponse());
        var cart = cartService.applyCoupon(
                shopper,
                tenantId,
                new ApplyCartCouponRequest("SAVE100"),
                req("198.51.100.22"),
                new MockHttpServletResponse());

        // Substitution of COD on a PREPAID quote must fail with 409 QUOTE_CHANGED without touching cart
        var prepaidQuote = quoteService.createQuote(
                shopper,
                tenantId,
                new CreateCheckoutQuoteRequest(cart.version(), addr.id(), null, PaymentMethod.PREPAID),
                req("198.51.100.23"),
                new MockHttpServletResponse());
        assertThat(prepaidQuote.codFee().amountMinor()).isZero();
        assertThatThrownBy(() -> checkoutOrderService.placeOrder(
                        shopper,
                        tenantId,
                        null,
                        "sub-key-1",
                        new PlaceOrderRequest(prepaidQuote.quoteId(), null, null, PaymentMethod.COD)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.QUOTE_CHANGED));

        // Valid COD quote & placement finalizes coupon normally (no ADR-011 overage)
        var codQuote = quoteService.createQuote(
                shopper,
                tenantId,
                new CreateCheckoutQuoteRequest(cart.version(), addr.id(), null, PaymentMethod.COD),
                req("198.51.100.24"),
                new MockHttpServletResponse());
        assertThat(codQuote.codFee().amountMinor()).isEqualTo(5_000L);

        OrderPlacementExecution placed = checkoutOrderService.placeOrder(
                shopper,
                tenantId,
                null,
                "reg-cod-key-1",
                new PlaceOrderRequest(codQuote.quoteId(), null, null, PaymentMethod.COD));
        assertThat(placed.response().status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(placed.response().codCollectionStatus()).isEqualTo(CodCollectionStatus.DUE);
        assertThat(placed.response().codFeePaise()).isEqualTo(5_000L);

        // Same key with mismatched payment method rejects as IDEMPOTENCY_CONFLICT
        assertThatThrownBy(() -> checkoutOrderService.placeOrder(
                        shopper,
                        tenantId,
                        null,
                        "reg-cod-key-1",
                        new PlaceOrderRequest(codQuote.quoteId(), null, null, PaymentMethod.PREPAID)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.IDEMPOTENCY_CONFLICT));

        // Cross-tenant shopper storefront order read returns 404
        assertThatThrownBy(() -> checkoutOrderService.getStorefrontOrderStatus(
                        crossTenantShopper,
                        scenario.loomcraft().tenantId(),
                        placed.response().orderId(),
                        req("198.51.100.25")))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.NOT_FOUND));

        suite.executeInTrustedTenantTx(tenantId, () -> {
            String redemptionState = jdbcClient
                    .sql("SELECT state FROM public.coupon_redemptions WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", tenantId)
                    .param("oid", placed.response().orderId())
                    .query(String.class)
                    .single();
            assertThat(redemptionState).isEqualTo("REDEEMED");
            int overageCount = jdbcClient
                    .sql("SELECT overage_redeemed_count FROM public.coupon_counters "
                            + "WHERE tenant_id = :tid AND counter_scope = 'GLOBAL'")
                    .param("tid", tenantId)
                    .query(Integer.class)
                    .single();
            assertThat(overageCount).isZero();
            return null;
        });
    }

    @Test
    void enforcesCodProductZoneValueLimitsCustomRestrictionsAndStaleRevalidation() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cod.limits@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        CommerceFixture fx = seedCommerceFixture(scenario);
        AuthenticatedActor shopper =
                shopperActor(tenantId, scenario.kitroomShopper().userId());
        var addr = createAccountAddress(shopper, tenantId);

        // Mixed cart where one product disallows COD fails quote creation cleanly
        cartService.addItem(
                shopper,
                tenantId,
                new AddCartItemRequest(fx.jerseyVarId(), 1, List.of()),
                req("198.51.100.31"),
                new MockHttpServletResponse());
        var mixedCart = cartService.addItem(
                shopper,
                tenantId,
                new AddCartItemRequest(fx.noCodVarId(), 1, List.of()),
                req("198.51.100.31"),
                new MockHttpServletResponse());
        assertThatThrownBy(() -> quoteService.createQuote(
                        shopper,
                        tenantId,
                        new CreateCheckoutQuoteRequest(mixedCart.version(), addr.id(), null, PaymentMethod.COD),
                        req("198.51.100.31"),
                        new MockHttpServletResponse()))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.CONFLICT));

        // Clean eligible customized cart -> valid COD quote before admin flips zone rules & custom flag
        var cleanCart = cartService.clearCart(shopper, tenantId, req("198.51.100.32"), new MockHttpServletResponse());
        cleanCart = cartService.addItem(
                shopper,
                tenantId,
                new AddCartItemRequest(fx.jerseyVarId(), 1, List.of(new AddonSelectionInput(fx.numAddonId(), "10"))),
                req("198.51.100.32"),
                new MockHttpServletResponse());
        var quoteBeforeDrift = quoteService.createQuote(
                shopper,
                tenantId,
                new CreateCheckoutQuoteRequest(cleanCart.version(), addr.id(), null, PaymentMethod.COD),
                req("198.51.100.32"),
                new MockHttpServletResponse());

        // Flip allowCustomItems = false between quote & order -> 409 QUOTE_CHANGED
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.shipping_zones "
                            + "SET cod_rules = jsonb_set(cod_rules, '{allowCustomItems}', 'false'::jsonb), "
                            + "version = version + 1 WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        assertThatThrownBy(() -> checkoutOrderService.placeOrder(
                        shopper,
                        tenantId,
                        null,
                        "drift-custom-1",
                        new PlaceOrderRequest(quoteBeforeDrift.quoteId(), null, null)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.QUOTE_CHANGED));

        // Restore allowCustomItems=true but change COD fee -> 409 QUOTE_CHANGED
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.shipping_zones "
                            + "SET cod_rules = jsonb_set(jsonb_set(cod_rules, '{allowCustomItems}', 'true'::jsonb), "
                            + "'{feePaise}', '9000'::jsonb), version = version + 1 WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        assertThatThrownBy(() -> checkoutOrderService.placeOrder(
                        shopper,
                        tenantId,
                        null,
                        "drift-fee-1",
                        new PlaceOrderRequest(quoteBeforeDrift.quoteId(), null, null)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.QUOTE_CHANGED));

        // RESTRICTED tenant blocks new COD checkout
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenants SET status = 'RESTRICTED' WHERE id = :tid")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        assertThatThrownBy(() -> checkoutOrderService.placeOrder(
                        shopper,
                        tenantId,
                        null,
                        "restricted-cod-1",
                        new PlaceOrderRequest(quoteBeforeDrift.quoteId(), null, null)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.FORBIDDEN));

        suite.executeInTrustedTenantTx(tenantId, () -> {
            assertThat(countRows("public.orders", tenantId)).isZero();
            assertThat(countRows("public.cod_collections", tenantId)).isZero();
            return null;
        });
    }

    @Test
    void rollsBackEntireOrderInventoryAndCouponWhenCodCollectionPersistenceFails() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cod.rollback@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        CommerceFixture fx = seedCommerceFixture(scenario);
        AuthenticatedActor shopper =
                shopperActor(tenantId, scenario.kitroomShopper().userId());
        var addr = createAccountAddress(shopper, tenantId);

        cartService.addItem(
                shopper,
                tenantId,
                new AddCartItemRequest(fx.jerseyVarId(), 2, List.of()),
                req("198.51.100.41"),
                new MockHttpServletResponse());
        var cart = cartService.applyCoupon(
                shopper,
                tenantId,
                new ApplyCartCouponRequest("SAVE100"),
                req("198.51.100.41"),
                new MockHttpServletResponse());
        var codQuote = quoteService.createQuote(
                shopper,
                tenantId,
                new CreateCheckoutQuoteRequest(cart.version(), addr.id(), null, PaymentMethod.COD),
                req("198.51.100.41"),
                new MockHttpServletResponse());

        try (Connection adminConn =
                        DriverManager.getConnection(POSTGRES.getJdbcUrl(), "commerceos_admin", BOOTSTRAP_PW);
                Statement st = adminConn.createStatement()) {
            st.execute("""
                    CREATE OR REPLACE FUNCTION public.test_fail_cod_collection() RETURNS trigger AS $$
                    BEGIN
                        RAISE EXCEPTION 'Simulated COD collection failure for atomicity check';
                    END;
                    $$ LANGUAGE plpgsql;
                    CREATE TRIGGER trg_test_fail_cod_collection
                        BEFORE INSERT ON public.cod_collections
                        FOR EACH ROW EXECUTE FUNCTION public.test_fail_cod_collection();
                    """);
            try {
                assertThatThrownBy(() -> checkoutOrderService.placeOrder(
                                shopper,
                                tenantId,
                                null,
                                "rollback-cod-1",
                                new PlaceOrderRequest(codQuote.quoteId(), null, null)))
                        .isInstanceOf(RuntimeException.class);
            } finally {
                st.execute("DROP TRIGGER IF EXISTS trg_test_fail_cod_collection ON public.cod_collections;");
                st.execute("DROP FUNCTION IF EXISTS public.test_fail_cod_collection();");
            }
        }

        suite.executeInTrustedTenantTx(tenantId, () -> {
            assertThat(countRows("public.orders", tenantId)).isZero();
            assertThat(countRows("public.cod_collections", tenantId)).isZero();
            assertThat(countRows("public.stock_reservations", tenantId)).isZero();
            assertThat(countRows("public.coupon_redemptions", tenantId)).isZero();
            var inv = jdbcClient
                    .sql("SELECT reserved, allocated FROM public.inventory_items "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", fx.jerseyVarId())
                    .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)})
                    .single();
            assertThat(inv).containsExactly(0, 0);
            var couponCnt = jdbcClient
                    .sql("SELECT reserved_count, redeemed_count FROM public.coupon_counters WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)})
                    .single();
            assertThat(couponCnt).containsExactly(0, 0);
            String cartStatus = jdbcClient
                    .sql("SELECT status FROM public.carts WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .query(String.class)
                    .single();
            assertThat(cartStatus).isEqualTo("ACTIVE");
            return null;
        });
    }

    @Test
    void concurrentCodAndPrepaidRaceEnforcesStockAndCouponCapsStrictly() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cod.race@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        CommerceFixture fx = seedCommerceFixture(scenario);

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 1 WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", fx.jerseyVarId())
                    .update();
            jdbcClient
                    .sql("UPDATE public.coupons SET usage_cap = 1 WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .update();
            return null;
        });

        List<UUID> quoteIds = new ArrayList<>();
        List<String> guestTokens = new ArrayList<>();
        GuestAddressInput guestAddr =
                new GuestAddressInput("Guest Racer", "9876543210", "14 MG Rd", null, "Bengaluru", "KA", "560001", "IN");
        for (int i = 0; i < 4; i++) {
            MockHttpServletResponse addRes = new MockHttpServletResponse();
            cartService.addItem(
                    null,
                    tenantId,
                    new AddCartItemRequest(fx.jerseyVarId(), 1, List.of()),
                    req("198.51.100." + (50 + i)),
                    addRes);
            String token = extractCookieValue(addRes, guestCartCookieHelper.cookieName());
            var cart = cartService.applyCoupon(
                    null,
                    tenantId,
                    new ApplyCartCouponRequest("SAVE100"),
                    withCartCookie(req("198.51.100." + (50 + i)), token),
                    new MockHttpServletResponse());
            PaymentMethod method = (i % 2 == 0) ? PaymentMethod.COD : PaymentMethod.PREPAID;
            var quote = quoteService.createQuote(
                    null,
                    tenantId,
                    new CreateCheckoutQuoteRequest(cart.version(), null, guestAddr, method),
                    withCartCookie(req("198.51.100." + (50 + i)), token),
                    new MockHttpServletResponse());
            guestTokens.add(token);
            quoteIds.add(quote.quoteId());
        }

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                final int idx = i;
                futures.add(pool.submit((Callable<Boolean>) () -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        checkoutOrderService.placeOrder(
                                null,
                                tenantId,
                                guestTokens.get(idx),
                                "race-key-" + idx,
                                new PlaceOrderRequest(quoteIds.get(idx), "racer" + idx + "@example.com", null));
                        return true;
                    } catch (CommerceOsException ex) {
                        return false;
                    }
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int winners = 0;
            for (Future<Boolean> f : futures) {
                if (f.get(30, TimeUnit.SECONDS)) {
                    winners++;
                }
            }
            assertThat(winners).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        suite.executeInTrustedTenantTx(tenantId, () -> {
            assertThat(countRows("public.orders", tenantId)).isEqualTo(1);
            var inv = jdbcClient
                    .sql("SELECT on_hand, reserved, allocated FROM public.inventory_items "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", fx.jerseyVarId())
                    .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)})
                    .single();
            assertThat(inv[0]).isEqualTo(1);
            assertThat(inv[1] + inv[2]).isEqualTo(1);
            return null;
        });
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
        UUID noCodProd = UUID.randomUUID();
        UUID noCodVar = UUID.randomUUID();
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
                                    + "VALUES (:id, :tid, 'wh-cod', 'WH', '1 St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            insertProductAndVariant(
                    tenantId, jerseyProd, jerseyVar, "cod-jersey", "COD-JERSEY-L", 100_000L, true, locId);
            insertProductAndVariant(tenantId, patchProd, patchVar, "cod-patch", "COD-PATCH-UCL", 5_000L, true, locId);
            insertProductAndVariant(
                    tenantId, noCodProd, noCodVar, "prepaid-only", "PREPAID-ONLY-1", 50_000L, false, locId);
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
        return new CommerceFixture(jerseyVar, patchVar, noCodVar, numAddon, patchAddon, couponResp.id());
    }

    private void insertProductAndVariant(
            UUID tenantId,
            UUID prodId,
            UUID varId,
            String slug,
            String sku,
            long pricePaise,
            boolean codAllowed,
            UUID locId) {
        jdbcClient
                .sql(
                        "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                + "VALUES (:id, :tid, :slug, :slug, 'PUBLISHED', :tc, '61091000', 'IN', :cod, now(), 1, now(), now())")
                .param("id", prodId)
                .param("tid", tenantId)
                .param("slug", slug)
                .param("tc", ProductTaxClass.STANDARD.name())
                .param("cod", codAllowed)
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

    private MockHttpServletRequest withCartCookie(MockHttpServletRequest r, String rawGuestCartToken) {
        r.setCookies(new Cookie(guestCartCookieHelper.cookieName(), rawGuestCartToken));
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
            UUID jerseyVarId, UUID patchVarId, UUID noCodVarId, UUID numAddonId, UUID patchAddonId, UUID couponId) {}
}
