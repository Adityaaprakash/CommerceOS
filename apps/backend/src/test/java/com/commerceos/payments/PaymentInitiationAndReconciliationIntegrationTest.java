package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.CommerceOsApplication;
import com.commerceos.checkout.application.CartDtos.AddCartItemRequest;
import com.commerceos.checkout.application.CartService;
import com.commerceos.checkout.application.CheckoutOrderDtos.OrderPlacementExecution;
import com.commerceos.checkout.application.CheckoutOrderDtos.PlaceOrderRequest;
import com.commerceos.checkout.application.CheckoutOrderService;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CreateCheckoutQuoteRequest;
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.inventory.application.ReservationExpiryProcessor;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.MerchantPaymentConnectionService;
import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.application.PaymentDtos.PaymentAttemptResponse;
import com.commerceos.payments.application.PaymentInitiationService;
import com.commerceos.payments.application.PaymentProviderPort.CreateOrderOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderOrderSummary;
import com.commerceos.payments.domain.PaymentAttempt;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.internal.gateway.FakePaymentProviderAdapter;
import com.commerceos.payments.internal.persistence.PaymentAttemptJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Real PostgreSQL + Redis Testcontainers integration tests for Batch 6B.2 and 6B.3 covering
 * leased payment initiation outside transactions, barrier concurrency, timeout reconciliation,
 * lost-response recovery, multiple-match blocks, stale lease fencing, and reservation TTL guards.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PaymentInitiationAndReconciliationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6B2_4mK9x";
    private static final String MIGRATION_PW = "TestMig6B2_7qL2v";
    private static final String RUNTIME_PW = "TestApp6B2_9tR5w";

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
        registry.add("commerceos.payments.master-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.fake-adapter-enabled", () -> "true");
        registry.add("commerceos.payments.lease-duration", () -> "2s");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private IsolationTestSupport.MutableIsolationClock clock;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private CartService cartService;

    @Autowired
    private CustomerAddressService addressService;

    @Autowired
    private CheckoutQuoteService quoteService;

    @Autowired
    private CheckoutOrderService checkoutOrderService;

    @Autowired
    private MerchantPaymentConnectionService connectionService;

    @Autowired
    private PaymentInitiationService paymentInitiationService;

    @Autowired
    private PaymentAttemptJdbcRepository attemptRepository;

    @Autowired
    private FakePaymentProviderAdapter fakeProvider;

    @Autowired
    private ReservationExpiryProcessor reservationExpiryProcessor;

    @Autowired
    private TenantDirectory tenantDirectory;

    @BeforeEach
    void resetDb() throws Exception {
        fakeProvider.reset();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void concurrentInitiationBarrierPermitsOneGatewayOrderWithoutTxInsideExternalCall() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("pay6b2a.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        AuthenticatedActor owner = merchantOwnerActor(s.kitroomOwner().userId());
        configureLiveConnection(owner, store.tenantId(), "acc_kit_live_1");

        OrderPlacementExecution placed = placeAccountPrepaidOrder(s, store, 100_000L, 10);
        UUID orderId = placed.response().orderId();
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        // Cross-shopper & cross-tenant rejected fail-closed (404).
        AuthenticatedActor loomShopper =
                shopperActor(s.loomcraft().tenantId(), s.loomcraftShopper().userId());
        assertThatThrownBy(() -> paymentInitiationService.initiate(
                        loomShopper, store.tenantId(), orderId, List.of(), "cross-key-1"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.NOT_FOUND);

        // Verify external gateway runs outside DB transactions.
        fakeProvider.setBeforeCreateReturnHook(
                () -> assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                        .isFalse());

        int threads = 4;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String key = "race-init-" + i;
            Callable<Object> task = () -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                try {
                    return paymentInitiationService.initiate(shopper, store.tenantId(), orderId, List.of(), key);
                } catch (CommerceOsException ex) {
                    return ex.errorCode();
                }
            };
            futures.add(pool.submit(task));
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        go.countDown();

        int successes = 0;
        PaymentAttemptResponse winner = null;
        for (Future<Object> f : futures) {
            Object res = f.get(30, TimeUnit.SECONDS);
            if (res instanceof PaymentAttemptResponse resp) {
                successes++;
                winner = resp;
            } else {
                assertThat(res).isEqualTo(ApiErrorCode.PAYMENT_INITIATION_IN_PROGRESS);
            }
        }
        pool.shutdownNow();

        assertThat(successes).isGreaterThanOrEqualTo(1);
        assertThat(fakeProvider.createOrderCallCount()).isEqualTo(1);
        assertThat(winner).isNotNull();
        assertThat(winner.providerOrderId()).startsWith("order_fake_");
        assertThat(winner.expectedAmountPaise()).isEqualTo(placed.response().grandTotalPaise());
        assertThat(winner.state()).isEqualTo(PaymentAttemptState.PENDING);

        // Commercial order must NOT be confirmed at initiation time.
        OrderStatus orderStatus = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> OrderStatus.valueOf(jdbcClient
                        .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                        .param("tid", store.tenantId())
                        .param("oid", orderId)
                        .query(String.class)
                        .single()));
        assertThat(orderStatus).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void lostResponseRecoversExistingOrderAndTimeoutsBlockBlindDuplicateCreation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("pay6b2b.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        AuthenticatedActor owner = merchantOwnerActor(s.kitroomOwner().userId());
        configureLiveConnection(owner, store.tenantId(), "acc_kit_live_2");

        OrderPlacementExecution placed = placeAccountPrepaidOrder(s, store, 100_000L, 10);
        UUID orderId = placed.response().orderId();
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        // Scenario C: provider actually created the order, then network timed out / lost response.
        fakeProvider.scriptNextCreateOrder(cmd -> {
            fakeProvider.seedProviderOrder(new ProviderOrderSummary(
                    "order_lost_recovered_1", cmd.amountPaise(), cmd.currency(), cmd.receipt(), "created"));
            return fakeProvider.timeoutAmbiguousOutcome();
        });
        PaymentAttemptResponse recovered =
                paymentInitiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "lost-resp-key-1");
        assertThat(recovered.providerOrderId()).isEqualTo("order_lost_recovered_1");
        assertThat(recovered.state()).isEqualTo(PaymentAttemptState.PENDING);
        assertThat(fakeProvider.createOrderCallCount()).isEqualTo(1);
        assertThat(fakeProvider.lookupCallCount()).isEqualTo(1);

        // Scenario D: new order hits uncertain timeout with 0 matches -> blocks blind createOrder retry!
        OrderPlacementExecution order2 = placeAccountPrepaidOrder(s, store, 100_000L, 10);
        UUID order2Id = order2.response().orderId();
        fakeProvider.reset();
        fakeProvider.scriptNextCreateOrder(cmd -> fakeProvider.timeoutAmbiguousOutcome());

        assertThatThrownBy(() -> paymentInitiationService.initiate(
                        shopper, store.tenantId(), order2Id, List.of(), "timeout-0-key-1"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED);
        assertThat(fakeProvider.createOrderCallCount()).isEqualTo(1);

        // Retry with NEW key reconciles via GET /v1/orders?receipt=... WITHOUT issuing a 2nd createOrder!
        assertThatThrownBy(() -> paymentInitiationService.initiate(
                        shopper, store.tenantId(), order2Id, List.of(), "timeout-0-key-2"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED);
        assertThat(fakeProvider.createOrderCallCount()).isEqualTo(1);
        assertThat(fakeProvider.lookupCallCount()).isEqualTo(2);

        // If Razorpay eventually materializes 1 order matching that receipt, reconciliation recovers cleanly.
        PaymentAttempt persistedAttempt = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> attemptRepository
                        .lockByOrderIdForUpdate(store.tenantId(), order2Id)
                        .getFirst());
        fakeProvider.seedProviderOrder(new ProviderOrderSummary(
                "order_eventual_1",
                persistedAttempt.expectedAmountPaise(),
                "INR",
                persistedAttempt.localOperationKey(),
                "created"));
        PaymentAttemptResponse recoveredLater =
                paymentInitiationService.initiate(shopper, store.tenantId(), order2Id, List.of(), "timeout-0-key-3");
        assertThat(recoveredLater.providerOrderId()).isEqualTo("order_eventual_1");
        assertThat(fakeProvider.createOrderCallCount()).isEqualTo(1);

        // Multiple matches block automated recovery permanently (`AMBIGUOUS_MULTIPLE_MATCHES`).
        OrderPlacementExecution order3 = placeAccountPrepaidOrder(s, store, 100_000L, 10);
        UUID order3Id = order3.response().orderId();
        fakeProvider.reset();
        fakeProvider.scriptNextCreateOrder(cmd -> {
            fakeProvider.seedProviderOrder(new ProviderOrderSummary(
                    "order_dup_1", cmd.amountPaise(), cmd.currency(), cmd.receipt(), "created"));
            fakeProvider.seedProviderOrder(new ProviderOrderSummary(
                    "order_dup_2", cmd.amountPaise(), cmd.currency(), cmd.receipt(), "created"));
            return fakeProvider.timeoutAmbiguousOutcome();
        });
        assertThatThrownBy(() -> paymentInitiationService.initiate(
                        shopper, store.tenantId(), order3Id, List.of(), "multi-match-1"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.PAYMENT_OUTCOME_UNRESOLVED);

        PaymentAttempt multiAttempt = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> attemptRepository
                        .lockByOrderIdForUpdate(store.tenantId(), order3Id)
                        .getFirst());
        assertThat(multiAttempt.outcomeUncertainty()).isEqualTo(PaymentOutcomeUncertainty.AMBIGUOUS_MULTIPLE_MATCHES);
        assertThat(fakeProvider.createOrderCallCount()).isEqualTo(1);
    }

    @Test
    void definitiveRejectionRetriesCleanlyWhileExpiredHoldStaleLeaseAndModeMismatchAreBlocked() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("pay6b3.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        AuthenticatedActor owner = merchantOwnerActor(s.kitroomOwner().userId());
        configureLiveConnection(owner, store.tenantId(), "acc_kit_live_3");

        OrderPlacementExecution placed = placeAccountPrepaidOrder(s, store, 100_000L, 10);
        UUID orderId = placed.response().orderId();
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        // 1. Definitive 4xx rejection permits clean retry as attempt #2.
        fakeProvider.scriptNextCreateOrder(
                cmd -> new CreateOrderOutcome.DefinitiveRejection("BAD_REQUEST", "Simulated 400 validation error"));
        assertThatThrownBy(() ->
                        paymentInitiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "def-rej-1"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.PAYMENT_CONFIGURATION_INVALID);

        PaymentAttemptResponse retrySuccess =
                paymentInitiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "def-rej-retry-2");
        assertThat(retrySuccess.attemptNumber()).isEqualTo(2);
        assertThat(retrySuccess.state()).isEqualTo(PaymentAttemptState.PENDING);

        // 2. Stale lease fencing rejects outdated owner write even if row was left INITIATING.
        OrderPlacementExecution order2 = placeAccountPrepaidOrder(s, store, 100_000L, 10);
        UUID order2Id = order2.response().orderId();
        fakeProvider.reset();
        fakeProvider.scriptNextCreateOrder(cmd -> {
            fakeProvider.seedProviderOrder(new ProviderOrderSummary(
                    "order_stale_race", cmd.amountPaise(), cmd.currency(), cmd.receipt(), "created"));
            // Simulate lease expiring and another reconciler reclaiming & finishing before first returns.
            suite.executeInTrustedTenantTx(store.tenantId(), () -> {
                jdbcClient
                        .sql("""
                                UPDATE public.payment_attempts
                                SET state = 'PENDING',
                                    provider_order_id = 'order_reconciled_winner',
                                    provider_order_created = true,
                                    lease_owner = NULL,
                                    lease_until = NULL,
                                    lease_generation = lease_generation + 1,
                                    version = version + 1
                                WHERE tenant_id = :tid AND order_id = :oid
                                """)
                        .param("tid", store.tenantId())
                        .param("oid", order2Id)
                        .update();
                return null;
            });
            return new CreateOrderOutcome.Created(
                    "order_stale_late", cmd.amountPaise(), cmd.currency(), cmd.receipt(), "created");
        });
        assertThatThrownBy(() -> paymentInitiationService.initiate(
                        shopper, store.tenantId(), order2Id, List.of(), "stale-fence-1"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.PAYMENT_INITIATION_IN_PROGRESS);

        PaymentAttempt afterFence = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> attemptRepository
                        .lockByOrderIdForUpdate(store.tenantId(), order2Id)
                        .getFirst());
        assertThat(afterFence.providerOrderId()).isEqualTo("order_reconciled_winner");

        // 3. Expired reservation hold rejects new initiation with zero provider calls.
        OrderPlacementExecution order3 = placeAccountPrepaidOrder(s, store, 100_000L, 10);
        UUID order3Id = order3.response().orderId();
        fakeProvider.reset();
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.stock_reservation_groups
                            SET status = 'EXPIRED', resolved_at = now(), updated_at = now()
                            WHERE tenant_id = :tid AND order_id = :oid
                            """)
                    .param("tid", store.tenantId())
                    .param("oid", order3Id)
                    .update();
            return null;
        });
        assertThatThrownBy(() ->
                        paymentInitiationService.initiate(shopper, store.tenantId(), order3Id, List.of(), "exp-hold-1"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.STOCK_UNAVAILABLE);
        assertThat(fakeProvider.createOrderCallCount()).isZero();
    }

    private void configureLiveConnection(AuthenticatedActor owner, UUID tenantId, String accountId) {
        connectionService.configureOrRotateConnection(
                owner,
                tenantId,
                new ConfigurePaymentConnectionRequest(
                        PaymentProvider.RAZORPAY,
                        PaymentMode.LIVE,
                        accountId,
                        "rzp_live_kit6b20001",
                        "sec_live_kit6b2_secret_01",
                        "whsec_live_kit6b2_01"),
                null);
    }

    private OrderPlacementExecution placeAccountPrepaidOrder(
            DualTenantScenario s, StoreFixture store, long pricePaise, int stockQty) {
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        UUID taxRuleId = UUID.randomUUID();

        UUID originId = suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            Instant now = clock.instant();
            UUID locId = ensureStoreInfraSeeded(store.tenantId(), taxRuleId, now);
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, hsn_code, country_of_origin,
                                cod_allowed, published_at, version, created_at, updated_at
                            ) VALUES (
                                :pid, :tid, 'Payment Jersey', :slug, 'PUBLISHED', 'STANDARD', '61091000', 'IN',
                                false, :now, 1, :now, :now
                            )
                            """)
                    .param("pid", prodId)
                    .param("tid", store.tenantId())
                    .param("slug", "pay-jersey-" + prodId.toString().substring(0, 8))
                    .param("now", now.atOffset(java.time.ZoneOffset.UTC))
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise, currency,
                                active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :vid, :tid, :pid, :sku, 'SIZE:M', :price, 'INR',
                                true, 250, 1, :now, :now
                            )
                            """)
                    .param("vid", varId)
                    .param("tid", store.tenantId())
                    .param("pid", prodId)
                    .param("sku", "PAY-M-" + varId.toString().substring(0, 6).toUpperCase(java.util.Locale.ROOT))
                    .param("price", pricePaise)
                    .param("now", now.atOffset(java.time.ZoneOffset.UTC))
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.inventory_items (
                                id, tenant_id, variant_id, location_id, on_hand, reserved, allocated, quarantine,
                                threshold, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :vid, :lid, :onHand, 0, 0, 0, 1, 1, :now, :now
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", store.tenantId())
                    .param("vid", varId)
                    .param("lid", locId)
                    .param("onHand", stockQty)
                    .param("now", now.atOffset(java.time.ZoneOffset.UTC))
                    .update();
            return locId;
        });

        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());
        UUID existingAddrId = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id FROM public.customer_addresses WHERE tenant_id = :tid LIMIT 1")
                        .param("tid", store.tenantId())
                        .query(UUID.class)
                        .optional()
                        .orElse(null));
        UUID addressId = existingAddrId != null
                ? existingAddrId
                : addressService
                        .createAddress(
                                shopper,
                                store.tenantId(),
                                new CreateCustomerAddressRequest(
                                        "Pay Shopper",
                                        "9876543210",
                                        "10 MG Road",
                                        null,
                                        "Bengaluru",
                                        "KA",
                                        "560001",
                                        "IN",
                                        true))
                        .id();
        MockHttpServletRequest mockReq = new MockHttpServletRequest();
        mockReq.setRemoteAddr("198.51.100.1");
        var cart = cartService.addItem(
                shopper,
                store.tenantId(),
                new AddCartItemRequest(varId, 1, List.of()),
                mockReq,
                new MockHttpServletResponse());
        var quote = quoteService.createQuote(
                shopper,
                store.tenantId(),
                new CreateCheckoutQuoteRequest(cart.version(), addressId, null, PaymentMethod.PREPAID),
                mockReq,
                new MockHttpServletResponse());
        return checkoutOrderService.placeOrder(
                shopper,
                store.tenantId(),
                null,
                "place-order-" + UUID.randomUUID(),
                new PlaceOrderRequest(quote.quoteId(), "pay@example.com", "9876543210"));
    }

    private UUID ensureStoreInfraSeeded(UUID tenantId, UUID taxRuleId, Instant now) {
        UUID existingLoc = jdbcClient
                .sql("SELECT id FROM public.stock_locations WHERE tenant_id = :tid AND active = true LIMIT 1")
                .param("tid", tenantId)
                .query(UUID.class)
                .optional()
                .orElse(null);
        if (existingLoc != null) {
            return existingLoc;
        }
        UUID locId = UUID.randomUUID();
        jdbcClient
                .sql("""
                        INSERT INTO public.stock_locations (
                            id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                            country_code, active, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :code, 'Main WH', '1 Main St', 'Bengaluru', 'KA', '560001',
                            'IN', true, 1, :now, :now
                        )
                        """)
                .param("id", locId)
                .param("tid", tenantId)
                .param("code", "wh-" + locId.toString().substring(0, 6))
                .param("now", now.atOffset(java.time.ZoneOffset.UTC))
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.tax_rules (
                            id, tenant_id, tax_class, hsn_code, min_unit_price_paise, max_unit_price_paise,
                            gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, 'STANDARD', '61091000', 0, NULL, 1200,
                            :from, NULL, 'ACTIVE', 1, :now, :now
                        )
                        """)
                .param("id", taxRuleId)
                .param("tid", tenantId)
                .param("from", now.minusSeconds(3600).atOffset(java.time.ZoneOffset.UTC))
                .param("now", now.atOffset(java.time.ZoneOffset.UTC))
                .update();
        jdbcClient
                .sql("""
                        INSERT INTO public.shipping_zones (
                            id, tenant_id, name, postal_rules, method, rate_rules, cod_rules,
                            active, version, created_at, updated_at
                        ) VALUES (
                            :id, :tid, :name, '{"pins":["560001"]}'::jsonb, 'FLAT',
                            '{"flatChargePaise":0}'::jsonb, '{"enabled":false}'::jsonb,
                            true, 1, :now, :now
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("name", "Zone-" + locId.toString().substring(0, 6))
                .param("now", now.atOffset(java.time.ZoneOffset.UTC))
                .update();
        return locId;
    }

    private AuthenticatedActor merchantOwnerActor(UUID userId) {
        return new AuthenticatedActor(
                userId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);
    }

    private static AuthenticatedActor shopperActor(UUID tenantId, UUID userId) {
        return new AuthenticatedActor(
                userId, AuthAudience.SHOPPER, AuthSessionState.AUTHENTICATED, tenantId, UUID.randomUUID(), null, false);
    }
}
