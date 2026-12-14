package com.commerceos.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CheckoutOrderService;
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.customers.application.CustomerAddressService;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.application.OrderConfirmationPort;
import com.commerceos.orders.application.OrderConfirmationPort.OrderCaptureConfirmationCommand;
import com.commerceos.payments.application.MerchantPaymentConnectionService;
import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.application.PaymentInitiationService;
import com.commerceos.payments.application.PaymentProviderPort.CreateRefundOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.application.PaymentProviderPort.ProviderRefundSummary;
import com.commerceos.payments.application.PaymentReconciliationService;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.internal.gateway.FakePaymentProviderAdapter;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Full-stack Phase 7C.4 integration verification for online Razorpay and offline COD refunds:
 * cumulative capacity concurrency barriers, in-flight &amp; ambiguous timeout reservation, idempotency
 * and replay/conflict protection, return vs exchange mutual exclusivity, offline COD eligibility,
 * exact INR 5,000 (500,000 paise) step-up MFA boundary, RBAC/IDOR/RESTRICTED continuity, and
 * immutable historical financial snapshots.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class MerchantRefundAndCodRefundIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7C4_4mK9x";
    private static final String MIGRATION_PW = "TestMig7C4_7qL2v";
    private static final String RUNTIME_PW = "TestApp7C4_9tR5w";
    private static final String KEY_ID = "rzp_live_Ref7C41234";
    private static final String ACCOUNT_ID = "acc_refund_7c4";
    private static final String S3_ACCESS =
            "cos" + UUID.randomUUID().toString().replace("-", "").substring(0, 13);
    private static final String S3_SECRET = IsolationTestSupport.randomSecretBase64();
    private static final String QUARANTINE_BUCKET = "commerceos-quarantine";
    private static final String MEDIA_BUCKET = "commerceos-media";

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @Container
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    @Container
    static final GenericContainer<?> S3 = IsolationTestSupport.createS3Container(S3_ACCESS, S3_SECRET);

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        String s3Endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        IsolationTestSupport.ensurePrivateBucketsExist(
                s3Endpoint, S3_ACCESS, S3_SECRET, QUARANTINE_BUCKET, MEDIA_BUCKET);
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
        registry.add("commerceos.checkout.quote-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.guest-token-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.guest-token-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.master-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.fake-adapter-enabled", () -> "true");
        registry.add("commerceos.shipping.master-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.shipping.provider", () -> "FAKE");
        registry.add("commerceos.storage.s3.endpoint", () -> s3Endpoint);
        registry.add("commerceos.storage.s3.access-key", () -> S3_ACCESS);
        registry.add("commerceos.storage.s3.secret-key", () -> S3_SECRET);
        registry.add("commerceos.storage.s3.quarantine-bucket", () -> QUARANTINE_BUCKET);
        registry.add("commerceos.storage.s3.media-bucket", () -> MEDIA_BUCKET);
        registry.add("commerceos.storage.s3.path-style-access", () -> "true");
        registry.add("commerceos.storage.malware-scanner", () -> "TEST");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private IsolationTestSupport.MutableIsolationClock clock;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MerchantPaymentConnectionService connectionService;

    @Autowired
    private PaymentInitiationService initiationService;

    @Autowired
    private PaymentReconciliationService reconciliationService;

    @Autowired
    private RefundRecordJdbcRepository refundRepository;

    @Autowired
    private OrderConfirmationPort orderConfirmationPort;

    @Autowired
    private CustomerAddressService addressService;

    @Autowired
    private CheckoutQuoteService quoteService;

    @Autowired
    private CheckoutOrderService checkoutOrderService;

    @Autowired
    private FakePaymentProviderAdapter fakeProvider;

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeEach
    void resetDb() throws Exception {
        String s3Endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        IsolationTestSupport.ensurePrivateBucketsExist(
                s3Endpoint, S3_ACCESS, S3_SECRET, QUARANTINE_BUCKET, MEDIA_BUCKET);
        fakeProvider.reset();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void concurrentPartialGatewayRefundsAmbiguityReservationAndIdempotencyProtectCapturedTotal() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("ref7c4.conc@commerceos.test");
        StoreFixture store = s.kitroom();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        PrepaidOrderSetup ord = createDeliveredPrepaidOrder(store, owner, s.kitroomShopper(), 2, 100_000L, "conc");
        createInspectedReturn(store, owner, s.kitroomShopper(), ord, "REFUND", 1, "conc-ret");

        // 1. Timeout ambiguous response keeps capacity & obligation reserved; reconciliation later settles SUCCEEDED
        fakeProvider.scriptNextCreateRefund(cmd -> new CreateRefundOutcome.AmbiguousFailure(
                RefundOutcomeUncertainty.TIMEOUT_AMBIGUOUS, "GATEWAY_TIMEOUT", "Provider timed out"));
        String refundPath = "/api/v1/merchant/orders/" + ord.orderId() + "/refunds";
        long halfLine = ord.lineTotalPaise() / 2L;
        Map<String, Object> ambBody = Map.of(
                "lines",
                List.of(Map.of(
                        "componentType",
                        "ITEM",
                        "orderItemId",
                        ord.orderItemId(),
                        "quantity",
                        1,
                        "amountPaise",
                        halfLine)),
                "reasonCode",
                "DEFECTIVE",
                "reason",
                "Timeout ambiguity probe");
        MvcResult ambRes = suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), refundPath)
                        .header("Idempotency-Key", "ref-amb-1")
                        .content(jsonMapper.writeValueAsString(ambBody)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUBMITTED"))
                .andExpect(jsonPath("$.outcomeUncertainty").value("TIMEOUT_AMBIGUOUS"))
                .andReturn();
        UUID ambRefundId = UUID.fromString(jsonMapper
                .readTree(ambRes.getResponse().getContentAsString())
                .path("refundId")
                .asString());

        // Idempotent replay with same key & payload replays cleanly without calling provider again
        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), refundPath)
                        .header("Idempotency-Key", "ref-amb-1")
                        .content(jsonMapper.writeValueAsString(ambBody)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true))
                .andExpect(jsonPath("$.refundId").value(ambRefundId.toString()));
        assertThat(fakeProvider.createRefundCallCount()).isEqualTo(1);

        // Same key with modified payload returns 409 IDEMPOTENCY_CONFLICT
        Map<String, Object> conflictBody = Map.of(
                "amountPaise", 1000L,
                "reasonCode", "DEFECTIVE",
                "reason", "Changed payload");
        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), refundPath)
                        .header("Idempotency-Key", "ref-amb-1")
                        .content(jsonMapper.writeValueAsString(conflictBody)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiErrorCode.IDEMPOTENCY_CONFLICT.name()));

        // While timeout-ambiguous refund is unresolved, remaining capacity strictly excludes halfLine!
        suite.mockMvc()
                .perform(merchantGet(owner, store.tenantId(), refundPath))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.committedRefundPaise").value(halfLine))
                .andExpect(jsonPath("$.remainingRefundablePaise").value(ord.grandTotalPaise() - halfLine));

        // Attempting to consume more than remaining fails closed
        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), refundPath)
                        .header("Idempotency-Key", "ref-over-amb")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "amountPaise",
                                ord.grandTotalPaise() - halfLine + 1L,
                                "reasonCode",
                                "OVERFLOW",
                                "reason",
                                "Must reject overflow while in-flight"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiErrorCode.REFUND_LIMIT_EXCEEDED.name()));

        // Seed provider refund for receipt of ambRefundId and reconcile safely -> SUCCEEDED
        fakeProvider.seedProviderRefund(new ProviderRefundSummary(
                "rfnd_rec_amb_1",
                ord.providerPaymentId(),
                halfLine,
                "INR",
                "rf_" + ambRefundId.toString().replace("-", ""),
                "processed",
                null,
                null,
                null,
                null,
                null));
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.refunds SET next_retry_at = clock_timestamp() - interval '1 minute' "
                            + "WHERE tenant_id = :tid AND id = :rid")
                    .param("tid", store.tenantId())
                    .param("rid", ambRefundId)
                    .update();
            return null;
        });
        reconciliationService.reconcileTenant(store.tenantId(), "rec-amb", 10);
        suite.mockMvc()
                .perform(merchantGet(owner, store.tenantId(), "/api/v1/merchant/refunds/" + ambRefundId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.outcomeUncertainty").value("NONE"));

        // 2. Concurrent CountDownLatch barrier race on remaining balance: chunk = (remaining / 2) + 1 -> at most 1 wins
        long remaining = ord.grandTotalPaise() - halfLine;
        long chunk = (remaining / 2L) + 1L;
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger limitRejected = new AtomicInteger();
        runConcurrent(6, idx -> () -> {
            MvcResult res = suite.mockMvc()
                    .perform(merchantPost(owner, store.tenantId(), refundPath)
                            .header("Idempotency-Key", "ref-race-" + idx)
                            .content(jsonMapper.writeValueAsString(Map.of(
                                    "amountPaise",
                                    chunk,
                                    "reasonCode",
                                    "PARTIAL_RACE",
                                    "reason",
                                    "Barrier race slice " + idx))))
                    .andReturn();
            int status = res.getResponse().getStatus();
            if (status == 200) {
                succeeded.incrementAndGet();
            } else if (status == 409) {
                limitRejected.incrementAndGet();
            } else {
                throw new AssertionError("Unexpected concurrent refund HTTP status " + status + ": "
                        + res.getResponse().getContentAsString());
            }
            return null;
        });
        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(limitRejected.get()).isEqualTo(5);
        assertCumulativeSumAndImmutableSnapshots(store.tenantId(), ord, halfLine + chunk);
    }

    private void assertCumulativeSumAndImmutableSnapshots(UUID tenantId, PrepaidOrderSetup ord, long expectedSum) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            long sum = jdbcClient
                    .sql("SELECT COALESCE(SUM(amount_paise), 0) FROM public.refunds "
                            + "WHERE tenant_id = :tid AND order_id = :oid AND status <> 'FAILED'")
                    .param("tid", tenantId)
                    .param("oid", ord.orderId())
                    .query(Long.class)
                    .single();
            assertThat(sum).isEqualTo(expectedSum).isLessThanOrEqualTo(ord.grandTotalPaise());
            assertThat(jdbcClient
                            .sql("SELECT grand_total_paise FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                            .param("tid", tenantId)
                            .param("oid", ord.orderId())
                            .query(Long.class)
                            .single())
                    .isEqualTo(ord.grandTotalPaise());
            assertThat(jdbcClient
                            .sql("SELECT amount_paise FROM public.payment_transactions "
                                    + "WHERE tenant_id = :tid AND order_id = :oid AND type = 'CAPTURE'")
                            .param("tid", tenantId)
                            .param("oid", ord.orderId())
                            .query(Long.class)
                            .single())
                    .isEqualTo(ord.grandTotalPaise());
            assertThat(jdbcClient
                            .sql("SELECT COUNT(*) FROM public.invoices "
                                    + "WHERE tenant_id = :tid AND order_id = :oid AND type = 'INVOICE'")
                            .param("tid", tenantId)
                            .param("oid", ord.orderId())
                            .query(Long.class)
                            .single())
                    .isEqualTo(1L);
            return null;
        });
    }

    @Test
    void exchangeMutualExclusivityFallbackAndDefinitiveFailureCapacityRelease() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("ref7c4.exch@commerceos.test");
        StoreFixture store = s.kitroom();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        PrepaidOrderSetup ord = createDeliveredPrepaidOrder(store, owner, shopper, 3, 100_000L, "mut");

        // Return 1 unit requesting REFUND and 1 unit requesting EXCHANGE
        UUID retRefundId = createInspectedReturn(store, owner, shopper, ord, "REFUND", 1, "ret-ref-1");
        UUID retExchId = createInspectedReturn(store, owner, shopper, ord, "EXCHANGE", 1, "ret-exc-1");

        // Scenario A: Definitive gateway failure on pending return refund releases obligation back to PENDING
        fakeProvider.scriptNextCreateRefund(
                cmd -> new CreateRefundOutcome.DefinitiveRejection("CARD_EXPIRED", "Issuer rejected"));
        String refundPath = "/api/v1/merchant/orders/" + ord.orderId() + "/refunds";
        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), refundPath)
                        .header("Idempotency-Key", "ret-ref-fail-first")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnRequestId", retRefundId,
                                "reasonCode", "RETURN_REFUND",
                                "reason", "Attempt return refund"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.outcomeUncertainty").value("NONE"));

        // Obligation reverted to PENDING and refunded_qty decremented to 0 -> retry succeeds cleanly
        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), refundPath)
                        .header("Idempotency-Key", "ret-ref-retry-ok")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnRequestId", retRefundId,
                                "reasonCode", "RETURN_REFUND",
                                "reason", "Retry return refund after failure"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));

        // Duplicate refund against same resolved returnRequestId is blocked
        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), refundPath)
                        .header("Idempotency-Key", "ret-ref-dup-block")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnRequestId", retRefundId,
                                "reasonCode", "RETURN_REFUND",
                                "reason", "Duplicate attempt"))))
                .andExpect(status().isConflict());

        // Scenario B: Claim exchange obligation via replacement order -> refund on retExchId must reject 409
        UUID exchRetItemId = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id FROM public.return_items WHERE tenant_id = :tid AND return_request_id = :rid")
                        .param("tid", store.tenantId())
                        .param("rid", retExchId)
                        .query(UUID.class)
                        .single());
        suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/account/returns/" + retExchId + "/exchange")
                        .header("Idempotency-Key", "exch-claim-1")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId", exchRetItemId, "targetVariantId", ord.variantId(), "quantity", 1))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REPLACEMENT_CREATED"));

        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), refundPath)
                        .header("Idempotency-Key", "ref-vs-active-exch")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnRequestId", retExchId,
                                "reasonCode", "RETURN_REFUND",
                                "reason", "Cannot double claim exchanged unit"))))
                .andExpect(status().isConflict());

        // Scenario C: Out-of-stock exchange fallback -> REFUND_FALLBACK_PENDING -> refund SUCCEEDS cleanly
        PrepaidOrderSetup ordFb = createDeliveredPrepaidOrder(store, owner, shopper, 1, 80_000L, "fb");
        UUID retFbId = createInspectedReturn(store, owner, shopper, ordFb, "EXCHANGE", 1, "ret-fb-1");
        UUID fbRetItemId = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id FROM public.return_items WHERE tenant_id = :tid AND return_request_id = :rid")
                        .param("tid", store.tenantId())
                        .param("rid", retFbId)
                        .query(UUID.class)
                        .single());
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 0, reserved = 0, allocated = 0 "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", store.tenantId())
                    .param("vid", ordFb.variantId())
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/account/returns/" + retFbId + "/exchange")
                        .header("Idempotency-Key", "exch-fb-trigger")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId", fbRetItemId, "targetVariantId", ordFb.variantId(), "quantity", 1))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("STOCK_UNAVAILABLE_REFUND_FALLBACK"));

        suite.mockMvc()
                .perform(
                        merchantPost(owner, store.tenantId(), "/api/v1/merchant/orders/" + ordFb.orderId() + "/refunds")
                                .header("Idempotency-Key", "ref-after-fb")
                                .content(jsonMapper.writeValueAsString(Map.of(
                                        "returnRequestId", retFbId,
                                        "reasonCode", "EXCHANGE_STOCK_UNAVAILABLE",
                                        "reason", "Refund after exchange stock fallback"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refundSourceType").value("RETURN_FALLBACK"));
    }

    @Test
    void codEligibilityOfflinePayoutCapsStepUpMfa5000BoundaryAndSecurityMatrix() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("ref7c4.cod@commerceos.test");
        StoreFixture store = s.kitroom();
        StoreFixture otherStore = s.loomcraft();
        MerchantSessionFixture unsteppedOwner = s.kitroomOwner();

        // Prepare COD order with grandTotal >= 550,000 paise (INR 5,500) to test 499,999 vs 500,000 step-up MFA
        UUID codOrderId = createConfirmedCodOrder(store, s.kitroomShopper(), 600_000L, "cod-1");

        // 1. Uncollected COD (DUE) is rejected even before collection
        MerchantSessionFixture steppedOwner = unsteppedOwner;
        String codRefundPath = "/api/v1/merchant/orders/" + codOrderId + "/refunds";
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, store.tenantId(), codRefundPath)
                        .header("Idempotency-Key", "cod-uncollected-fail")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "refundChannel", "BANK_TRANSFER",
                                "offlinePayoutRef", "UTR-UNCOLLECTED-01",
                                "amountPaise", 10_000L,
                                "reasonCode", "COD_TEST",
                                "reason", "Must reject DUE COD"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiErrorCode.INVALID_TRANSITION.name()));

        // Collect COD amount
        collectCod(steppedOwner, store.tenantId(), codOrderId, 600_000L, "cod-col-1", "AWB-COD-7C4-01");

        // COD order using GATEWAY channel fails validation
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, store.tenantId(), codRefundPath)
                        .header("Idempotency-Key", "cod-bad-chan")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "refundChannel",
                                "GATEWAY",
                                "amountPaise",
                                10_000L,
                                "reasonCode",
                                "COD_REFUND",
                                "reason",
                                "COD cannot use Razorpay"))))
                .andExpect(status().isUnprocessableContent());

        // Prepare second COD order while initial step-up is still fresh, then expire step-up (>10m) once
        UUID codHighOrder = createConfirmedCodOrder(store, s.kitroomShopper(), 600_000L, "cod-hi");
        collectCod(steppedOwner, store.tenantId(), codHighOrder, 600_000L, "cod-col-hi", "AWB-COD-7C4-02");

        // 2. Step-up MFA threshold exact boundary: expire prior step-up (>10m); 499,999 paise succeeds WITHOUT step-up!
        suite.clock().advance(Duration.ofMinutes(11));
        suite.mockMvc()
                .perform(merchantPost(unsteppedOwner, store.tenantId(), codRefundPath)
                        .header("Idempotency-Key", "cod-below-5k")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "refundChannel", "UPI_PAYOUT",
                                "offlinePayoutRef", "UPI-REF-499999",
                                "amountPaise", 499_999L,
                                "reasonCode", "COD_PARTIAL",
                                "reason", "Below exact 5000 INR threshold"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refundChannel").value("UPI_PAYOUT"))
                .andExpect(jsonPath("$.offlinePayoutRef").value("UPI-REF-499999"));

        String codHighPath = "/api/v1/merchant/orders/" + codHighOrder + "/refunds";
        suite.mockMvc()
                .perform(merchantPost(unsteppedOwner, store.tenantId(), codHighPath)
                        .header("Idempotency-Key", "cod-exact-5k")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "refundChannel", "BANK_TRANSFER",
                                "offlinePayoutRef", "IMPS-500000",
                                "amountPaise", 500_000L,
                                "reasonCode", "COD_HIGH_VALUE",
                                "reason", "Exact 5000 INR requires step-up"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ApiErrorCode.MFA_STEP_UP_REQUIRED.name()));

        // Fresh step-up allows exact 500,000 paise COD refund, and excess above collected amount rejects cleanly
        steppedOwner = suite.stepUpMerchant(unsteppedOwner);
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, store.tenantId(), codHighPath)
                        .header("Idempotency-Key", "cod-exact-5k")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "refundChannel", "BANK_TRANSFER",
                                "offlinePayoutRef", "IMPS-500000",
                                "amountPaise", 500_000L,
                                "reasonCode", "COD_HIGH_VALUE",
                                "reason", "Exact 5000 INR requires step-up"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));

        suite.mockMvc()
                .perform(merchantPost(steppedOwner, store.tenantId(), codHighPath)
                        .header("Idempotency-Key", "cod-overflow")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "refundChannel", "BANK_TRANSFER",
                                "offlinePayoutRef", "IMPS-OVER",
                                "amountPaise", 100_001L,
                                "reasonCode", "COD_OVER",
                                "reason", "Exceeds collected 600000 - 500000"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiErrorCode.REFUND_LIMIT_EXCEEDED.name()));

        // 3. Cross-tenant isolation & RESTRICTED tenant continuity & cancellation single-recovery guard
        suite.mockMvc()
                .perform(merchantGet(steppedOwner, otherStore.tenantId(), codHighPath))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(suite.stepUpMerchant(s.loomcraftOwner()), otherStore.tenantId(), codHighPath))
                .andExpect(status().isNotFound());

        // RESTRICTED tenant continuity still allows refund reads & remaining balance payout
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.tenants SET status = 'RESTRICTED' WHERE id = :tid")
                    .param("tid", store.tenantId())
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(merchantPost(steppedOwner, store.tenantId(), codHighPath)
                        .header("Idempotency-Key", "cod-restricted-rem")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "refundChannel", "UPI_PAYOUT",
                                "offlinePayoutRef", "UPI-RESTR-100000",
                                "amountPaise", 100_000L,
                                "reasonCode", "COD_REMAINING",
                                "reason", "Allowed during RESTRICTED"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
    }

    private void collectCod(
            MerchantSessionFixture owner, UUID tenantId, UUID orderId, long amountPaise, String key, String evidence)
            throws Exception {
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/cod-collect")
                        .header("Idempotency-Key", key)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "collectedAmountPaise",
                                amountPaise,
                                "currency",
                                "INR",
                                "collectionSource",
                                "COURIER",
                                "collectionEvidence",
                                evidence))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COLLECTED"));
    }

    @Test
    void cancellationObligationCannotBeDuplicatedAcrossSystemAndMerchantRefunds() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("ref7c4.cancel@commerceos.test");
        StoreFixture store = s.kitroom();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        PrepaidOrderSetup ord =
                createConfirmedPrepaidOrderWithoutShipment(store, owner, s.kitroomShopper(), 2, 70_000L, "can");

        String cancelPath = "/api/v1/account/orders/" + ord.orderId() + "/cancellation-requests";
        MvcResult canRes = suite.mockMvc()
                .perform(shopperPost(s.kitroomShopper(), store, cancelPath)
                        .header("Idempotency-Key", "can-req-1")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Changed mind"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECOVERY_REQUIRED"))
                .andReturn();
        JsonNode canJson = jsonMapper.readTree(canRes.getResponse().getContentAsString());
        UUID cancellationId = UUID.fromString(canJson.path("id").asString());
        UUID systemRefundId =
                UUID.fromString(canJson.path("financialRecoveryReference").asString());

        // Attempting a second refund referencing the same cancellationRequestId fails closed (409 CONFLICT)
        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), "/api/v1/merchant/orders/" + ord.orderId() + "/refunds")
                        .header("Idempotency-Key", "dup-can-refund")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "cancellationRequestId", cancellationId,
                                "reasonCode", "ORDER_CANCELLATION",
                                "reason", "Must not duplicate cancellation recovery"))))
                .andExpect(status().isConflict());

        // Merchant can execute the existing queued cancellation recovery obligation cleanly once
        suite.mockMvc()
                .perform(merchantPost(
                        owner, store.tenantId(), "/api/v1/merchant/refunds/" + systemRefundId + "/execute"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        assertThat(fakeProvider.createRefundCallCount()).isEqualTo(1);
    }

    private PrepaidOrderSetup createConfirmedPrepaidOrderWithoutShipment(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            int stockQty,
            long unitPricePaise,
            String prefix)
            throws Exception {
        UUID tenantId = store.tenantId();
        configureLiveConnection(owner.userId(), tenantId);
        SeededProduct p = seedProductAndShipping(tenantId, stockQty, unitPricePaise, prefix);
        UUID addressId = createAddress(store, shopper);
        long ver = addToCart(store, shopper, p.variantId(), stockQty);
        MvcResult qRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/checkout/quote")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("cartVersion", ver, "paymentMethod", "PREPAID", "addressId", addressId))))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(qRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
        MvcResult oRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/checkout/orders")
                        .header("Idempotency-Key", "ord-" + prefix + "-" + UUID.randomUUID())
                        .content(jsonMapper.writeValueAsString(Map.of("quoteId", quoteId))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode oJson = jsonMapper.readTree(oRes.getResponse().getContentAsString());
        UUID orderId = UUID.fromString(oJson.path("orderId").asString());
        long grandTotal = oJson.path("grandTotalPaise").asLong();

        AuthenticatedActor shopperActor = new AuthenticatedActor(
                shopper.userId(),
                AuthAudience.SHOPPER,
                AuthSessionState.AUTHENTICATED,
                tenantId,
                UUID.randomUUID(),
                null,
                false);
        var att = initiationService.initiate(shopperActor, tenantId, orderId, List.of(), "init-" + orderId);
        UUID connectionId = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT connection_id FROM public.payment_attempts WHERE tenant_id = :tid AND id = :aid")
                        .param("tid", tenantId)
                        .param("aid", att.attemptId())
                        .query(UUID.class)
                        .single());
        String payId = "pay_" + prefix + "_" + orderId.toString().substring(0, 8);
        fakeProvider.seedProviderPayment(new ProviderPaymentSummary(
                payId, att.providerOrderId(), att.expectedAmountPaise(), "INR", "captured", true, null, null));
        orderConfirmationPort.confirmActiveOrRecoverLateCapture(new OrderCaptureConfirmationCommand(
                tenantId, orderId, grandTotal, "INR", connectionId, payId, ActorType.SYSTEM, "test:capture", null));
        // Ensure transaction record exists with captured status
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.payment_transactions (
                                id, tenant_id, order_id, attempt_id, connection_id,
                                expected_external_account_id, mode, provider, provider_order_id,
                                provider_payment_id, type, amount_paise, currency, provider_state,
                                signature_verified, authoritative_source, commercial_status,
                                occurred_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :oid, :aid, :cid,
                                :acct, 'LIVE', 'RAZORPAY', :poid,
                                :pid, 'CAPTURE', :amt, 'INR', 'captured',
                                true, 'WEBHOOK', 'CONFIRMED_ORDER',
                                now(), 1, now(), now()
                            ) ON CONFLICT DO NOTHING
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("aid", att.attemptId())
                    .param("cid", connectionId)
                    .param("acct", ACCOUNT_ID)
                    .param("poid", att.providerOrderId())
                    .param("pid", payId)
                    .param("amt", grandTotal)
                    .update();
            return null;
        });
        Map<String, Object> itemRow = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id, line_total_paise FROM public.order_items "
                                + "WHERE tenant_id = :tid AND order_id = :oid LIMIT 1")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query()
                        .singleRow());
        return new PrepaidOrderSetup(
                orderId,
                (UUID) itemRow.get("id"),
                p.variantId(),
                p.locationId(),
                payId,
                ((Number) itemRow.get("line_total_paise")).longValue(),
                grandTotal);
    }

    private PrepaidOrderSetup createDeliveredPrepaidOrder(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            int qty,
            long unitPricePaise,
            String prefix)
            throws Exception {
        PrepaidOrderSetup ord =
                createConfirmedPrepaidOrderWithoutShipment(store, owner, shopper, qty, unitPricePaise, prefix);
        String shipPath = "/api/v1/merchant/orders/" + ord.orderId() + "/shipments";
        MvcResult sRes = suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), shipPath)
                        .header("Idempotency-Key", "ship-" + prefix)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "carrier",
                                "MANUAL",
                                "items",
                                List.of(Map.of("orderItemId", ord.orderItemId(), "quantity", qty))))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID shipmentId = UUID.fromString(jsonMapper
                .readTree(sRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), "/api/v1/merchant/shipments/" + shipmentId + "/pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(
                        merchantPost(owner, store.tenantId(), "/api/v1/merchant/shipments/" + shipmentId + "/dispatch"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, store.tenantId(), "/api/v1/merchant/shipments/" + shipmentId + "/deliver"))
                .andExpect(status().isOk());
        return ord;
    }

    private UUID createConfirmedCodOrder(
            StoreFixture store, ShopperSessionFixture shopper, long unitPricePaise, String prefix) throws Exception {
        UUID tenantId = store.tenantId();
        SeededProduct p = seedProductAndShipping(tenantId, 2, unitPricePaise, prefix);
        UUID addrId = createAddress(store, shopper);
        long cartVer = addToCart(store, shopper, p.variantId(), 1);
        MvcResult qRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/checkout/quote")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("cartVersion", cartVer, "paymentMethod", "COD", "addressId", addrId))))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(qRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
        MvcResult oRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/checkout/orders")
                        .header("Idempotency-Key", "cod-place-" + prefix)
                        .content(jsonMapper.writeValueAsString(Map.of("quoteId", quoteId))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(oRes.getResponse().getContentAsString())
                .path("orderId")
                .asString());
    }

    private UUID createInspectedReturn(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            PrepaidOrderSetup ord,
            String resolution,
            int qty,
            String prefix)
            throws Exception {
        UUID tenantId = store.tenantId();
        MvcResult rRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/account/returns/orders/" + ord.orderId())
                        .header("Idempotency-Key", prefix + "-req")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "reason",
                                "DEFECTIVE",
                                "requestedResolution",
                                resolution,
                                "items",
                                List.of(Map.of("orderItemId", ord.orderItemId(), "quantity", qty))))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rJson = jsonMapper.readTree(rRes.getResponse().getContentAsString());
        UUID reqId = UUID.fromString(rJson.path("id").asString());
        UUID retItemId = UUID.fromString(rJson.path("items").get(0).path("id").asString());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + reqId + "/approve")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Approved"))))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + reqId + "/receive")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId",
                                retItemId,
                                "stockLocationId",
                                ord.locationId(),
                                "quantity",
                                qty,
                                "operationKey",
                                prefix + "-rcpt"))))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + reqId + "/inspect")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId",
                                retItemId,
                                "stockLocationId",
                                ord.locationId(),
                                "restockQuantity",
                                qty,
                                "quarantineQuantity",
                                0,
                                "reason",
                                "Inspected",
                                "operationKey",
                                prefix + "-insp"))))
                .andExpect(status().isOk());
        return reqId;
    }

    private SeededProduct seedProductAndShipping(UUID tenantId, int stockQty, long unitPricePaise, String prefix) {
        return suite.executeInTrustedTenantTx(tenantId, () -> {
            UUID prodId = UUID.randomUUID();
            UUID varId = UUID.randomUUID();
            UUID locId = UUID.randomUUID();
            String gstin = "29ABCDE1234F1Z" + GstinValidator.computeCheckDigit("29ABCDE1234F1Z");
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET gst_registration_type = 'REGULAR', gstin = :gstin, "
                            + "registered_state_code = 'KA', tax_inclusive_pricing = false, cod_enabled = true "
                            + "WHERE tenant_id = :tid")
                    .param("gstin", gstin)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'Kit Jersey', :slug, 'PUBLISHED', :tc, '61091000', 'IN', true, now(), 1, now(), now())")
                    .param("id", prodId)
                    .param("tid", tenantId)
                    .param(
                            "slug",
                            "kit-" + prefix + "-" + UUID.randomUUID().toString().substring(0, 6))
                    .param("tc", ProductTaxClass.ZERO_RATED.name())
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                            + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, :code, 'BLR Hub', '100 Ft Rd', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now()) "
                            + "ON CONFLICT DO NOTHING")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .param("code", "blr-" + prefix)
                    .update();
            UUID existingLoc = jdbcClient
                    .sql("SELECT id FROM public.stock_locations WHERE tenant_id = :tid ORDER BY created_at ASC LIMIT 1")
                    .param("tid", tenantId)
                    .query(UUID.class)
                    .single();
            jdbcClient
                    .sql("INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                            + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, :pid, :sku, :sig, :price, NULL, 'INR', true, 250, 1, now(), now())")
                    .param("id", varId)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .param(
                            "sku",
                            ("SKU-" + prefix + "-"
                                            + UUID.randomUUID().toString().substring(0, 6))
                                    .toUpperCase(Locale.ROOT))
                    .param("sig", "STD:" + prefix.toUpperCase(Locale.ROOT))
                    .param("price", unitPricePaise)
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, "
                            + "reserved, allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, :vid, :lid, :qty, 0, 0, 0, 1, false, 1, now(), now())")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", varId)
                    .param("lid", existingLoc)
                    .param("qty", stockQty)
                    .update();
            Long taxExists = jdbcClient
                    .sql("SELECT COUNT(*) FROM public.shipping_zones WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .query(Long.class)
                    .single();
            if (taxExists == 0L) {
                UUID gstTax = UUID.randomUUID();
                jdbcClient
                        .sql(
                                "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                        + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                                        + "VALUES (:id, :tid, 'ZERO_RATED', '61091000', 0, 0, now() - interval '1 day', 'ACTIVE', 1, now(), now())")
                        .param("id", gstTax)
                        .param("tid", tenantId)
                        .update();
                String ratesJson = jsonMapper.writeValueAsString(
                        Map.of("flatChargePaise", 0L, "shippingTaxRuleId", gstTax.toString()));
                String codJson = jsonMapper.writeValueAsString(Map.of(
                        "enabled",
                        true,
                        "feePaise",
                        0L,
                        "minimumPaise",
                        0L,
                        "maximumPaise",
                        10_000_000L,
                        "allowCustomItems",
                        true,
                        "taxRuleId",
                        gstTax.toString()));
                jdbcClient
                        .sql(
                                "INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                                        + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'KA-BLR', "
                                        + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), cast(:cod as jsonb), "
                                        + "true, 1, now(), now())")
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param("rates", ratesJson)
                        .param("cod", codJson)
                        .update();
            }
            return new SeededProduct(prodId, varId, existingLoc);
        });
    }

    private void configureLiveConnection(UUID ownerUserId, UUID tenantId) {
        AuthenticatedActor owner = new AuthenticatedActor(
                ownerUserId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                clock.instant(),
                true);
        boolean exists = connectionService.listConnections(owner, tenantId).connections().stream()
                .anyMatch(c -> c.mode() == PaymentMode.LIVE);
        if (!exists) {
            connectionService.configureOrRotateConnection(
                    owner,
                    tenantId,
                    new ConfigurePaymentConnectionRequest(
                            PaymentProvider.RAZORPAY,
                            PaymentMode.LIVE,
                            ACCOUNT_ID,
                            KEY_ID,
                            "secret-key-" + UUID.randomUUID(),
                            "secret-wh-" + UUID.randomUUID()),
                    null);
        }
    }

    private UUID createAddress(StoreFixture store, ShopperSessionFixture shopper) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/account/addresses")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "recipientName", "Refund Shopper",
                                "phone", "+919876543210",
                                "line1", "10 MG Road",
                                "city", "Bengaluru",
                                "stateCode", "KA",
                                "postalCode", "560001",
                                "country", "IN"))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private long addToCart(StoreFixture store, ShopperSessionFixture shopper, UUID varId, int qty) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/cart/items")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("variantId", varId, "quantity", qty, "selections", List.of()))))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("version")
                .asLong();
    }

    private MockHttpServletRequestBuilder merchantPost(MerchantSessionFixture m, UUID tenantId, String path) {
        return post(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-CSRF-Token", m.csrfToken())
                .cookie(m.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON);
    }

    private MockHttpServletRequestBuilder merchantGet(MerchantSessionFixture m, UUID tenantId, String path) {
        return get(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(m.sessionCookie());
    }

    private MockHttpServletRequestBuilder shopperPost(ShopperSessionFixture s, StoreFixture store, String path) {
        MockHttpServletRequestBuilder builder = post(path)
                .header("Origin", store.storefrontOrigin())
                .header("X-CSRF-Token", s.csrfToken())
                .cookie(s.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON);
        return suite.applySignedInternalHeaders(builder, "POST", path, store.primaryHost());
    }

    private static void runConcurrent(int threads, java.util.function.IntFunction<Callable<Void>> taskFactory)
            throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return taskFactory.apply(idx).call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Void> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }
    }

    private record SeededProduct(UUID productId, UUID variantId, UUID locationId) {}

    private record PrepaidOrderSetup(
            UUID orderId,
            UUID orderItemId,
            UUID variantId,
            UUID locationId,
            String providerPaymentId,
            long lineTotalPaise,
            long grandTotalPaise) {}
}
