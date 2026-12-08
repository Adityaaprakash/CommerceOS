package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import com.commerceos.checkout.internal.worker.CouponExpiryProcessor;
import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.customers.application.CustomerDtos.CreateCustomerAddressRequest;
import com.commerceos.inventory.application.ReservationExpiryProcessor;
import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.MerchantPaymentConnectionService;
import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.application.PaymentDtos.PaymentAttemptResponse;
import com.commerceos.payments.application.PaymentDtos.PaymentVerificationResponse;
import com.commerceos.payments.application.PaymentDtos.VerifyPaymentRequest;
import com.commerceos.payments.application.PaymentInitiationService;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.application.PaymentReconciliationService;
import com.commerceos.payments.application.PaymentVerificationService;
import com.commerceos.payments.application.WebhookProcessingService;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.gateway.FakePaymentProviderAdapter;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Full-stack Batch 6C.4 integration suite verifying ADR-011 late-capture recovery across expired
 * orders, base + component SKU recovery despite catalog mutations, audited coupon overage without
 * normal-checkout cap bypass, unrecoverable stock rollback &amp; {@code REFUND_REQUIRED} handoff with
 * irreversible commercial decisions, and multi-thread competing late capture concurrency.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PaymentLateCaptureRecoveryIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6C4_4mK9x";
    private static final String MIGRATION_PW = "TestMig6C4_7qL2v";
    private static final String RUNTIME_PW = "TestApp6C4_9tR5w";
    private static final String KEY_ID = "rzp_live_Lcr6C41234";
    private static final String ACCOUNT_ID = "acc_latecap_6c4";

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
    private PaymentReconciliationService reconciliationService;

    @Autowired
    private ReservationExpiryProcessor reservationExpiryProcessor;

    @Autowired
    private CouponExpiryProcessor couponExpiryProcessor;

    @Autowired
    private PaymentTransactionJdbcRepository txRepository;

    @Autowired
    private RefundRecordJdbcRepository refundRepository;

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

    private String keySecret;
    private String webhookSecret;

    @BeforeEach
    void resetState() throws Exception {
        fakeProvider.reset();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        keySecret = "lcr-key-secret-" + UUID.randomUUID();
        webhookSecret = "lcr-wh-secret-" + UUID.randomUUID();
    }

    @Test
    void recoverableLateCaptureRestoresExpiredOrderAtOriginalPriceWithComponentAndAuditedCouponOverage()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("lcr1.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        FixtureIds fixture = seedFullFixture(store.tenantId(), "ADR11OVR", 1, 1, 5, 5);
        String connRef = configureLiveConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);
        AuthenticatedActor shopper1 =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        // 1. Place Order 1 with component add-on + capped coupon (usageCap=1) & initiate payment before expiry.
        OrderPlacementExecution placed1 = placeConfiguredOrder(store.tenantId(), shopper1, fixture, 2, "ADR11OVR");
        UUID ord1 = placed1.response().orderId();
        long originalGrandTotal = placed1.response().grandTotalPaise();
        PaymentAttemptResponse att1 =
                initiationService.initiate(shopper1, store.tenantId(), ord1, List.of(), "lcr-init-1");

        // 2. Expire Order 1 holds (stock + coupon) cleanly via real workers & mark Order 1 EXPIRED.
        expireOrderHoldsAndOrder(store.tenantId(), ord1);

        // 3. Shopper 2 claims the single ordinary coupon slot + merchant mutates catalog prices & pauses coupon!
        AuthenticatedActor shopper2 = createSecondShopper(store);
        OrderPlacementExecution placed2 = placeConfiguredOrder(store.tenantId(), shopper2, fixture, 1, "ADR11OVR");
        PaymentAttemptResponse att2 = initiationService.initiate(
                shopper2, store.tenantId(), placed2.response().orderId(), List.of(), "lcr-init-2");
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                "pay_ord2_ok",
                att2.providerOrderId(),
                att2.expectedAmountPaise(),
                "INR",
                "captured",
                true,
                null,
                null));
        deliverSignedWebhook(
                connRef,
                "evt_ord2_ok",
                webhookCapturedJson(ACCOUNT_ID, att2.providerOrderId(), "pay_ord2_ok", att2.expectedAmountPaise()));
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-ord2", 10);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            // Normal checkout NOW fails coupon cap because ordinary slot (1/1) is already REDEEMED.
            jdbcClient
                    .sql("UPDATE public.product_variants SET price_paise = 299000 WHERE tenant_id = :tid AND id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fixture.baseVariantId())
                    .update();
            jdbcClient
                    .sql("UPDATE public.addon_definitions SET price_paise = 49000 WHERE tenant_id = :tid AND id = :aid")
                    .param("tid", store.tenantId())
                    .param("aid", fixture.addonDefId())
                    .update();
            return null;
        });
        assertThatThrownBy(() -> placeConfiguredOrder(store.tenantId(), shopper1, fixture, 1, "ADR11OVR"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);

        // 4. Late capture arrives for EXPIRED Order 1 -> ADR-011 restores original price, recovers base + component
        // stock,
        // and records audited coupon overage without blocking the order or leaking into ordinary checkout capacity!
        String latePayId = "pay_late_recover_1";
        deliverSignedWebhook(
                connRef,
                "evt_late_recover_1",
                webhookCapturedJson(ACCOUNT_ID, att1.providerOrderId(), latePayId, originalGrandTotal));
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-lcr", 10);

        verifyLateCaptureRecoveryPersisted(store.tenantId(), ord1, originalGrandTotal, fixture, latePayId);
    }

    @Test
    void unrecoverableStockMarksExceptionCreatesRequestedRefundIsIrreversibleAndRollsBackCleanly() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("lcr2.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        // Base has plenty (5), Component Gift Tin has ONLY 2 -> after expiry someone buys 1 component -> only 1 left!
        FixtureIds fixture = seedFullFixture(store.tenantId(), "ADR11FAIL", 5, 5, 5, 2);
        String connRef = configureLiveConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);
        AuthenticatedActor shopper1 =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        OrderPlacementExecution placed1 = placeConfiguredOrder(store.tenantId(), shopper1, fixture, 2, "ADR11FAIL");
        UUID ord1 = placed1.response().orderId();
        PaymentAttemptResponse att1 =
                initiationService.initiate(shopper1, store.tenantId(), ord1, List.of(), "lcr-fail-1");
        expireOrderHoldsAndOrder(store.tenantId(), ord1);

        // Reduce Gift Tin component stock so base has 5 available (enough) while component has 1 available
        // (insufficient for 2)!
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 1 WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fixture.componentVariantId())
                    .update();
            return null;
        });

        String lateFailPay = "pay_late_unrec_1";
        deliverSignedWebhook(
                connRef,
                "evt_late_unrec_1",
                webhookCapturedJson(ACCOUNT_ID, att1.providerOrderId(), lateFailPay, att1.expectedAmountPaise()));
        webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-lcr-fail", 10);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            Map<String, Object> orderRow = jdbcClient
                    .sql("SELECT status, exception_flag FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", ord1)
                    .query()
                    .singleRow();
            assertThat(orderRow.get("status")).isEqualTo(OrderStatus.EXPIRED.name());
            assertThat(orderRow.get("exception_flag")).isEqualTo(true);

            // Atomic rollback: zero partial base allocation & zero coupon redemption!
            int baseAllocated = jdbcClient
                    .sql("SELECT allocated FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fixture.baseVariantId())
                    .query(Integer.class)
                    .single();
            assertThat(baseAllocated).isZero();

            String couponState = jdbcClient
                    .sql("SELECT state FROM public.coupon_redemptions WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", ord1)
                    .query(String.class)
                    .single();
            assertThat(couponState).isEqualTo("EXPIRED");

            List<PaymentTransaction> txs = txRepository.findByOrderId(store.tenantId(), ord1);
            assertThat(txs).singleElement().satisfies(tx -> {
                assertThat(tx.commercialStatus()).isEqualTo(CommercialProcessingStatus.REFUND_REQUIRED);
                assertThat(tx.exceptionCode()).isEqualTo("LATE_CAPTURE_INSUFFICIENT_STOCK");
            });

            List<RefundRecord> refunds = refundRepository.findByOrderId(store.tenantId(), ord1);
            assertThat(refunds).singleElement().satisfies(r -> {
                assertThat(r.status()).isEqualTo(RefundStatus.REQUESTED);
                assertThat(r.refundChannel()).isEqualTo(RefundChannel.GATEWAY);
                assertThat(r.amountPaise()).isEqualTo(att1.expectedAmountPaise());
                assertThat(r.providerRefundId()).isNull();
            });

            // Restock later -> irreversible decision must NOT confirm the order on replay!
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 10 WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", fixture.componentVariantId())
                    .update();
            return null;
        });

        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                lateFailPay, att1.providerOrderId(), att1.expectedAmountPaise(), "INR", "captured", true, null, null));
        String sig = hmacHex(keySecret, att1.providerOrderId() + "|" + lateFailPay);
        PaymentVerificationResponse replay = verificationService.verifyCheckoutPayment(
                shopper1,
                store.tenantId(),
                List.of(),
                new VerifyPaymentRequest(att1.attemptId(), att1.providerOrderId(), lateFailPay, sig));
        assertThat(replay.orderConfirmedByVerification()).isFalse();
        reconciliationService.reconcileTenant(store.tenantId(), "worker-post-restock", 10);

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            String status = jdbcClient
                    .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", ord1)
                    .query(String.class)
                    .single();
            assertThat(status).isEqualTo(OrderStatus.EXPIRED.name());
            return null;
        });
    }

    @Test
    void concurrentCompetingLateCapturesConfirmExactlyOnceAndRecordSecondAsDuplicateRefund() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("lcr3.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        FixtureIds fixture = seedFullFixture(store.tenantId(), "ADR11RACE", 5, 5, 4, 4);
        String connRef = configureLiveConnection(s.kitroomOwner().userId(), store.tenantId(), ACCOUNT_ID);
        AuthenticatedActor shopper =
                shopperActor(store.tenantId(), s.kitroomShopper().userId());

        OrderPlacementExecution placed = placeConfiguredOrder(store.tenantId(), shopper, fixture, 2, null);
        UUID ordId = placed.response().orderId();
        PaymentAttemptResponse att =
                initiationService.initiate(shopper, store.tenantId(), ordId, List.of(), "lcr-race-init");
        expireOrderHoldsAndOrder(store.tenantId(), ordId);

        String payA = "pay_late_compete_a";
        String payB = "pay_late_compete_b";
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                payA, att.providerOrderId(), att.expectedAmountPaise(), "INR", "captured", true, null, null));
        deliverSignedWebhook(
                connRef,
                "evt_compete_b",
                webhookCapturedJson(ACCOUNT_ID, att.providerOrderId(), payB, att.expectedAmountPaise()));

        String sigA = hmacHex(keySecret, att.providerOrderId() + "|" + payA);
        CountDownLatch gate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<PaymentVerificationResponse> f1 = pool.submit((Callable<PaymentVerificationResponse>) () -> {
                gate.await(5, TimeUnit.SECONDS);
                return verificationService.verifyCheckoutPayment(
                        shopper,
                        store.tenantId(),
                        List.of(),
                        new VerifyPaymentRequest(att.attemptId(), att.providerOrderId(), payA, sigA));
            });
            Future<WebhookProcessingService.BatchOutcome> f2 = pool.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                return webhookProcessingService.processDueEventsForTenant(store.tenantId(), "worker-compete", 5);
            });
            gate.countDown();
            f1.get(15, TimeUnit.SECONDS);
            assertThat(f2.get(15, TimeUnit.SECONDS).processed()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            String status = jdbcClient
                    .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", store.tenantId())
                    .param("oid", ordId)
                    .query(String.class)
                    .single();
            assertThat(status).isEqualTo(OrderStatus.CONFIRMED.name());

            List<PaymentTransaction> txs = txRepository.findByOrderId(store.tenantId(), ordId);
            assertThat(txs).hasSize(2);
            assertThat(txs.stream()
                            .filter(t -> t.commercialStatus() == CommercialProcessingStatus.LATE_CAPTURE_RECOVERED))
                    .hasSize(1);
            assertThat(txs.stream()
                            .filter(t -> t.commercialStatus() == CommercialProcessingStatus.DUPLICATE_EXCESS_CAPTURE))
                    .hasSize(1);
            assertThat(refundRepository.findByOrderId(store.tenantId(), ordId)).hasSize(1);
            return null;
        });
    }

    private void verifyLateCaptureRecoveryPersisted(
            UUID tenantId, UUID ord1, long originalGrandTotal, FixtureIds fixture, String latePayId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            Map<String, Object> orderRow = jdbcClient
                    .sql("SELECT status, grand_total_paise, stock_reservation_group_id, exception_flag "
                            + "FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", tenantId)
                    .param("oid", ord1)
                    .query()
                    .singleRow();
            assertThat(orderRow.get("status")).isEqualTo(OrderStatus.CONFIRMED.name());
            assertThat(((Number) orderRow.get("grand_total_paise")).longValue()).isEqualTo(originalGrandTotal);
            assertThat(orderRow.get("exception_flag")).isEqualTo(false);
            UUID activeGroupId = (UUID) orderRow.get("stock_reservation_group_id");

            String groupStatus = jdbcClient
                    .sql("SELECT status FROM public.stock_reservation_groups WHERE tenant_id = :tid AND id = :gid")
                    .param("tid", tenantId)
                    .param("gid", activeGroupId)
                    .query(String.class)
                    .single();
            assertThat(groupStatus).isEqualTo(ReservationStatus.ALLOCATED.name());

            int baseAllocated = jdbcClient
                    .sql("SELECT allocated FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", fixture.baseVariantId())
                    .query(Integer.class)
                    .single();
            int compAllocated = jdbcClient
                    .sql("SELECT allocated FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", fixture.componentVariantId())
                    .query(Integer.class)
                    .single();
            assertThat(baseAllocated).isEqualTo(3);
            assertThat(compAllocated).isEqualTo(3);

            Map<String, Object> redemptionRow = jdbcClient
                    .sql(
                            "SELECT state, overage_flag FROM public.coupon_redemptions WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", tenantId)
                    .param("oid", ord1)
                    .query()
                    .singleRow();
            assertThat(redemptionRow.get("state")).isEqualTo("REDEEMED");
            assertThat(redemptionRow.get("overage_flag")).isEqualTo(true);

            Map<String, Object> counterRow = jdbcClient
                    .sql("SELECT redeemed_count, overage_redeemed_count FROM public.coupon_counters "
                            + "WHERE tenant_id = :tid AND coupon_id = :cid AND counter_scope = 'GLOBAL'")
                    .param("tid", tenantId)
                    .param("cid", fixture.couponId())
                    .query()
                    .singleRow();
            assertThat(((Number) counterRow.get("redeemed_count")).intValue()).isEqualTo(1);
            assertThat(((Number) counterRow.get("overage_redeemed_count")).intValue())
                    .isEqualTo(1);

            Long overageAuditCount = jdbcClient
                    .sql("SELECT count(*) FROM public.audit_logs WHERE tenant_id = :tid "
                            + "AND action = 'COUPON_LATE_CAPTURE_OVERAGE'")
                    .param("tid", tenantId)
                    .query(Long.class)
                    .single();
            assertThat(overageAuditCount).isEqualTo(1L);

            PaymentTransaction tx =
                    txRepository.findOrderFundingTransaction(tenantId, ord1).orElseThrow();
            assertThat(tx.commercialStatus()).isEqualTo(CommercialProcessingStatus.LATE_CAPTURE_RECOVERED);
            assertThat(tx.providerPaymentId()).isEqualTo(latePayId);
            assertThat(refundRepository.findByOrderId(tenantId, ord1)).isEmpty();
            return null;
        });
    }

    private void expireOrderHoldsAndOrder(UUID tenantId, UUID orderId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.stock_reservation_groups "
                            + "SET created_at = now() - interval '20 minutes', "
                            + "expires_at = now() - interval '5 minutes' "
                            + "WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .update();
            jdbcClient
                    .sql("UPDATE public.stock_reservations "
                            + "SET created_at = now() - interval '20 minutes', "
                            + "expires_at = now() - interval '5 minutes' "
                            + "WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .update();
            jdbcClient
                    .sql("UPDATE public.coupon_redemptions "
                            + "SET created_at = now() - interval '20 minutes', "
                            + "reserved_at = now() - interval '20 minutes', "
                            + "expires_at = now() - interval '5 minutes' "
                            + "WHERE tenant_id = :tid AND order_id = :oid")
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .update();
            return null;
        });
        assertThat(reservationExpiryProcessor.expireTenantBatch(tenantId, 20).expiredCount())
                .isGreaterThanOrEqualTo(1);
        couponExpiryProcessor.expireTenantBatch(tenantId, 20);
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.orders SET status = 'EXPIRED', expired_at = now(), "
                            + "reservation_expires_at = now() - interval '5 minutes' "
                            + "WHERE tenant_id = :tid AND id = :oid")
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .update();
            return null;
        });
    }

    private AuthenticatedActor createSecondShopper(StoreFixture store) throws Exception {
        var session2 = suite.registerAndVerifyShopper(
                store, "buyer2+" + UUID.randomUUID() + "@commerceos.test", "Shopper2!2026X", "Second Buyer");
        return shopperActor(store.tenantId(), session2.userId());
    }

    private String configureLiveConnection(UUID ownerId, UUID tenantId, String externalAccountId) {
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

    private void deliverSignedWebhook(String connRef, String eventId, String rawJson) throws Exception {
        String sig = hmacHex(webhookSecret, rawJson);
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/commerce-payments/" + connRef)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Event-Id", eventId)
                        .header("X-Razorpay-Signature", sig)
                        .content(rawJson.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk());
    }

    private static String webhookCapturedJson(String accountId, String rzpOrderId, String rzpPayId, long amountPaise) {
        return """
                {
                  "event": "payment.captured",
                  "account_id": "%s",
                  "created_at": 1765123000,
                  "payload": { "payment": { "entity": { "id": "%s", "order_id": "%s", "amount": %d, "currency": "INR", "status": "captured", "captured": true } } }
                }
                """.formatted(accountId, rzpPayId, rzpOrderId, amountPaise);
    }

    private FixtureIds seedFullFixture(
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
                    .sql(
                            "UPDATE public.tenant_settings SET gst_registration_type='REGULAR', gstin=:gstin, "
                                    + "registered_state_code='KA', tax_inclusive_pricing=false, cod_enabled=false WHERE tenant_id=:tid")
                    .param("gstin", gstin)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                                    + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'wh-6c4', 'Main WH', '1 Main St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, :now, :now)")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .param("now", odt)
                    .update();
            insertProductAndVariant(
                    tenantId,
                    baseProductId,
                    baseVariantId,
                    "Pro Kit",
                    "pro-kit",
                    "PK-L",
                    100000L,
                    locId,
                    baseStock,
                    odt);
            insertProductAndVariant(
                    tenantId,
                    compProductId,
                    compVariantId,
                    "Gift Box",
                    "gift-box",
                    "GB-01",
                    15000L,
                    locId,
                    compStock,
                    odt);
            jdbcClient
                    .sql(
                            "INSERT INTO public.addon_definitions (id, tenant_id, code, type, label, price_paise, currency, "
                                    + "validation_schema, component_variant_id, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'gift_box', 'OPTION_COMPONENT', 'Collector Gift Box', 15000, 'INR', "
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
                    "ADR11 Coupon",
                    "Test capped coupon",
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
                    true,
                    CouponStatus.ACTIVE,
                    1L,
                    now,
                    now));
            return null;
        });
        return new FixtureIds(baseVariantId, compVariantId, addonDefId, couponId);
    }

    private void insertProductAndVariant(
            UUID tenantId,
            UUID productId,
            UUID variantId,
            String title,
            String slug,
            String sku,
            long pricePaise,
            UUID locId,
            int onHand,
            OffsetDateTime odt) {
        jdbcClient
                .sql(
                        "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                + "VALUES (:id, :tid, :title, :slug, 'PUBLISHED', :tc, '61091000', 'IN', false, :now, 1, :now, :now)")
                .param("id", productId)
                .param("tid", tenantId)
                .param("title", title)
                .param("slug", slug)
                .param("tc", ProductTaxClass.STANDARD.name())
                .param("now", odt)
                .update();
        jdbcClient
                .sql("INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                        + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, :pid, :sku, 'DEFAULT', :price, NULL, 'INR', true, 200, 1, :now, :now)")
                .param("id", variantId)
                .param("tid", tenantId)
                .param("pid", productId)
                .param("sku", sku)
                .param("price", pricePaise)
                .param("now", odt)
                .update();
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

    private OrderPlacementExecution placeConfiguredOrder(
            UUID tenantId, AuthenticatedActor shopper, FixtureIds fixture, int qty, String couponCode) {
        UUID existingAddrId = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "SELECT id FROM public.customer_addresses WHERE tenant_id = :tid AND customer_id = :cid LIMIT 1")
                        .param("tid", tenantId)
                        .param("cid", shopper.userId())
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
                                        "LCR Buyer",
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
        req.setRemoteAddr("198.51.100.33");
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
                "place-6c4-" + UUID.randomUUID(),
                new PlaceOrderRequest(quote.quoteId(), "lcr6c4@example.com", "9876543210"));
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
