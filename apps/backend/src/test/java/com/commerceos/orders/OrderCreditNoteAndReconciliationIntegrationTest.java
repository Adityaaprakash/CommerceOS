package com.commerceos.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import com.commerceos.orders.application.OrderCreditNotePort;
import com.commerceos.orders.application.OrderCreditNotePort.IssueCreditNotesCommand;
import com.commerceos.orders.domain.CreditNoteAllocationPolicy.CreditNoteItemTarget;
import com.commerceos.payments.application.MerchantPaymentConnectionService;
import com.commerceos.payments.application.MerchantPaymentDtos.ConfigurePaymentConnectionRequest;
import com.commerceos.payments.application.PaymentInitiationService;
import com.commerceos.payments.application.PaymentProviderPort.CreateRefundOutcome;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.application.PaymentProviderPort.ProviderRefundSummary;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.internal.gateway.FakePaymentProviderAdapter;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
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
 * Full-stack Phase 7C.5 integration verification covering GST credit note issuance, original
 * invoice linkage, partial &amp; multi-shipment split reconciliation, cumulative balance caps,
 * duplicate &amp; concurrent issuance protection, original &amp; credit-note DB immutability,
 * PDFBox generation &amp; signed S3 private downloads, tenant isolation, shopper IDOR,
 * RESTRICTED continuity, and PostgreSQL transaction rollback safety.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class OrderCreditNoteAndReconciliationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7C5_4mK9x";
    private static final String MIGRATION_PW = "TestMig7C5_7qL2v";
    private static final String RUNTIME_PW = "TestApp7C5_9tR5w";
    private static final String KEY_ID = "rzp_live_Cn7C51234";
    private static final String ACCOUNT_ID = "acc_creditnote_7c5";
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
        registry.add("commerceos.storage.endpoint", () -> s3Endpoint);
        registry.add("commerceos.storage.region", () -> "ap-south-1");
        registry.add("commerceos.storage.access-key", () -> S3_ACCESS);
        registry.add("commerceos.storage.secret-key", () -> S3_SECRET);
        registry.add("commerceos.storage.quarantine-bucket", () -> QUARANTINE_BUCKET);
        registry.add("commerceos.storage.media-bucket", () -> MEDIA_BUCKET);
        registry.add("commerceos.storage.path-style-access", () -> "true");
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
    private OrderConfirmationPort orderConfirmationPort;

    @Autowired
    private OrderCreditNotePort orderCreditNotePort;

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
    void partialAndMultipleRefundsAndMultiInvoiceSplitReconcileGstAndBalances() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cn7c5.split@commerceos.test");
        StoreFixture store = s.kitroom();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        TwoSkuOrder ord = createTwoSkuConfirmedPrepaidOrder(store, owner, shopper, 100_000L, 120_000L, "split");

        // Shipment 1: 1 unit of SKU-A + 1 unit of SKU-B -> INV-2026-00001
        UUID ship1Id = createPackAndDispatchShipment(
                owner,
                store.tenantId(),
                ord.orderId(),
                "s1",
                List.of(
                        Map.of("orderItemId", ord.itemAId(), "quantity", 1),
                        Map.of("orderItemId", ord.itemBId(), "quantity", 1)));
        MvcResult inv1Res = suite.mockMvc()
                .perform(merchantGet(
                        owner,
                        store.tenantId(),
                        "/api/v1/merchant/orders/" + ord.orderId() + "/invoice?shipmentId=" + ship1Id))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode inv1Json = jsonMapper.readTree(inv1Res.getResponse().getContentAsString());
        UUID inv1Id = UUID.fromString(inv1Json.path("id").asString());
        String inv1Number = inv1Json.path("invoiceNumber").asString();
        long inv1Total = inv1Json.path("grandTotalPaise").asLong();

        // Refund #1 (order adjustment BEFORE Shipment 2): auto-issues CN-2026-00001 linked to INV-1
        long adjustmentPaise = 10_000L;
        UUID refund1Id = scriptAndExecuteAdjustmentRefund(
                owner,
                store.tenantId(),
                ord.orderId(),
                ord.providerPaymentId(),
                "rfnd_cn_adj1",
                "cn-adj-1",
                adjustmentPaise);

        // Shipment 2: remaining 1 unit of SKU-A + remaining 1 unit of SKU-B -> INV-2026-00002 (verifies CN-1 did not
        // confuse invoice allocation!)
        UUID ship2Id = createPackAndDispatchShipment(
                owner,
                store.tenantId(),
                ord.orderId(),
                "s2",
                List.of(
                        Map.of("orderItemId", ord.itemAId(), "quantity", 1),
                        Map.of("orderItemId", ord.itemBId(), "quantity", 1)));
        MvcResult inv2Res = suite.mockMvc()
                .perform(merchantGet(
                        owner,
                        store.tenantId(),
                        "/api/v1/merchant/orders/" + ord.orderId() + "/invoice?shipmentId=" + ship2Id))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode inv2Json = jsonMapper.readTree(inv2Res.getResponse().getContentAsString());
        UUID inv2Id = UUID.fromString(inv2Json.path("id").asString());
        String inv2Number = inv2Json.path("invoiceNumber").asString();
        long inv2Total = inv2Json.path("grandTotalPaise").asLong();
        assertThat(inv2Id).isNotEqualTo(inv1Id);
        assertThat(inv1Total + inv2Total).isEqualTo(ord.grandTotalPaise());

        // Original merchant & shopper default invoice GET still returns INVOICE (never shadowed by CREDIT_NOTE)
        suite.mockMvc()
                .perform(merchantGet(owner, store.tenantId(), "/api/v1/merchant/orders/" + ord.orderId() + "/invoice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("INVOICE"))
                .andExpect(jsonPath("$.invoiceNumber").value(inv2Number));
        suite.mockMvc()
                .perform(shopperGet(shopper, store, "/api/v1/account/orders/" + ord.orderId() + "/invoice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("INVOICE"));

        // Deliver both shipments, then create an inspected return for 1x SKU-A + 2x SKU-B
        for (UUID sid : List.of(ship1Id, ship2Id)) {
            suite.mockMvc()
                    .perform(merchantPost(owner, store.tenantId(), "/api/v1/merchant/shipments/" + sid + "/deliver"))
                    .andExpect(status().isOk());
        }
        UUID returnReqId = createInspectedMultiSkuReturn(
                store, owner, shopper, ord.orderId(), "REFUND", ord.itemAId(), 1, ord.itemBId(), 2, "ret-cn2");

        long halfItemA = ord.itemALineTotalPaise() / 2L;
        long refund2Amount = ord.itemBLineTotalPaise() + halfItemA;
        UUID refund2Id = scriptAndExecuteReturnRefund(
                owner,
                store.tenantId(),
                ord.orderId(),
                returnReqId,
                ord.providerPaymentId(),
                "rfnd_cn_part2",
                "cn-part-2",
                refund2Amount);

        // Inspect reconciled credit notes -> 3 credit notes (1 for refund1 on inv1, 2 for refund2 split across inv1 &
        // inv2)
        MvcResult cnListRes = suite.mockMvc()
                .perform(merchantGet(
                        owner, store.tenantId(), "/api/v1/merchant/orders/" + ord.orderId() + "/credit-notes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalInvoicedPaise").value(inv1Total + inv2Total))
                .andExpect(jsonPath("$.totalCreditedPaise").value(adjustmentPaise + refund2Amount))
                .andExpect(jsonPath("$.creditNotes.length()").value(3))
                .andExpect(jsonPath("$.refundLinks.length()").value(3))
                .andExpect(jsonPath("$.invoiceBalances.length()").value(2))
                .andReturn();

        JsonNode cnList = jsonMapper.readTree(cnListRes.getResponse().getContentAsString());
        assertReconciledCreditNotesAndGst(
                owner,
                store,
                ord.orderId(),
                inv1Id,
                inv1Number,
                inv2Number,
                refund1Id,
                refund2Id,
                adjustmentPaise,
                refund2Amount,
                cnList);
    }

    private UUID scriptAndExecuteAdjustmentRefund(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID orderId,
            String providerPaymentId,
            String providerRefundId,
            String idempotencyKey,
            long amountPaise)
            throws Exception {
        fakeProvider.scriptNextCreateRefund(cmd -> new CreateRefundOutcome.Created(new ProviderRefundSummary(
                providerRefundId,
                providerPaymentId,
                amountPaise,
                "INR",
                cmd.receipt(),
                "processed",
                null,
                null,
                null,
                null,
                null)));
        MvcResult refRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/refunds")
                        .header("Idempotency-Key", idempotencyKey)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "amountPaise", amountPaise,
                                "reasonCode", "DELAY_COMPENSATION",
                                "reason", "Partial pre-shipment adjustment"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(refRes.getResponse().getContentAsString())
                .path("refundId")
                .asString());
    }

    private UUID scriptAndExecuteReturnRefund(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID orderId,
            UUID returnRequestId,
            String providerPaymentId,
            String providerRefundId,
            String idempotencyKey,
            long totalAmountPaise)
            throws Exception {
        fakeProvider.scriptNextCreateRefund(cmd -> new CreateRefundOutcome.Created(new ProviderRefundSummary(
                providerRefundId,
                providerPaymentId,
                totalAmountPaise,
                "INR",
                cmd.receipt(),
                "processed",
                null,
                null,
                null,
                null,
                null)));
        MvcResult refRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/refunds")
                        .header("Idempotency-Key", idempotencyKey)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnRequestId", returnRequestId,
                                "reasonCode", "RETURN_SETTLED",
                                "reason", "Multi-shipment return refund"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(refRes.getResponse().getContentAsString())
                .path("refundId")
                .asString());
    }

    private UUID createInspectedMultiSkuReturn(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            UUID orderId,
            String requestedResolution,
            UUID itemAId,
            int qtyA,
            UUID itemBId,
            int qtyB,
            String prefix)
            throws Exception {
        UUID tenantId = store.tenantId();
        UUID locId = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "SELECT id FROM public.stock_locations WHERE tenant_id = :tid ORDER BY created_at ASC LIMIT 1")
                        .param("tid", tenantId)
                        .query(UUID.class)
                        .single());
        List<Map<String, Object>> reqItems = qtyB > 0
                ? List.of(
                        Map.of("orderItemId", itemAId, "quantity", qtyA),
                        Map.of("orderItemId", itemBId, "quantity", qtyB))
                : List.of(Map.of("orderItemId", itemAId, "quantity", qtyA));
        MvcResult rRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/account/returns/orders/" + orderId)
                        .header("Idempotency-Key", prefix + "-req")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "reason", "DEFECTIVE", "requestedResolution", requestedResolution, "items", reqItems))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rJson = jsonMapper.readTree(rRes.getResponse().getContentAsString());
        UUID reqId = UUID.fromString(rJson.path("id").asString());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + reqId + "/approve")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Approved"))))
                .andExpect(status().isOk());
        for (int i = 0; i < rJson.path("items").size(); i++) {
            JsonNode ri = rJson.path("items").get(i);
            UUID riId = UUID.fromString(ri.path("id").asString());
            UUID oiId = UUID.fromString(ri.path("orderItemId").asString());
            int q = oiId.equals(itemAId) ? qtyA : qtyB;
            suite.mockMvc()
                    .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + reqId + "/receive")
                            .content(jsonMapper.writeValueAsString(Map.of(
                                    "returnItemId", riId,
                                    "stockLocationId", locId,
                                    "quantity", q,
                                    "operationKey", prefix + "-rcpt-" + i))))
                    .andExpect(status().isOk());
            suite.mockMvc()
                    .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + reqId + "/inspect")
                            .content(jsonMapper.writeValueAsString(Map.of(
                                    "returnItemId",
                                    riId,
                                    "stockLocationId",
                                    locId,
                                    "restockQuantity",
                                    q,
                                    "quarantineQuantity",
                                    0,
                                    "reason",
                                    "Inspected",
                                    "operationKey",
                                    prefix + "-insp-" + i))))
                    .andExpect(status().isOk());
        }
        return reqId;
    }

    @Test
    void codExchangeFallbackOfflineRefundIssuesCreditNoteAndSignedPdf() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cn7c6.codfb@commerceos.test");
        StoreFixture store = s.kitroom();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        UUID tenantId = store.tenantId();

        UUID[] variants = seedTwoStandardGstVariants(tenantId, 100_000L, 50_000L, "codfb");
        UUID addrId = createAddress(store, shopper);
        long ver = addToCart(store, shopper, variants[0], 1);
        MvcResult qRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/checkout/quote")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("cartVersion", ver, "paymentMethod", "COD", "addressId", addrId))))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(qRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
        MvcResult oRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/checkout/orders")
                        .header("Idempotency-Key", "ord-codfb-1")
                        .content(jsonMapper.writeValueAsString(Map.of("quoteId", quoteId))))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode oJson = jsonMapper.readTree(oRes.getResponse().getContentAsString());
        UUID orderId = UUID.fromString(oJson.path("orderId").asString());
        long grandTotal = oJson.path("grandTotalPaise").asLong();
        UUID orderItemId = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(UUID.class)
                        .single());

        UUID shipId = createPackAndDispatchShipment(
                owner, tenantId, orderId, "codfb-s1", List.of(Map.of("orderItemId", orderItemId, "quantity", 1)));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/deliver"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/cod-collect")
                        .header("Idempotency-Key", "codfb-col-1")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "collectedAmountPaise", grandTotal,
                                "currency", "INR",
                                "collectionSource", "COURIER",
                                "collectionEvidence", "AWB-CODFB-1"))))
                .andExpect(status().isOk());

        UUID retReqId = createInspectedMultiSkuReturn(
                store, owner, shopper, orderId, "EXCHANGE", orderItemId, 1, orderItemId, 0, "codfb-ret");
        // Wipe sellable stock so equal-price exchange triggers STOCK_UNAVAILABLE_REFUND_FALLBACK
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 0, reserved = 0, allocated = 0 "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", variants[0])
                    .update();
            return null;
        });
        UUID retItemId = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.return_items WHERE tenant_id = :tid AND return_request_id = :rid")
                        .param("tid", tenantId)
                        .param("rid", retReqId)
                        .query(UUID.class)
                        .single());
        suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/account/returns/" + retReqId + "/exchange")
                        .header("Idempotency-Key", "codfb-exch")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("returnItemId", retItemId, "targetVariantId", variants[0], "quantity", 1))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("STOCK_UNAVAILABLE_REFUND_FALLBACK"));

        // Offline COD refund settles immediately -> auto-issues CREDIT_NOTE linked to dispatch INVOICE + signed PDF
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/refunds")
                        .header("Idempotency-Key", "codfb-refund-1")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnRequestId", retReqId,
                                "refundChannel", "BANK_TRANSFER",
                                "offlinePayoutRef", "UTR-CODFB-7C6",
                                "reasonCode", "EXCHANGE_STOCK_UNAVAILABLE",
                                "reason", "COD exchange fallback refund"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refundSourceType").value("RETURN_FALLBACK"));

        MvcResult cnRes = suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/credit-notes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCreditedPaise").value(grandTotal))
                .andExpect(jsonPath("$.creditNotes.length()").value(1))
                .andExpect(jsonPath("$.creditNotes[0].pdfStatus").value("READY"))
                .andReturn();
        String url = jsonMapper
                .readTree(cnRes.getResponse().getContentAsString())
                .path("creditNotes")
                .get(0)
                .path("downloadUrl")
                .asString();
        HttpResponse<byte[]> pdf = HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(new String(pdf.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }

    private void assertReconciledCreditNotesAndGst(
            MerchantSessionFixture owner,
            StoreFixture store,
            UUID orderId,
            UUID inv1Id,
            String inv1Number,
            String inv2Number,
            UUID refund1Id,
            UUID refund2Id,
            long halfItemA,
            long refund2Amount,
            JsonNode cnList)
            throws Exception {
        assertThat(cnList.path("creditNotes").get(0).path("invoiceNumber").asString())
                .startsWith("CN-");
        assertThat(cnList.path("creditNotes").get(0).path("documentKind").asString())
                .isEqualTo("CREDIT_NOTE");
        assertThat(cnList.path("creditNotes").get(0).path("originalInvoiceId").asString())
                .isEqualTo(inv1Id.toString());

        long refund2LinkedSum = 0L;
        for (JsonNode link : cnList.path("refundLinks")) {
            if (link.path("refundId").asString().equals(refund2Id.toString())) {
                refund2LinkedSum += link.path("amountPaise").asLong();
            }
        }
        assertThat(refund2LinkedSum).isEqualTo(refund2Amount);

        for (JsonNode cn : cnList.path("creditNotes")) {
            long taxable = cn.path("taxablePaise").asLong();
            long tax = cn.path("taxPaise").asLong();
            long gstSum = cn.path("cgstPaise").asLong()
                    + cn.path("sgstPaise").asLong()
                    + cn.path("utgstPaise").asLong()
                    + cn.path("igstPaise").asLong();
            assertThat(tax).isEqualTo(gstSum).isPositive();
            assertThat(cn.path("grandTotalPaise").asLong()).isEqualTo(taxable + tax);
            assertThat(cn.path("pdfStatus").asString()).isEqualTo("READY");
            assertThat(cn.path("downloadUrl").asString())
                    .contains(S3.getMappedPort(9000).toString());
        }

        suite.mockMvc()
                .perform(merchantPost(
                        owner, store.tenantId(), "/api/v1/merchant/refunds/" + refund1Id + "/credit-notes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true))
                .andExpect(jsonPath("$.totalCreditedPaise").value(halfItemA))
                .andExpect(jsonPath("$.creditNotes.length()").value(1));

        assertThat(inv1Number).startsWith("INV-");
        assertThat(inv2Number).startsWith("INV-");
    }

    @Test
    void idempotencyConcurrencyImmutabilityPdfAndIsolationVerified() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("cn7c5.sec@commerceos.test");
        StoreFixture kitStore = s.kitroom();
        MerchantSessionFixture kitOwner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture kitShopper = s.kitroomShopper();
        MerchantSessionFixture loomOwner = suite.stepUpMerchant(s.loomcraftOwner());
        ShopperSessionFixture loomShopper = s.loomcraftShopper();

        TwoSkuOrder ord = createTwoSkuConfirmedPrepaidOrder(kitStore, kitOwner, kitShopper, 50_000L, 60_000L, "sec");
        UUID shipId = createPackAndDispatchShipment(
                kitOwner,
                kitStore.tenantId(),
                ord.orderId(),
                "sec-s1",
                List.of(
                        Map.of("orderItemId", ord.itemAId(), "quantity", 2),
                        Map.of("orderItemId", ord.itemBId(), "quantity", 2)));
        suite.mockMvc()
                .perform(merchantPost(
                        kitOwner, kitStore.tenantId(), "/api/v1/merchant/shipments/" + shipId + "/deliver"))
                .andExpect(status().isOk());

        long halfOrder = ord.grandTotalPaise() / 2L;
        fakeProvider.scriptNextCreateRefund(cmd -> new CreateRefundOutcome.Created(new ProviderRefundSummary(
                "rfnd_cn_sec1",
                ord.providerPaymentId(),
                halfOrder,
                "INR",
                cmd.receipt(),
                "processed",
                null,
                null,
                null,
                null,
                null)));
        MvcResult refRes = suite.mockMvc()
                .perform(merchantPost(
                                kitOwner, kitStore.tenantId(), "/api/v1/merchant/orders/" + ord.orderId() + "/refunds")
                        .header("Idempotency-Key", "cn-sec-1")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "amountPaise", halfOrder,
                                "reasonCode", "QUALITY_ISSUE",
                                "reason", "Partial adjustment refund"))))
                .andExpect(status().isOk())
                .andReturn();
        UUID refundId = UUID.fromString(jsonMapper
                .readTree(refRes.getResponse().getContentAsString())
                .path("refundId")
                .asString());

        // 1. Concurrent reconciliation race (2 threads) -> only 1 credit note created, zero duplicates
        AtomicInteger successCount = new AtomicInteger();
        runConcurrent(2, idx -> () -> {
            suite.mockMvc()
                    .perform(merchantPost(
                            kitOwner, kitStore.tenantId(), "/api/v1/merchant/refunds/" + refundId + "/credit-notes"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalCreditedPaise").value(halfOrder))
                    .andExpect(jsonPath("$.creditNotes.length()").value(1));
            successCount.incrementAndGet();
            return null;
        });
        assertThat(successCount.get()).isEqualTo(2);

        // 2. Private PDF rendering & signed S3 download verified by owner & owning shopper
        MvcResult shopListRes = suite.mockMvc()
                .perform(shopperGet(kitShopper, kitStore, "/api/v1/account/orders/" + ord.orderId() + "/credit-notes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.creditNotes.length()").value(1))
                .andReturn();
        JsonNode shopList = jsonMapper.readTree(shopListRes.getResponse().getContentAsString());
        UUID creditNoteId =
                UUID.fromString(shopList.path("creditNotes").get(0).path("id").asString());
        String signedUrl =
                shopList.path("creditNotes").get(0).path("downloadUrl").asString();
        UUID originalInvoiceId = UUID.fromString(
                shopList.path("creditNotes").get(0).path("originalInvoiceId").asString());

        HttpClient http = HttpClient.newHttpClient();
        HttpResponse<byte[]> pdfResp = http.send(
                HttpRequest.newBuilder(URI.create(signedUrl)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(pdfResp.statusCode()).isEqualTo(200);
        assertThat(new String(pdfResp.body(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Unsigned private S3 URL without signature query parameters fails closed (403)
        URI baseOnlyUri = URI.create(signedUrl.substring(0, signedUrl.indexOf('?')));
        HttpResponse<byte[]> unsignedResp =
                http.send(HttpRequest.newBuilder(baseOnlyUri).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(unsignedResp.statusCode()).isIn(401, 403);

        // Merchant single credit note endpoint & anonymous fail-closed
        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitStore.tenantId(), "/api/v1/merchant/credit-notes/" + creditNoteId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(creditNoteId.toString()));
        suite.mockMvc()
                .perform(get("/api/v1/merchant/credit-notes/" + creditNoteId)
                        .header("X-Tenant-Id", kitStore.tenantId().toString()))
                .andExpect(status().isForbidden());

        // 3. Cross-tenant merchant & cross-shopper IDOR isolation
        suite.mockMvc()
                .perform(merchantGet(
                        loomOwner,
                        s.loomcraft().tenantId(),
                        "/api/v1/merchant/orders/" + ord.orderId() + "/credit-notes"))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(merchantPost(
                        loomOwner, s.loomcraft().tenantId(), "/api/v1/merchant/refunds/" + refundId + "/credit-notes"))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperGet(
                        loomShopper, s.loomcraft(), "/api/v1/account/orders/" + ord.orderId() + "/credit-notes"))
                .andExpect(status().isNotFound());

        // 4. DB immutability triggers, rollback safety, and RESTRICTED continuity
        verifyDbImmutability(originalInvoiceId, creditNoteId);
        verifyRollbackAndRestrictedContinuity(kitStore, kitOwner, ord, refundId);
    }

    private void verifyDbImmutability(UUID originalInvoiceId, UUID creditNoteId) throws Exception {
        try (Connection suConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            assertThatThrownBy(() -> {
                        try (Statement st = suConn.createStatement()) {
                            st.executeUpdate("UPDATE public.invoices SET grand_total_paise = 1 WHERE id = '"
                                    + originalInvoiceId + "'");
                        }
                    })
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> {
                        try (Statement st = suConn.createStatement()) {
                            st.executeUpdate("UPDATE public.invoices SET grand_total_paise = 1 WHERE id = '"
                                    + creditNoteId + "'");
                        }
                    })
                    .isInstanceOf(SQLException.class);
        }
        try (Connection appConn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            assertThatThrownBy(() -> {
                        try (Statement st = appConn.createStatement()) {
                            st.execute("DELETE FROM public.refund_credit_note_links");
                        }
                    })
                    .isInstanceOf(SQLException.class);
        }
    }

    private void verifyRollbackAndRestrictedContinuity(
            StoreFixture kitStore, MerchantSessionFixture kitOwner, TwoSkuOrder ord, UUID refundId) throws Exception {
        UUID fakeRefundId = UUID.randomUUID();
        assertThatThrownBy(() -> suite.executeInTrustedTenantTx(kitStore.tenantId(), () -> {
                    Map<String, Object> existingRefundRow = jdbcClient
                            .sql("SELECT payment_transaction_id, connection_id, expected_external_account_id, "
                                    + "provider_payment_id FROM public.refunds WHERE tenant_id = :tid AND id = :rid")
                            .param("tid", kitStore.tenantId())
                            .param("rid", refundId)
                            .query()
                            .singleRow();
                    jdbcClient
                            .sql("""
                                    INSERT INTO public.refunds (
                                        id, tenant_id, order_id, payment_transaction_id, connection_id,
                                        expected_external_account_id, mode, provider_payment_id,
                                        refund_channel, refund_source_type, operation_key, request_hash,
                                        provider_receipt, provider_refund_id, amount_paise, currency, status,
                                        execution_stage, outcome_uncertainty, exception_required, reason_code, reason,
                                        initiated_by, attempts, max_attempts, resolved_at, version, created_at,
                                        updated_at
                                    ) VALUES (
                                        :id, :tid, :oid, :ptxId, :cid,
                                        :acct, 'LIVE', :ppid,
                                        'GATEWAY', 'MERCHANT_MANUAL', :opKey, NULL,
                                        :receipt, :prid, 5000, 'INR', 'SUCCEEDED',
                                        'COMPLETED', 'NONE', false, 'TEST', 'Rollback probe',
                                        'test', 1, 8, now(), 1, now(), now()
                                    )
                                    """)
                            .param("id", fakeRefundId)
                            .param("tid", kitStore.tenantId())
                            .param("oid", ord.orderId())
                            .param("ptxId", existingRefundRow.get("payment_transaction_id"))
                            .param("cid", existingRefundRow.get("connection_id"))
                            .param("acct", existingRefundRow.get("expected_external_account_id"))
                            .param("ppid", existingRefundRow.get("provider_payment_id"))
                            .param("opKey", "rb-refund-" + fakeRefundId)
                            .param("receipt", "rf_rb_" + fakeRefundId.toString().substring(0, 8))
                            .param("prid", "rfnd_rb_" + fakeRefundId.toString().substring(0, 8))
                            .update();
                    orderCreditNotePort.issueCreditNotesForRefundInTx(new IssueCreditNotesCommand(
                            kitStore.tenantId(),
                            ord.orderId(),
                            fakeRefundId,
                            "rb-cn-test",
                            5000L,
                            "GATEWAY",
                            "TEST",
                            "Rollback probe",
                            ActorType.SYSTEM,
                            "test",
                            null,
                            List.of(new CreditNoteItemTarget(ord.itemAId(), 1, 5000L)),
                            0L,
                            0L,
                            0L,
                            clock.instant()));
                    throw new IllegalStateException("Forced rollback");
                }))
                .isInstanceOf(IllegalStateException.class);
        Long totalCnsAfterRollback = suite.executeInTrustedTenantTx(
                kitStore.tenantId(),
                () -> jdbcClient
                        .sql(
                                "SELECT COUNT(*) FROM public.invoices WHERE tenant_id = :tid AND order_id = :oid AND type = 'CREDIT_NOTE'")
                        .param("tid", kitStore.tenantId())
                        .param("oid", ord.orderId())
                        .query(Long.class)
                        .single());
        assertThat(totalCnsAfterRollback).isEqualTo(1L);

        suite.executeInTrustedTenantTx(
                kitStore.tenantId(),
                () -> jdbcClient
                        .sql("UPDATE public.tenants SET status = 'RESTRICTED' WHERE id = :tid")
                        .param("tid", kitStore.tenantId())
                        .update());
        suite.mockMvc()
                .perform(merchantPost(
                        kitOwner, kitStore.tenantId(), "/api/v1/merchant/refunds/" + refundId + "/credit-notes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true));
        suite.mockMvc()
                .perform(merchantGet(
                        kitOwner, kitStore.tenantId(), "/api/v1/merchant/orders/" + ord.orderId() + "/credit-notes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.creditNotes.length()").value(1));
    }

    private UUID createPackAndDispatchShipment(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID orderId,
            String keySuffix,
            List<Map<String, Object>> items)
            throws Exception {
        MvcResult sRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Idempotency-Key", "ship-" + keySuffix)
                        .content(jsonMapper.writeValueAsString(Map.of("carrier", "MANUAL", "items", items))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID shipmentId = UUID.fromString(jsonMapper
                .readTree(sRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch"))
                .andExpect(status().isOk());
        return shipmentId;
    }

    private TwoSkuOrder createTwoSkuConfirmedPrepaidOrder(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            long unitAPaise,
            long unitBPaise,
            String prefix)
            throws Exception {
        UUID tenantId = store.tenantId();
        UUID[] variants = seedTwoStandardGstVariants(tenantId, unitAPaise, unitBPaise, prefix);
        configureLiveConnection(owner.userId(), tenantId);
        UUID addrId = createAddress(store, shopper);
        addToCart(store, shopper, variants[0], 2);
        long cartVer = addToCart(store, shopper, variants[1], 2);

        MvcResult qRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/checkout/quote")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("cartVersion", cartVer, "paymentMethod", "PREPAID", "addressId", addrId))))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(qRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());

        MvcResult oRes = suite.mockMvc()
                .perform(shopperPost(shopper, store, "/api/v1/checkout/orders")
                        .header("Idempotency-Key", "ord-" + prefix)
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

        List<Map<String, Object>> orderItems = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id, variant_id, line_total_paise FROM public.order_items "
                                + "WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query()
                        .listOfRows());
        UUID itemAId = null;
        long itemATotal = 0L;
        UUID itemBId = null;
        long itemBTotal = 0L;
        for (Map<String, Object> row : orderItems) {
            UUID vid = (UUID) row.get("variant_id");
            if (vid.equals(variants[0])) {
                itemAId = (UUID) row.get("id");
                itemATotal = ((Number) row.get("line_total_paise")).longValue();
            } else {
                itemBId = (UUID) row.get("id");
                itemBTotal = ((Number) row.get("line_total_paise")).longValue();
            }
        }
        return new TwoSkuOrder(orderId, itemAId, itemBId, itemATotal, itemBTotal, payId, grandTotal);
    }

    private UUID[] seedTwoStandardGstVariants(UUID tenantId, long unitAPaise, long unitBPaise, String prefix) {
        return suite.executeInTrustedTenantTx(tenantId, () -> {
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
            UUID stdTaxId = UUID.randomUUID();
            jdbcClient
                    .sql(
                            "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                    + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'STANDARD', '61091000', 0, 1800, now() - interval '1 day', 'ACTIVE', 1, now(), now())")
                    .param("id", stdTaxId)
                    .param("tid", tenantId)
                    .update();
            Long zones = jdbcClient
                    .sql("SELECT COUNT(*) FROM public.shipping_zones WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .query(Long.class)
                    .single();
            if (zones == 0L) {
                UUID shipTax = UUID.randomUUID();
                jdbcClient
                        .sql(
                                "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                        + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                                        + "VALUES (:id, :tid, 'ZERO_RATED', '61091000', 0, 0, now() - interval '1 day', 'ACTIVE', 1, now(), now())")
                        .param("id", shipTax)
                        .param("tid", tenantId)
                        .update();
                jdbcClient
                        .sql(
                                "INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                                        + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'KA-BLR', "
                                        + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), cast(:cod as jsonb), "
                                        + "true, 1, now(), now())")
                        .param("id", UUID.randomUUID())
                        .param("tid", tenantId)
                        .param(
                                "rates",
                                jsonMapper.writeValueAsString(
                                        Map.of("flatChargePaise", 0L, "shippingTaxRuleId", shipTax.toString())))
                        .param(
                                "cod",
                                jsonMapper.writeValueAsString(Map.of(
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
                                        shipTax.toString())))
                        .update();
            }
            UUID v1 = insertVariant(tenantId, existingLoc, unitAPaise, prefix + "-A");
            UUID v2 = insertVariant(tenantId, existingLoc, unitBPaise, prefix + "-B");
            return new UUID[] {v1, v2};
        });
    }

    private UUID insertVariant(UUID tenantId, UUID locId, long unitPricePaise, String code) {
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        jdbcClient
                .sql(
                        "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                + "VALUES (:id, :tid, :title, :slug, 'PUBLISHED', :tc, '61091000', 'IN', true, now(), 1, now(), now())")
                .param("id", prodId)
                .param("tid", tenantId)
                .param("title", "Product " + code)
                .param(
                        "slug",
                        ("slug-" + code + "-" + UUID.randomUUID().toString().substring(0, 6)).toLowerCase(Locale.ROOT))
                .param("tc", ProductTaxClass.STANDARD.name())
                .update();
        jdbcClient
                .sql("INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                        + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, :pid, :sku, :sig, :price, NULL, 'INR', true, 250, 1, now(), now())")
                .param("id", varId)
                .param("tid", tenantId)
                .param("pid", prodId)
                .param(
                        "sku",
                        ("SKU-" + code + "-" + UUID.randomUUID().toString().substring(0, 6)).toUpperCase(Locale.ROOT))
                .param("sig", "STD:" + code.toUpperCase(Locale.ROOT))
                .param("price", unitPricePaise)
                .update();
        jdbcClient
                .sql("INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, "
                        + "reserved, allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, :vid, :lid, 10, 0, 0, 0, 1, false, 1, now(), now())")
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("vid", varId)
                .param("lid", locId)
                .update();
        return varId;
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
                                "recipientName", "CN Shopper",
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

    private MockHttpServletRequestBuilder shopperGet(ShopperSessionFixture s, StoreFixture store, String path) {
        MockHttpServletRequestBuilder builder =
                get(path).header("Origin", store.storefrontOrigin()).cookie(s.sessionCookie());
        return suite.applySignedInternalHeaders(builder, "GET", path, store.primaryHost());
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

    private record TwoSkuOrder(
            UUID orderId,
            UUID itemAId,
            UUID itemBId,
            long itemALineTotalPaise,
            long itemBLineTotalPaise,
            String providerPaymentId,
            long grandTotalPaise) {}
}
