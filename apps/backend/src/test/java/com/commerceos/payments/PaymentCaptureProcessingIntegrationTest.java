package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.domain.Coupon;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.internal.persistence.CouponJdbcRepository;
import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.application.OrderCancellationDtos.CreateCancellationRequest;
import com.commerceos.orders.application.OrderCancellationService;
import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.MerchantPaymentConnectionService;
import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.application.PaymentCaptureProcessor;
import com.commerceos.payments.application.PaymentCaptureProcessor.CaptureProcessingResult;
import com.commerceos.payments.application.PaymentCaptureProcessor.ProcessPaymentObservationCommand;
import com.commerceos.payments.application.PaymentDtos.PaymentAttemptResponse;
import com.commerceos.payments.application.PaymentDtos.PaymentVerificationResponse;
import com.commerceos.payments.application.PaymentDtos.VerifyPaymentRequest;
import com.commerceos.payments.application.PaymentInitiationService;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.application.PaymentVerificationService;
import com.commerceos.payments.application.WebhookProcessingService;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionSource;
import com.commerceos.payments.domain.PaymentTransactionType;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.domain.WebhookEventStatus;
import com.commerceos.payments.internal.gateway.FakePaymentProviderAdapter;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.payments.internal.persistence.WebhookEventJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full-stack Batch 6C.2 integration suite covering authoritative capture confirmation across
 * webhooks and checkout verification, base + physical component inventory allocation, coupon
 * redemption, concurrent verify/webhook races, out-of-order protection, duplicate excess captures,
 * mismatches, cancelled order captures, {@code RESTRICTED} tenant continuity, Phase 6B attempt
 * healing, and crash-safe Stage-1 capture durability.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PaymentCaptureProcessingIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6C2_4mK9x";
    private static final String MIGRATION_PW = "TestMig6C2_7qL2v";
    private static final String RUNTIME_PW = "TestApp6C2_9tR5w";
    private static final String KEY_ID = "rzp_live_Cap6C21234";
    private static final String ACCOUNT_ID = "acc_capture_6c2_a";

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
        registry.add("commerceos.payments.fake-adapter-enabled", () -> "true");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private IsolationTestSupport.MutableIsolationClock clock;

    @Autowired
    private MerchantPaymentConnectionService connectionService;

    @Autowired
    private PaymentInitiationService initiationService;

    @Autowired
    private PaymentVerificationService verificationService;

    @Autowired
    private WebhookProcessingService webhookProcessingService;

    @Autowired
    private PaymentCaptureProcessor captureProcessor;

    @Autowired
    private OrderCancellationService cancellationService;

    @Autowired
    private PaymentTransactionJdbcRepository txRepository;

    @Autowired
    private RefundRecordJdbcRepository refundRepository;

    @Autowired
    private WebhookEventJdbcRepository webhookRepository;

    @Autowired
    private FakePaymentProviderAdapter fakeProvider;

    @Autowired
    private CartService cartService;

    @Autowired
    private CheckoutQuoteService quoteService;

    @Autowired
    private CheckoutOrderService checkoutOrderService;

    @Autowired
    private CustomerAddressService addressService;

    @Autowired
    private CouponJdbcRepository couponRepository;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    private String keySecret;
    private String webhookSecret;

    @BeforeEach
    void resetState() throws Exception {
        fakeProvider.reset();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        keySecret = "test-key-secret-" + UUID.randomUUID();
        webhookSecret = "test-webhook-secret-" + UUID.randomUUID();
    }

    @Test
    void normalWebhookCaptureConfirmsOrderAllocatesComponentStockRedeemsCouponAndVerifyReplaysCleanly()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cap1.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        FixtureIds fixture = seedFullCatalogAndCoupon(store.tenantId(), "SAVE6C2", 5, 2, 10, 10);
        String connRef = configureTestConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);

        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());
        OrderPlacementExecution placed = placeConfiguredPrepaidOrder(store.tenantId(), shopper, fixture, 2, "SAVE6C2");
        UUID orderId = placed.response().orderId();
        PaymentAttemptResponse attempt =
                initiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "init-cap1");

        String payId = "pay_cap_full_01";
        long expectedPaise = attempt.expectedAmountPaise();
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                payId, attempt.providerOrderId(), expectedPaise, "INR", "captured", true, null, null));

        // Deliver payment.captured signed webhook -> worker processes it cleanly.
        UUID webhookEventId = deliverSignedWebhook(
                connRef,
                "evt_cap_full_01",
                webhookCapturedJson(ACCOUNT_ID, attempt.providerOrderId(), payId, expectedPaise));
        var batch = webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-6c2-1", 10);
        assertThat(batch.claimed()).isEqualTo(1);
        assertThat(batch.processed()).isEqualTo(1);

        // Verify commercial order, stock allocations (base + physical add-on component), coupon redemption & ledger.
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            String orderStatus = jdbcClient
                    .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", orderId)
                    .query(String.class)
                    .single();
            assertThat(orderStatus).isEqualTo(OrderStatus.CONFIRMED.name());

            int allocatedQty = jdbcClient
                    .sql("SELECT allocated_qty FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", orderId)
                    .query(Integer.class)
                    .single();
            assertThat(allocatedQty).isEqualTo(2);

            String groupStatus = jdbcClient
                    .sql(
                            "SELECT status FROM public.stock_reservation_groups WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", orderId)
                    .query(String.class)
                    .single();
            assertThat(groupStatus).isEqualTo(ReservationStatus.ALLOCATED.name());

            int baseAllocated = jdbcClient
                    .sql("SELECT allocated FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fixture.baseVariantId())
                    .query(Integer.class)
                    .single();
            int compAllocated = jdbcClient
                    .sql("SELECT allocated FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fixture.componentVariantId())
                    .query(Integer.class)
                    .single();
            assertThat(baseAllocated).isEqualTo(2);
            assertThat(compAllocated).isEqualTo(2);

            String couponState = jdbcClient
                    .sql("SELECT state FROM public.coupon_redemptions WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", orderId)
                    .query(String.class)
                    .single();
            assertThat(couponState).isEqualTo("REDEEMED");

            Map<String, Object> counterRow = jdbcClient
                    .sql("SELECT reserved_count, redeemed_count, overage_redeemed_count FROM public.coupon_counters "
                            + "WHERE tenant_id = :tid AND coupon_id = :cid AND counter_scope = 'GLOBAL'")
                    .param("tid", store.tenantId())
                    .param("cid", fixture.couponId())
                    .query()
                    .singleRow();
            assertThat(((Number) counterRow.get("reserved_count")).intValue()).isZero();
            assertThat(((Number) counterRow.get("redeemed_count")).intValue()).isEqualTo(1);
            assertThat(((Number) counterRow.get("overage_redeemed_count")).intValue())
                    .isZero();

            List<PaymentTransaction> txs = txRepository.findByOrderId(store.tenantId(), orderId);
            assertThat(txs).hasSize(1);
            assertThat(txs.getFirst().commercialStatus()).isEqualTo(CommercialProcessingStatus.CONFIRMED_ORDER);
            assertThat(txs.getFirst().authoritativeSource()).isEqualTo(PaymentTransactionSource.WEBHOOK);
            assertThat(txs.getFirst().providerPaymentId()).isEqualTo(payId);

            assertThat(refundRepository.findByOrderId(store.tenantId(), orderId))
                    .isEmpty();
            assertThat(webhookRepository
                            .findById(store.tenantId(), webhookEventId)
                            .orElseThrow()
                            .status())
                    .isEqualTo(WebhookEventStatus.PROCESSED);

            Long outboxConfirmedCount = jdbcClient
                    .sql("SELECT count(*) FROM public.outbox_events WHERE tenant_id = :tid "
                            + "AND type IN ('orders.confirmed.v1', 'payments.captured.v1')")
                    .param("tid", store.tenantId())
                    .query(Long.class)
                    .single();
            assertThat(outboxConfirmedCount).isGreaterThanOrEqualTo(2L);
            return null;
        });

        // Replay verify API afterwards -> idempotent, confirms orderConfirmedByVerification = true, zero duplicate
        // stock!
        String sig = hmacHex(keySecret, attempt.providerOrderId() + "|" + payId);
        PaymentVerificationResponse verifyRes = verificationService.verifyCheckoutPayment(
                shopper,
                store.tenantId(),
                List.of(),
                new VerifyPaymentRequest(attempt.attemptId(), attempt.providerOrderId(), payId, sig));
        assertThat(verifyRes.state()).isEqualTo(PaymentAttemptState.CAPTURED);
        assertThat(verifyRes.orderConfirmedByVerification()).isTrue();
    }

    @Test
    void orderPaidFallbackAndOutOfOrderNonCaptureEventsPreserveCapturedState() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cap2.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        FixtureIds fixture = seedFullCatalogAndCoupon(store.tenantId(), "ORDPAID1", 5, 2, 10, 10);
        String connRef = configureTestConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);

        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());
        OrderPlacementExecution placed = placeConfiguredPrepaidOrder(store.tenantId(), shopper, fixture, 1, null);
        UUID orderId = placed.response().orderId();
        PaymentAttemptResponse attempt =
                initiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "init-ordpaid");

        String payId = "pay_order_paid_01";
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                payId, attempt.providerOrderId(), attempt.expectedAmountPaise(), "INR", "captured", true, null, null));

        // Send order.paid payload containing only order entity (triggers fetchCapturedOrderPaymentFallback).
        String orderPaidOnlyJson = """
                {
                  "event": "order.paid",
                  "account_id": "%s",
                  "created_at": 1765121000,
                  "payload": { "order": { "entity": { "id": "%s", "amount": %d, "currency": "INR", "status": "paid" } } }
                }
                """.formatted(ACCOUNT_ID, attempt.providerOrderId(), attempt.expectedAmountPaise());
        deliverSignedWebhook(connRef, "evt_ord_paid_01", orderPaidOnlyJson);
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-6c2-2", 10);

        // Now deliver out-of-order payment.authorized and payment.failed webhooks for the same order!
        String authJson = """
                {
                  "event": "payment.authorized",
                  "account_id": "%s",
                  "created_at": 1765121010,
                  "payload": { "payment": { "entity": { "id": "%s", "order_id": "%s", "amount": %d, "currency": "INR", "status": "authorized", "captured": false } } }
                }
                """.formatted(ACCOUNT_ID, payId, attempt.providerOrderId(), attempt.expectedAmountPaise());
        String failedJson = """
                {
                  "event": "payment.failed",
                  "account_id": "%s",
                  "created_at": 1765121020,
                  "payload": { "payment": { "entity": { "id": "pay_other_fail_99", "order_id": "%s", "amount": %d, "currency": "INR", "status": "failed", "captured": false, "error_code": "BAD_REQUEST_ERROR" } } }
                }
                """.formatted(ACCOUNT_ID, attempt.providerOrderId(), attempt.expectedAmountPaise());
        deliverSignedWebhook(connRef, "evt_late_auth_01", authJson);
        deliverSignedWebhook(connRef, "evt_late_fail_01", failedJson);
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-6c2-2", 10);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            String orderStatus = jdbcClient
                    .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", orderId)
                    .query(String.class)
                    .single();
            assertThat(orderStatus).isEqualTo(OrderStatus.CONFIRMED.name());

            String attemptState = jdbcClient
                    .sql("SELECT state FROM public.payment_attempts WHERE tenant_id = :tid AND id = :aid")
                    .param("tid", store.tenantId())
                    .param("aid", attempt.attemptId())
                    .query(String.class)
                    .single();
            assertThat(attemptState).isEqualTo(PaymentAttemptState.CAPTURED.name());

            List<PaymentTransaction> txs = txRepository.findByOrderId(store.tenantId(), orderId);
            assertThat(txs)
                    .anyMatch(t -> t.type() == PaymentTransactionType.CAPTURE
                            && t.commercialStatus() == CommercialProcessingStatus.CONFIRMED_ORDER);
            assertThat(txs)
                    .anyMatch(t -> t.type() == PaymentTransactionType.AUTHORIZATION
                            && t.commercialStatus() == CommercialProcessingStatus.IGNORED_NON_CAPTURE);
            assertThat(txs)
                    .anyMatch(t -> t.type() == PaymentTransactionType.FAILED
                            && t.commercialStatus() == CommercialProcessingStatus.IGNORED_NON_CAPTURE);
            return null;
        });
    }

    @Test
    void concurrentWebhookAndVerifyRaceConfirmsOnceAndExcessDuplicateCaptureCreatesRefundObligation() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cap3.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        FixtureIds fixture = seedFullCatalogAndCoupon(store.tenantId(), "RACE6C2", 5, 2, 10, 10);
        String connRef = configureTestConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);

        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());
        OrderPlacementExecution placed = placeConfiguredPrepaidOrder(store.tenantId(), shopper, fixture, 1, null);
        UUID orderId = placed.response().orderId();
        PaymentAttemptResponse attempt =
                initiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "init-race");

        String payPrimary = "pay_race_primary_1";
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                payPrimary,
                attempt.providerOrderId(),
                attempt.expectedAmountPaise(),
                "INR",
                "captured",
                true,
                null,
                null));
        deliverSignedWebhook(
                connRef,
                "evt_race_1",
                webhookCapturedJson(ACCOUNT_ID, attempt.providerOrderId(), payPrimary, attempt.expectedAmountPaise()));

        String sig = hmacHex(keySecret, attempt.providerOrderId() + "|" + payPrimary);
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<PaymentVerificationResponse> verifyFuture =
                    pool.submit((Callable<PaymentVerificationResponse>) () -> {
                        gate.await(5, TimeUnit.SECONDS);
                        return verificationService.verifyCheckoutPayment(
                                shopper,
                                store.tenantId(),
                                List.of(),
                                new VerifyPaymentRequest(
                                        attempt.attemptId(), attempt.providerOrderId(), payPrimary, sig));
                    });
            Future<WebhookProcessingService.BatchOutcome> webhookFuture = pool.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                return webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-race", 5);
            });
            gate.countDown();

            PaymentVerificationResponse vr = verifyFuture.get(15, TimeUnit.SECONDS);
            WebhookProcessingService.BatchOutcome bo = webhookFuture.get(15, TimeUnit.SECONDS);
            assertThat(vr.state()).isEqualTo(PaymentAttemptState.CAPTURED);
            assertThat(vr.orderConfirmedByVerification()).isTrue();
            assertThat(bo.processed()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        // Scenario C: Distinct second payment captured for ALREADY funded order -> DUPLICATE_EXCESS_CAPTURE +
        // refunds(REQUESTED).
        String payExcess = "pay_excess_dup_2";
        deliverSignedWebhook(
                connRef,
                "evt_excess_2",
                webhookCapturedJson(ACCOUNT_ID, attempt.providerOrderId(), payExcess, attempt.expectedAmountPaise()));
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-excess", 5);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            assertThat(txRepository.findOrderFundingTransaction(store.tenantId(), orderId))
                    .isPresent()
                    .get()
                    .extracting(PaymentTransaction::providerPaymentId)
                    .isEqualTo(payPrimary);

            PaymentTransaction excessTx = txRepository.findByOrderId(store.tenantId(), orderId).stream()
                    .filter(t -> payExcess.equals(t.providerPaymentId()))
                    .findFirst()
                    .orElseThrow();
            assertThat(excessTx.commercialStatus()).isEqualTo(CommercialProcessingStatus.DUPLICATE_EXCESS_CAPTURE);
            assertThat(excessTx.exceptionCode()).isEqualTo("EXCESS_DUPLICATE_CAPTURE");

            Boolean exceptionFlag = jdbcClient
                    .sql("SELECT exception_flag FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", orderId)
                    .query(Boolean.class)
                    .single();
            assertThat(exceptionFlag).isTrue();

            List<RefundRecord> refunds = refundRepository.findByOrderId(store.tenantId(), orderId);
            assertThat(refunds).hasSize(1);
            RefundRecord r = refunds.getFirst();
            assertThat(r.status()).isEqualTo(RefundStatus.REQUESTED);
            assertThat(r.refundChannel()).isEqualTo(RefundChannel.GATEWAY);
            assertThat(r.amountPaise()).isEqualTo(attempt.expectedAmountPaise());
            assertThat(r.providerPaymentId()).isEqualTo(payExcess);
            assertThat(r.reasonCode()).isEqualTo("EXCESS_DUPLICATE_CAPTURE");
            return null;
        });
    }

    @Test
    void explicitCancellationOfCapturedOrderCreatesOneDurableRecoveryObligation() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cancel.capture@commerceos.test");
        StoreFixture store = scenario.kitroom();
        FixtureIds fixture = seedFullCatalogAndCoupon(store.tenantId(), "CANCELCAP", 5, 2, 10, 10);
        String connectionRef = configureTestConnection(scenario.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), scenario.kitroomShopper().userId());

        OrderPlacementExecution placed = placeConfiguredPrepaidOrder(store.tenantId(), shopper, fixture, 1, null);
        UUID orderId = placed.response().orderId();
        PaymentAttemptResponse attempt =
                initiationService.initiate(shopper, store.tenantId(), orderId, List.of(), "init-cancel-captured");
        deliverSignedWebhook(
                connectionRef,
                "evt_cancel_captured_1",
                webhookCapturedJson(
                        ACCOUNT_ID, attempt.providerOrderId(), "pay_cancel_captured_1", attempt.expectedAmountPaise()));
        var capture = webhookProcessingService.processDueEventsForTenant(store.tenantId(), "cancel-capture-worker", 10);
        assertThat(capture.processed()).isEqualTo(1);

        var cancellation = cancellationService.requestShopperCancellation(
                shopper,
                store.tenantId(),
                orderId,
                List.of(),
                "cancel-captured-order-1",
                new CreateCancellationRequest("Customer cancelled captured order", List.of()));
        assertThat(cancellation.status()).isEqualTo(CancellationRequestStatus.RECOVERY_REQUIRED);
        assertThat(cancellation.financialRecoveryPending()).isTrue();
        assertThat(cancellation.financialRecoveryReference()).isNotNull();
        assertThat(cancellation.orderStatus()).isEqualTo(OrderStatus.CANCELLED);

        var replay = cancellationService.requestShopperCancellation(
                shopper,
                store.tenantId(),
                orderId,
                List.of(),
                "cancel-captured-order-1",
                new CreateCancellationRequest("Customer cancelled captured order", List.of()));
        assertThat(replay.id()).isEqualTo(cancellation.id());
        assertThat(replay.idempotentReplay()).isTrue();

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            PaymentTransaction funding = txRepository
                    .findOrderFundingTransaction(store.tenantId(), orderId)
                    .orElseThrow();
            assertThat(refundRepository.findByOrderId(store.tenantId(), orderId))
                    .singleElement()
                    .extracting(
                            RefundRecord::paymentTransactionId,
                            RefundRecord::amountPaise,
                            RefundRecord::status,
                            RefundRecord::reasonCode)
                    .containsExactly(
                            funding.id(), attempt.expectedAmountPaise(), RefundStatus.REQUESTED, "ORDER_CANCELLATION");
            return null;
        });
    }

    @Test
    void mismatchCancelledRestrictedPhase6bHealingAndStageOneDurabilityBehaveAtomically() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cap4.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        FixtureIds fixture = seedFullCatalogAndCoupon(store.tenantId(), "EDGE6C2", 5, 2, 10, 10);
        String connRef = configureTestConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        // Case A: Captured amount mismatch via webhook -> REFUND_REQUIRED + refunds(REQUESTED) + orders.exception_flag
        // = true
        OrderPlacementExecution placedMismatch =
                placeConfiguredPrepaidOrder(store.tenantId(), shopper, fixture, 1, null);
        PaymentAttemptResponse attMismatch = initiationService.initiate(
                shopper, store.tenantId(), placedMismatch.response().orderId(), List.of(), "init-mismatch");
        deliverSignedWebhook(
                connRef,
                "evt_mismatch_1",
                webhookCapturedJson(
                        ACCOUNT_ID,
                        attMismatch.providerOrderId(),
                        "pay_mismatch_1",
                        attMismatch.expectedAmountPaise() - 100));
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-edge", 10);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            assertThat(txRepository.findByOrderId(
                            store.tenantId(), placedMismatch.response().orderId()))
                    .singleElement()
                    .extracting(PaymentTransaction::commercialStatus, PaymentTransaction::exceptionCode)
                    .containsExactly(CommercialProcessingStatus.REFUND_REQUIRED, "AMOUNT_MISMATCH");
            assertThat(refundRepository.findByOrderId(
                            store.tenantId(), placedMismatch.response().orderId()))
                    .singleElement()
                    .extracting(RefundRecord::status, RefundRecord::reasonCode)
                    .containsExactly(RefundStatus.REQUESTED, "AMOUNT_MISMATCH");
            return null;
        });

        // Case B: Captured payment on CANCELLED order -> REFUND_REQUIRED (CAPTURE_ON_CANCELLED_ORDER) +
        // refunds(REQUESTED)
        OrderPlacementExecution placedCancelled =
                placeConfiguredPrepaidOrder(store.tenantId(), shopper, fixture, 1, null);
        UUID cancelledOrderId = placedCancelled.response().orderId();
        PaymentAttemptResponse attCancelled =
                initiationService.initiate(shopper, store.tenantId(), cancelledOrderId, List.of(), "init-cancelled");
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.orders SET status = 'CANCELLED', cancelled_at = now() WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", cancelledOrderId)
                    .update();
            return null;
        });
        deliverSignedWebhook(
                connRef,
                "evt_cancelled_1",
                webhookCapturedJson(
                        ACCOUNT_ID,
                        attCancelled.providerOrderId(),
                        "pay_cancelled_1",
                        attCancelled.expectedAmountPaise()));
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-edge", 10);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            String status = jdbcClient
                    .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", cancelledOrderId)
                    .query(String.class)
                    .single();
            assertThat(status).isEqualTo(OrderStatus.CANCELLED.name());
            assertThat(refundRepository.findByOrderId(store.tenantId(), cancelledOrderId))
                    .singleElement()
                    .extracting(RefundRecord::status, RefundRecord::reasonCode)
                    .containsExactly(RefundStatus.REQUESTED, "CAPTURE_ON_CANCELLED_ORDER");
            return null;
        });

        // Case C: Pre-existing Phase 6B CAPTURED attempt without payment_transactions + Stage-1 rollback durability
        // check
        OrderPlacementExecution placedLegacy6b =
                placeConfiguredPrepaidOrder(store.tenantId(), shopper, fixture, 1, null);
        UUID legacyOrderId = placedLegacy6b.response().orderId();
        PaymentAttemptResponse attLegacy =
                initiationService.initiate(shopper, store.tenantId(), legacyOrderId, List.of(), "init-6b-legacy");
        String pay6b = "pay_6b_unprocessed_1";
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.payment_attempts SET state = 'CAPTURED', provider_payment_id = :pid, "
                            + "provider_payment_status = 'captured', signature_verified = true, verified_at = now() "
                            + "WHERE tenant_id = :tid AND id = :aid")
                    .param("pid", pay6b)
                    .param("tid", store.tenantId())
                    .param("aid", attLegacy.attemptId())
                    .update();
            jdbcClient
                    .sql("UPDATE public.stock_reservation_groups SET status = 'RELEASED', resolved_at = now() "
                            + "WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", legacyOrderId)
                    .update();
            return null;
        });
        assertThatThrownBy(() -> captureProcessor.processObservation(new ProcessPaymentObservationCommand(
                        store.tenantId(),
                        null,
                        attLegacy.attemptId(),
                        attLegacy.providerOrderId(),
                        pay6b,
                        "captured",
                        true,
                        attLegacy.expectedAmountPaise(),
                        "INR",
                        ACCOUNT_ID,
                        PaymentMode.LIVE,
                        true,
                        PaymentTransactionSource.VERIFY_API,
                        null,
                        null,
                        null,
                        clock.instant(),
                        ActorType.SYSTEM,
                        "test-stage1",
                        "corr-stage1")))
                .isInstanceOf(CommerceOsException.class);

        // Stage-1 PENDING_PROCESSING capture MUST survive Stage-2 rollback!
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            assertThat(txRepository.findByOrderId(store.tenantId(), legacyOrderId))
                    .singleElement()
                    .extracting(PaymentTransaction::commercialStatus)
                    .isEqualTo(CommercialProcessingStatus.PENDING_PROCESSING);
            jdbcClient
                    .sql("UPDATE public.stock_reservation_groups SET status = 'ACTIVE', resolved_at = NULL "
                            + "WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", legacyOrderId)
                    .update();
            return null;
        });

        // Healing replay via verifyCheckoutPayment finds PENDING_PROCESSING and finishes confirming order!
        verifyPhase6bHealingReplay(shopper, store.tenantId(), attLegacy, pay6b);
    }

    @Test
    void restrictedTenantContinuityProcessesCapturedWebhookCleanly() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cap5.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        FixtureIds fixture = seedFullCatalogAndCoupon(store.tenantId(), "RESTR6C2", 5, 2, 10, 10);
        String connRef = configureTestConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        OrderPlacementExecution placedRestricted =
                placeConfiguredPrepaidOrder(store.tenantId(), shopper, fixture, 1, null);
        UUID restrictedOrderId = placedRestricted.response().orderId();
        PaymentAttemptResponse attRestricted =
                initiationService.initiate(shopper, store.tenantId(), restrictedOrderId, List.of(), "init-restricted");
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.tenants SET status = 'RESTRICTED' WHERE id = :tid")
                    .param("tid", store.tenantId())
                    .update();
            return null;
        });
        deliverSignedWebhook(
                connRef,
                "evt_restricted_1",
                webhookCapturedJson(
                        ACCOUNT_ID,
                        attRestricted.providerOrderId(),
                        "pay_restricted_1",
                        attRestricted.expectedAmountPaise()));
        CaptureProcessingResult restrictedOutcome = captureProcessor.finalizePendingCaptureTransaction(
                store.tenantId(), UUID.randomUUID(), ActorType.SYSTEM, "noop", null);
        assertThat(restrictedOutcome.matchedAttempt()).isFalse();
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-restricted", 5);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            String status = jdbcClient
                    .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", restrictedOrderId)
                    .query(String.class)
                    .single();
            assertThat(status).isEqualTo(OrderStatus.CONFIRMED.name());
            return null;
        });
    }

    private void verifyPhase6bHealingReplay(
            AuthenticatedActor shopper, UUID tenantId, PaymentAttemptResponse attLegacy, String pay6b)
            throws Exception {
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                pay6b,
                attLegacy.providerOrderId(),
                attLegacy.expectedAmountPaise(),
                "INR",
                "captured",
                true,
                null,
                null));
        String sig6b = hmacHex(keySecret, attLegacy.providerOrderId() + "|" + pay6b);
        PaymentVerificationResponse healedRes = verificationService.verifyCheckoutPayment(
                shopper,
                tenantId,
                List.of(),
                new VerifyPaymentRequest(attLegacy.attemptId(), attLegacy.providerOrderId(), pay6b, sig6b));
        assertThat(healedRes.orderConfirmedByVerification()).isTrue();
    }

    private String configureTestConnection(UUID ownerId, UUID tenantId, String externalAccountId) {
        AuthenticatedActor owner = new AuthenticatedActor(
                ownerId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);
        return connectionService
                .configureOrRotateConnection(
                        owner,
                        tenantId,
                        new ConfigurePaymentConnectionRequest(
                                PaymentProvider.RAZORPAY,
                                PaymentMode.LIVE,
                                externalAccountId,
                                KEY_ID,
                                keySecret,
                                webhookSecret),
                        null)
                .connectionRef();
    }

    private UUID deliverSignedWebhook(String connRef, String eventId, String rawJson) throws Exception {
        byte[] bytes = rawJson.getBytes(StandardCharsets.UTF_8);
        String sig = hmacHex(webhookSecret, rawJson);
        MvcResult res = suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connRef)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Event-Id", eventId)
                        .header("X-Razorpay-Signature", sig)
                        .content(bytes))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("webhookEventId")
                .asString());
    }

    private static String webhookCapturedJson(String accountId, String rzpOrderId, String rzpPayId, long amountPaise) {
        return """
                {
                  "event": "payment.captured",
                  "account_id": "%s",
                  "created_at": 1765120500,
                  "payload": {
                    "payment": {
                      "entity": {
                        "id": "%s",
                        "order_id": "%s",
                        "amount": %d,
                        "currency": "INR",
                        "status": "captured",
                        "captured": true
                      }
                    }
                  }
                }
                """.formatted(accountId, rzpPayId, rzpOrderId, amountPaise);
    }

    private FixtureIds seedFullCatalogAndCoupon(
            UUID tenantId, String couponCode, int usageCap, int perCustomerCap, int baseStock, int compStock) {
        UUID locId = UUID.randomUUID();
        UUID baseProductId = UUID.randomUUID();
        UUID baseVariantId = UUID.randomUUID();
        UUID compProductId = UUID.randomUUID();
        UUID compVariantId = UUID.randomUUID();
        UUID addonDefId = UUID.randomUUID();
        UUID couponId = UUID.randomUUID();
        Instant now = clock.instant();
        OffsetDateTime odt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        String prefix = "29ABCDE1234F1Z";
        String gstin = prefix + GstinValidator.computeCheckDigit(prefix);

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET gst_registration_type='REGULAR', gstin=:gstin, "
                            + "registered_state_code='KA', tax_inclusive_pricing=false, cod_enabled=false "
                            + "WHERE tenant_id=:tid")
                    .param("gstin", gstin)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                                    + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'wh-6c2', 'Main WH', '1 Main St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, :now, :now)")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'Pro Jersey', 'pro-jersey', 'PUBLISHED', :tc, '61091000', 'IN', false, :now, 1, :now, :now)")
                    .param("id", baseProductId)
                    .param("tid", tenantId)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'PJ-L', 'SIZE:L', 100000, NULL, 'INR', true, 250, 1, :now, :now)")
                    .param("id", baseVariantId)
                    .param("tid", tenantId)
                    .param("pid", baseProductId)
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'Gift Tin', 'gift-tin', 'PUBLISHED', :tc, '61091000', 'IN', false, :now, 1, :now, :now)")
                    .param("id", compProductId)
                    .param("tid", tenantId)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'TIN-01', 'DEFAULT', 15000, NULL, 'INR', true, 100, 1, :now, :now)")
                    .param("id", compVariantId)
                    .param("tid", tenantId)
                    .param("pid", compProductId)
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.addon_definitions (id, tenant_id, code, type, label, price_paise, currency, "
                                    + "validation_schema, component_variant_id, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'gift_tin', 'OPTION_COMPONENT', 'Collector Gift Tin', 15000, 'INR', "
                                    + "'{}'::jsonb, :compVar, true, 1, :now, :now)")
                    .param("id", addonDefId)
                    .param("tid", tenantId)
                    .param("compVar", compVariantId)
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.product_addons (id, tenant_id, product_id, addon_id, addon_type, "
                            + "constraints, position, created_at) "
                            + "VALUES (:id, :tid, :pid, :aid, 'OPTION_COMPONENT', '{}'::jsonb, 1, :now)")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("pid", baseProductId)
                    .param("aid", addonDefId)
                    .param("now", odt)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                                    + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :vid, :lid, :onHand, 0, 0, 0, 2, false, 1, :now, :now)")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", baseVariantId)
                    .param("lid", locId)
                    .param("onHand", baseStock)
                    .param("now", odt)
                    .update();
            insertInventoryItem(tenantId, compVariantId, locId, compStock, odt);
            seedTaxShippingAndCoupon(tenantId, couponId, couponCode, usageCap, perCustomerCap, now, odt);
            return null;
        });
        return new FixtureIds(baseVariantId, compVariantId, addonDefId, couponId);
    }

    private void insertInventoryItem(UUID tenantId, UUID variantId, UUID locId, int onHand, OffsetDateTime odt) {
        jdbcClient
                .sql("INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                        + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, :vid, :lid, :onHand, 0, 0, 0, 2, false, 1, :now, :now)")
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("vid", variantId)
                .param("lid", locId)
                .param("onHand", onHand)
                .param("now", odt)
                .update();
    }

    private void seedTaxShippingAndCoupon(
            UUID tenantId,
            UUID couponId,
            String couponCode,
            int usageCap,
            int perCustomerCap,
            Instant now,
            OffsetDateTime odt) {
        jdbcClient
                .sql(
                        "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                + "max_unit_price_paise, gst_rate_bps, effective_from, effective_to, status, version, created_at, updated_at) "
                                + "VALUES (:id, :tid, 'STANDARD', '61091000', 0, NULL, 1200, :from, NULL, 'ACTIVE', 1, :now, :now)")
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("from", odt.minusHours(1))
                .param("now", odt)
                .update();
        jdbcClient
                .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                        + "cod_rules, active, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, 'KA Zone', '{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', "
                        + "'{\"flatChargePaise\":0}'::jsonb, '{\"enabled\":false}'::jsonb, true, 1, :now, :now)")
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("now", odt)
                .update();
        couponRepository.insertCoupon(new Coupon(
                couponId,
                tenantId,
                couponCode,
                "Save Flat",
                "Test coupon",
                CouponDiscountType.FIXED,
                10_000L,
                null,
                null,
                0L,
                "INR",
                now.minusSeconds(3600),
                now.plusSeconds(86_400),
                usageCap,
                perCustomerCap,
                true,
                perCustomerCap > 0,
                CouponStatus.ACTIVE,
                1L,
                now,
                now));
    }

    private OrderPlacementExecution placeConfiguredPrepaidOrder(
            UUID tenantId, AuthenticatedActor shopper, FixtureIds fixture, int qty, String couponCode) {
        UUID existingAddrId = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.customer_addresses WHERE tenant_id = :tid LIMIT 1")
                        .param("tid", tenantId)
                        .query(UUID.class)
                        .optional()
                        .orElse(null));
        UUID addressId = existingAddrId != null
                ? existingAddrId
                : addressService
                        .createAddress(
                                shopper,
                                tenantId,
                                new CreateCustomerAddressRequest(
                                        "Shopper 6C2",
                                        "9876543210",
                                        "10 MG Rd",
                                        null,
                                        "Bengaluru",
                                        "KA",
                                        "560001",
                                        "IN",
                                        true))
                        .id();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("198.51.100.12");
        var cart = cartService.addItem(
                shopper,
                tenantId,
                new AddCartItemRequest(
                        fixture.baseVariantId(), qty, List.of(new AddonSelectionInput(fixture.addonDefId(), null))),
                req,
                new MockHttpServletResponse());
        if (couponCode != null) {
            cart = cartService.applyCoupon(
                    shopper, tenantId, new ApplyCartCouponRequest(couponCode), req, new MockHttpServletResponse());
        }
        var quote = quoteService.createQuote(
                shopper,
                tenantId,
                new CreateCheckoutQuoteRequest(cart.version(), addressId, null, PaymentMethod.PREPAID),
                req,
                new MockHttpServletResponse());
        return checkoutOrderService.placeOrder(
                shopper,
                tenantId,
                null,
                "place-6c2-" + UUID.randomUUID(),
                new PlaceOrderRequest(quote.quoteId(), "buyer6c2@example.com", "9876543210"));
    }

    private static AuthenticatedActor shopperActor(UUID tenantId, UUID userId) {
        return new AuthenticatedActor(
                userId, AuthAudience.SHOPPER, AuthSessionState.AUTHENTICATED, tenantId, UUID.randomUUID(), null, false);
    }

    private static String hmacHex(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
    }

    private record FixtureIds(UUID baseVariantId, UUID componentVariantId, UUID addonDefId, UUID couponId) {}
}
