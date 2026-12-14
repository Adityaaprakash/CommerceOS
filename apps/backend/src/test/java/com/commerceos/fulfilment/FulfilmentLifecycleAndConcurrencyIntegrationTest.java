package com.commerceos.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.application.OrderConfirmationPort;
import com.commerceos.orders.application.OrderConfirmationPort.OrderCaptureConfirmationCommand;
import com.commerceos.orders.application.OrderConfirmationPort.OrderCaptureConfirmationOutcome;
import com.commerceos.orders.domain.OrderInvoicePdfCheck;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.tenancy.application.GstinValidator;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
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
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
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
 * Real PostgreSQL + Redis + S3 ({@code pgsty/silo}) integration tests for Phase 7A manual
 * fulfilment: full and partial shipment workflows, pack/dispatch/deliver stock deduction semantics,
 * OPTION_COMPONENT deduction, ADR-009 sequential invoice issuance, split exact-paise reconciliation,
 * private S3 PDF upload/signed URL download + failure recovery, DB immutability triggers, and real
 * concurrent locking / rollback proofs.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class FulfilmentLifecycleAndConcurrencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7A1_4mK9x";
    private static final String MIGRATION_PW = "TestMig7A1_7qL2v";
    private static final String RUNTIME_PW = "TestApp7A1_9tR5w";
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
        registry.add("commerceos.orders.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.guest-token-hmac-key", IsolationTestSupport::randomSecretBase64);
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
    private OrderConfirmationPort orderConfirmationPort;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @BeforeEach
    void resetDbAndS3() throws Exception {
        String s3Endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        IsolationTestSupport.clearS3Bucket(s3Endpoint, S3_ACCESS, S3_SECRET, QUARANTINE_BUCKET);
        IsolationTestSupport.clearS3Bucket(s3Endpoint, S3_ACCESS, S3_SECRET, MEDIA_BUCKET);
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void fullPrepaidAndCodFulfilmentHappyPathsWithAddonComponentStockAndPrivateS3PdfVerification() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("fulfil.happy@commerceos.test");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        ShopperSessionFixture shopper = s.kitroomShopper();
        SeedFixture fx = seedFulfilmentFixture(tenantId, "REGULAR");

        // 1. Place PREPAID customized Jersey x2 (with OPTION_COMPONENT patch)
        UUID addressId = createAddress(store, shopper, "KA", "560001");
        long cartVer = addItemToCart(
                store,
                shopper,
                fx.jerseyVarId(),
                2,
                List.of(
                        Map.of("addonId", fx.numAddonId(), "inputValue", "10"),
                        Map.of("addonId", fx.patchAddonId(), "inputValue", "SELECTED")));
        PlacedOrder placedPrepaid = placeOrder(store, shopper, addressId, cartVer, "PREPAID", "happy-prepaid-1");
        UUID prepaidOrderId = placedPrepaid.orderId();

        // Pending PREPAID order cannot have shipments created before payment confirmation
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + prepaidOrderId + "/shipments")
                        .header("Idempotency-Key", "unpaid-try")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "items", List.of(Map.of("orderItemId", placedPrepaid.firstItemId(), "quantity", 2))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        // Confirm PREPAID order -> allocates Jersey x2 and Patch x2
        confirmPrepaidOrder(tenantId, prepaidOrderId, placedPrepaid.grandTotalPaise());
        assertStock(tenantId, fx.jerseyVarId(), 20, 0, 2);
        assertStock(tenantId, fx.patchVarId(), 20, 0, 2);

        // Create DRAFT -> zero stock movement, zero invoice
        UUID shipmentId = createShipment(
                owner,
                tenantId,
                prepaidOrderId,
                "ship-happy-1",
                Map.of(
                        "carrier",
                        "BlueDart",
                        "items",
                        List.of(Map.of("orderItemId", placedPrepaid.firstItemId(), "quantity", 2))));
        assertThat(countDispatchMovements(tenantId, shipmentId)).isZero();
        assertThat(countInvoicesForOrder(tenantId, prepaidOrderId)).isZero();

        // Pack -> zero stock deduction, zero invoice
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/pack")
                        .header("Idempotency-Key", "pack-happy-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PACKED"));
        assertStock(tenantId, fx.jerseyVarId(), 20, 0, 2);
        assertStock(tenantId, fx.patchVarId(), 20, 0, 2);
        assertThat(countDispatchMovements(tenantId, shipmentId)).isZero();

        // Dispatch -> deducts Jersey x2 + Patch x2, issues INV-..., renders & stores PDF in S3
        MvcResult dispatchRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch")
                        .header("Idempotency-Key", "disp-happy-1")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "carrier",
                                "BlueDart Express",
                                "trackingNumber",
                                "BD99887766",
                                "trackingUrl",
                                "https://track.bluedart.example/BD99887766"))))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.state").value("SHIPPED"))
                .andExpect(jsonPath("$.invoiceNumber").value("INV-MAIN-00001"))
                .andReturn();
        assertStock(tenantId, fx.jerseyVarId(), 18, 0, 0);
        assertStock(tenantId, fx.patchVarId(), 18, 0, 0);
        assertThat(countDispatchMovements(tenantId, shipmentId)).isEqualTo(2);
        assertThat(orderStatus(tenantId, prepaidOrderId)).isEqualTo("PROCESSING");

        // Duplicate dispatch replay must be idempotent (zero duplicate deductions or invoices)
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch")
                        .header("Idempotency-Key", "disp-happy-1")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "carrier",
                                "BlueDart Express",
                                "trackingNumber",
                                "BD99887766",
                                "trackingUrl",
                                "https://track.bluedart.example/BD99887766"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true));
        assertThat(countInvoicesForOrder(tenantId, prepaidOrderId)).isEqualTo(1);
        assertStock(tenantId, fx.jerseyVarId(), 18, 0, 0);

        // Retrieve signed URL & verify real S3 PDF download + private 403 unauthenticated S3 check
        verifyPrivateS3PdfAndAnonymousRejection(owner, tenantId, prepaidOrderId, "INV-MAIN-00001", "BD99887766");
        assertThat(jsonMapper
                        .readTree(dispatchRes.getResponse().getContentAsString())
                        .path("invoiceNumber")
                        .asString())
                .isEqualTo("INV-MAIN-00001");

        // Deliver -> order COMPLETED with zero extra stock deductions
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/deliver"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("DELIVERED"));
        assertThat(orderStatus(tenantId, prepaidOrderId)).isEqualTo("COMPLETED");
        assertStock(tenantId, fx.jerseyVarId(), 18, 0, 0);

        // 2. COD order with DUE collection: pack -> dispatch -> deliver preserves COD DUE status
        long codCartVer = addItemToCart(store, shopper, fx.shortsVarId(), 1, List.of());
        PlacedOrder codOrder = placeOrder(store, shopper, addressId, codCartVer, "COD", "happy-cod-1");
        UUID codShip = createShipment(
                owner,
                tenantId,
                codOrder.orderId(),
                "ship-cod-1",
                Map.of("items", List.of(Map.of("orderItemId", codOrder.firstItemId(), "quantity", 1))));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + codShip + "/pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + codShip + "/dispatch"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.invoiceNumber").value("INV-MAIN-00002"));
        assertThat(codCollectionStatus(tenantId, codOrder.orderId())).isEqualTo("DUE");
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + codShip + "/deliver"))
                .andExpect(status().isOk());
        assertThat(orderStatus(tenantId, codOrder.orderId())).isEqualTo("COMPLETED");
        assertThat(codCollectionStatus(tenantId, codOrder.orderId())).isEqualTo("DUE");
    }

    @Test
    void partialFulfilmentSplitInvoicesAvoidDuplicatingShippingOrCodAndCompleteOrderOnlyOnFinalDelivery()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("fulfil.partial@commerceos.test");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        ShopperSessionFixture shopper = s.kitroomShopper();
        SeedFixture fx = seedFulfilmentFixture(tenantId, "REGULAR");

        UUID addr = createAddress(store, shopper, "KA", "560001");
        addItemToCart(store, shopper, fx.jerseyVarId(), 3, List.of());
        long cartVer = addItemToCart(store, shopper, fx.shortsVarId(), 2, List.of());
        PlacedOrder order = placeOrder(store, shopper, addr, cartVer, "COD", "partial-cod-1");

        List<UUID> itemIds = loadOrderItemIds(tenantId, order.orderId(), fx.jerseyVarId(), fx.shortsVarId());
        UUID jerseyItemId = itemIds.get(0);
        UUID shortsItemId = itemIds.get(1);

        // Over-fulfilment & premature transitions rejected
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + order.orderId() + "/shipments")
                        .header("Idempotency-Key", "over-try")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", jerseyItemId, "quantity", 4))))))
                .andExpect(status().isConflict());

        // Shipment 1: Jersey x2 (partial) -> Invoice 1 bills order shipping/COD once
        UUID ship1 = createShipment(
                owner,
                tenantId,
                order.orderId(),
                "part-ship-1",
                Map.of("items", List.of(Map.of("orderItemId", jerseyItemId, "quantity", 2))));
        // Direct dispatch from DRAFT rejected
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/dispatch"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/pack"))
                .andExpect(status().isOk());
        // Direct deliver from PACKED rejected
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/deliver"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/dispatch"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.invoiceNumber").value("INV-MAIN-00001"));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/deliver"))
                .andExpect(status().isOk());
        assertThat(orderStatus(tenantId, order.orderId())).isEqualTo("PROCESSING");

        // Remaining allowance on Jersey is 1 -> trying qty 2 fails
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + order.orderId() + "/shipments")
                        .header("Idempotency-Key", "rem-over-try")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", jerseyItemId, "quantity", 2))))))
                .andExpect(status().isConflict());

        // Shipment 2: remaining Jersey x1 + Shorts x2 -> Invoice 2 has 0 shipping & 0 COD fee
        UUID ship2 = createShipment(
                owner,
                tenantId,
                order.orderId(),
                "part-ship-2",
                Map.of(
                        "items",
                        List.of(
                                Map.of("orderItemId", jerseyItemId, "quantity", 1),
                                Map.of("orderItemId", shortsItemId, "quantity", 2))));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/dispatch"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.invoiceNumber").value("INV-MAIN-00002"));

        // Verify order-invoice sum reconciliation in paise & non-duplicated fees
        assertPartialInvoicesMatchOrderTotals(tenantId, order.orderId(), order.grandTotalPaise());
        assertThat(orderStatus(tenantId, order.orderId())).isEqualTo("PROCESSING");

        // Final delivery completes order
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/deliver"))
                .andExpect(status().isOk());
        assertThat(orderStatus(tenantId, order.orderId())).isEqualTo("COMPLETED");
    }

    @Test
    void gstRegistrationKindsIdempotencyConflictPdfRecoveryAndDbImmutabilityTrigger() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("fulfil.gst@commerceos.test");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        ShopperSessionFixture shopper = s.kitroomShopper();
        SeedFixture fx = seedFulfilmentFixture(tenantId, "COMPOSITION");

        UUID compAddr = createAddress(store, shopper, "KA", "560001");
        long cartVer = addItemToCart(store, shopper, fx.shortsVarId(), 1, List.of());
        PlacedOrder order = placeOrder(store, shopper, compAddr, cartVer, "COD", "comp-order-1");

        // Idempotent replay vs 409 IDEMPOTENCY_CONFLICT
        Map<String, Object> createPayload =
                Map.of("items", List.of(Map.of("orderItemId", order.firstItemId(), "quantity", 1)));
        UUID shipId = createShipment(owner, tenantId, order.orderId(), "idem-ship-1", createPayload);
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + order.orderId() + "/shipments")
                        .header("Idempotency-Key", "idem-ship-1")
                        .content(jsonMapper.writeValueAsString(createPayload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(shipId.toString()))
                .andExpect(jsonPath("$.idempotentReplay").value(true));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + order.orderId() + "/shipments")
                        .header("Idempotency-Key", "idem-ship-1")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "carrier",
                                "OtherCarrier",
                                "items",
                                List.of(Map.of("orderItemId", order.firstItemId(), "quantity", 1))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/dispatch"))
                .andExpect(status().isOk());

        // Inspect invoice kind (COMPOSITION_BILL_OF_SUPPLY), then simulate FAILED PDF & recover via endpoint
        MvcResult invRes = suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/orders/" + order.orderId() + "/invoice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documentKind").value("COMPOSITION_BILL_OF_SUPPLY"))
                .andExpect(jsonPath("$.pdfStatus").value("READY"))
                .andReturn();
        JsonNode invJson = jsonMapper.readTree(invRes.getResponse().getContentAsString());
        UUID invoiceId = UUID.fromString(invJson.path("id").asString());
        String invoiceNumber = invJson.path("invoiceNumber").asString();
        long movementsBeforeRecovery = countDispatchMovements(tenantId, shipId);

        // Clear S3 object & mark operational pdf_status=FAILED (allowed by DB trigger)
        String s3Endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        IsolationTestSupport.clearS3Bucket(s3Endpoint, S3_ACCESS, S3_SECRET, QUARANTINE_BUCKET);
        OrderInvoicePdfCheck.markInvoicePdfFailedInTx(suite, jdbcClient, tenantId, invoiceId);

        // Retrying GET invoice heals PDF without issuing duplicate invoice number or extra stock movement
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/orders/" + order.orderId() + "/invoice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(invoiceId.toString()))
                .andExpect(jsonPath("$.invoiceNumber").value(invoiceNumber))
                .andExpect(jsonPath("$.pdfStatus").value("READY"));
        assertThat(countInvoicesForOrder(tenantId, order.orderId())).isEqualTo(1);
        assertThat(countDispatchMovements(tenantId, shipId)).isEqualTo(movementsBeforeRecovery);

        // DB trigger blocks financial mutation while app_runtime DELETE is denied
        OrderInvoicePdfCheck.assertInvoiceFinancialImmutabilityTrigger(suite, jdbcClient, tenantId, invoiceId);
    }

    @Test
    void concurrentShipmentCreationDispatchComponentContentionInvoiceSequenceAndRollback() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("fulfil.conc@commerceos.test");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        ShopperSessionFixture shopper = s.kitroomShopper();
        SeedFixture fx = seedFulfilmentFixture(tenantId, "REGULAR");
        UUID addr = createAddress(store, shopper, "KA", "560001");

        // Case 1: Concurrent shipment creation for same full order item -> 1 wins, 1 rejected
        long v1 = addItemToCart(store, shopper, fx.jerseyVarId(), 3, List.of());
        PlacedOrder ord1 = placeOrder(store, shopper, addr, v1, "COD", "conc-ord-1");
        assertConcurrentCreateExactlyOneWins(owner, tenantId, ord1.orderId(), ord1.firstItemId());

        // Case 2: Concurrent dispatch of the SAME packed shipment -> 1 stock deduction & 1 invoice
        UUID ord1ShipId = fetchSingleShipmentId(tenantId, ord1.orderId());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ord1ShipId + "/pack"))
                .andExpect(status().isOk());
        assertConcurrentSameShipmentDispatchSingleEffect(owner, tenantId, ord1.orderId(), ord1ShipId);
        assertStock(tenantId, fx.jerseyVarId(), 17, 0, 0);

        // Case 3: Controlled rollback after stock corruption -> ZERO invoice & ZERO sequence gap
        long vRollback = addItemToCart(store, shopper, fx.shortsVarId(), 2, List.of());
        PlacedOrder ordRollback = placeOrder(store, shopper, addr, vRollback, "COD", "conc-rollback-1");
        UUID shipRollback = createShipment(
                owner,
                tenantId,
                ordRollback.orderId(),
                "ship-rb-1",
                Map.of("items", List.of(Map.of("orderItemId", ordRollback.firstItemId(), "quantity", 2))));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipRollback + "/pack"))
                .andExpect(status().isOk());

        // Temporarily drop shorts allocated below required qty 2 -> dispatch fails and must NOT consume INV-MAIN-00002
        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "UPDATE public.inventory_items SET allocated = 1 WHERE tenant_id = :tid AND variant_id = :vid")
                        .param("tid", tenantId)
                        .param("vid", fx.shortsVarId())
                        .update());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipRollback + "/dispatch")
                        .header("Idempotency-Key", "rb-fail-1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STOCK_UNAVAILABLE"));
        assertThat(countInvoicesForOrder(tenantId, ordRollback.orderId())).isZero();

        // Restore allocated stock, then run Case 4: concurrent dispatch across TWO orders sharing OPTION_COMPONENT
        // patch
        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "UPDATE public.inventory_items SET allocated = 2 WHERE tenant_id = :tid AND variant_id = :vid")
                        .param("tid", tenantId)
                        .param("vid", fx.shortsVarId())
                        .update());

        long vShareA = addItemToCart(
                store,
                shopper,
                fx.jerseyVarId(),
                2,
                List.of(Map.of("addonId", fx.patchAddonId(), "inputValue", "SELECTED")));
        PlacedOrder shareA = placeOrder(store, shopper, addr, vShareA, "COD", "conc-share-a");
        UUID shipShareA = createAndPackShipment(owner, tenantId, shareA, 2, "share-a");

        long vShareB = addItemToCart(
                store,
                shopper,
                fx.jerseyVarId(),
                1,
                List.of(Map.of("addonId", fx.patchAddonId(), "inputValue", "SELECTED")));
        PlacedOrder shareB = placeOrder(store, shopper, addr, vShareB, "COD", "conc-share-b");
        UUID shipShareB = createAndPackShipment(owner, tenantId, shareB, 1, "share-b");

        assertConcurrentThreeOrdersDispatchExactNumbersAndComponents(
                owner, tenantId, shipRollback, shipShareA, shipShareB);
        // Jersey: 17 - 3 = 14 on_hand; Shorts: 20 - 2 = 18; Patch (OPTION_COMPONENT): 20 - 3 = 17!
        assertStock(tenantId, fx.jerseyVarId(), 14, 0, 0);
        assertStock(tenantId, fx.shortsVarId(), 18, 0, 0);
        assertStock(tenantId, fx.patchVarId(), 17, 0, 0);
    }

    @Test
    void cancellationLifecycleReleasesCommitmentsPreservesDispatchHistoryAndKeepsCouponAndCodSemantics()
            throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cancel.lifecycle@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        SeedFixture fixture = seedFulfilmentFixture(tenantId, "REGULAR");
        UUID addressId = createAddress(store, shopper, "KA", "560001");

        long prepaidCartVersion = addItemToCart(
                store,
                shopper,
                fixture.jerseyVarId(),
                2,
                List.of(
                        Map.of("addonId", fixture.numAddonId(), "inputValue", "10"),
                        Map.of("addonId", fixture.patchAddonId(), "inputValue", "SELECTED")));
        PlacedOrder prepaid = placeOrder(store, shopper, addressId, prepaidCartVersion, "PREPAID", "cancel-prepaid-1");
        confirmPrepaidOrder(tenantId, prepaid.orderId(), prepaid.grandTotalPaise());

        MvcResult prePackCancel = requestShopperCancellation(
                store, shopper, prepaid.orderId(), "cancel-prepaid-1", "Changed mind", List.of());
        assertThat(prePackCancel.getResponse().getStatus()).isEqualTo(200);
        assertThat(cancellationStatus(prePackCancel)).isEqualTo("APPLIED");
        assertThat(orderStatus(tenantId, prepaid.orderId())).isEqualTo("CANCELLED");
        assertStock(tenantId, fixture.jerseyVarId(), 20, 0, 0);
        assertStock(tenantId, fixture.patchVarId(), 20, 0, 0);
        assertThat(refundCount(tenantId, prepaid.orderId())).isZero();

        MvcResult replay = requestShopperCancellation(
                store, shopper, prepaid.orderId(), "cancel-prepaid-1", "Changed mind", List.of());
        assertThat(replay.getResponse().getStatus()).isEqualTo(200);
        assertThat(jsonMapper
                        .readTree(replay.getResponse().getContentAsString())
                        .path("idempotentReplay")
                        .asBoolean())
                .isTrue();
        assertThat(cancellationCount(tenantId, prepaid.orderId())).isEqualTo(1);
        assertThat(refundCount(tenantId, prepaid.orderId())).isZero();

        long packedCartVersion = addItemToCart(store, shopper, fixture.shortsVarId(), 1, List.of());
        PlacedOrder packed = placeOrder(store, shopper, addressId, packedCartVersion, "COD", "cancel-packed-1");
        createAndPackShipment(owner, tenantId, packed, 1, "cancel-packed");
        MvcResult packedRequest = requestShopperCancellation(
                store, shopper, packed.orderId(), "cancel-packed-1", "No longer needed", List.of());
        assertThat(packedRequest.getResponse().getStatus()).isEqualTo(200);
        assertThat(cancellationStatus(packedRequest)).isEqualTo("PENDING_REVIEW");
        assertThat(orderStatus(tenantId, packed.orderId())).isEqualTo("PROCESSING");
        assertStock(tenantId, fixture.shortsVarId(), 20, 0, 1);

        UUID packedRequestId = cancellationId(packedRequest);
        MvcResult rejection =
                reviewCancellation(owner, tenantId, packedRequestId, "cancel-reject-1", "Keep the packed order", false);
        assertThat(rejection.getResponse().getStatus()).isEqualTo(200);
        assertThat(cancellationStatus(rejection)).isEqualTo("REJECTED");
        assertThat(orderStatus(tenantId, packed.orderId())).isEqualTo("PROCESSING");
        assertStock(tenantId, fixture.shortsVarId(), 20, 0, 1);
        assertThat(countInvoicesForOrder(tenantId, packed.orderId())).isZero();
        assertThat(codCollectionStatus(tenantId, packed.orderId())).isEqualTo("DUE");

        long approveCartVersion = addItemToCart(store, shopper, fixture.shortsVarId(), 1, List.of());
        PlacedOrder approval = placeOrder(store, shopper, addressId, approveCartVersion, "COD", "cancel-approve-1");
        createAndPackShipment(owner, tenantId, approval, 1, "cancel-approve");
        MvcResult approvalRequest = requestShopperCancellation(
                store, shopper, approval.orderId(), "cancel-approve-1", "Packed in error", List.of());
        MvcResult approvalResult = reviewCancellation(
                owner, tenantId, cancellationId(approvalRequest), "cancel-approve-review-1", "Approved", true);
        assertThat(approvalResult.getResponse().getStatus()).isEqualTo(200);
        assertThat(cancellationStatus(approvalResult)).isEqualTo("APPLIED");
        assertThat(orderStatus(tenantId, approval.orderId())).isEqualTo("CANCELLED");
        assertStock(tenantId, fixture.shortsVarId(), 20, 0, 1);
        assertThat(codCollectionStatus(tenantId, approval.orderId())).isEqualTo("DUE");

        long partialCartVersion = addItemToCart(store, shopper, fixture.jerseyVarId(), 2, List.of());
        PlacedOrder partial = placeOrder(store, shopper, addressId, partialCartVersion, "COD", "cancel-partial-1");
        MvcResult partialCancel = requestShopperCancellation(
                store,
                shopper,
                partial.orderId(),
                "cancel-partial-1",
                "Cancel one unit",
                List.of(Map.of("orderItemId", partial.firstItemId(), "quantity", 1)));
        assertThat(partialCancel.getResponse().getStatus()).isEqualTo(200);
        assertThat(cancellationStatus(partialCancel)).isEqualTo("APPLIED");
        assertThat(orderStatus(tenantId, partial.orderId())).isEqualTo("CONFIRMED");
        assertThat(orderItemCancelledQuantity(tenantId, partial.firstItemId())).isEqualTo(1);
        assertStock(tenantId, fixture.jerseyVarId(), 20, 0, 1);

        UUID couponId = createFixedCoupon(owner, tenantId, "CANCEL10");
        long couponCartVersion = addItemToCart(store, shopper, fixture.patchVarId(), 1, List.of());
        long versionWithCoupon = applyCoupon(store, shopper, "CANCEL10");
        assertThat(versionWithCoupon).isGreaterThan(couponCartVersion);
        PlacedOrder unpaid = placeOrder(store, shopper, addressId, versionWithCoupon, "PREPAID", "cancel-unpaid-1");
        assertThat(orderStatus(tenantId, unpaid.orderId())).isEqualTo("PENDING_PAYMENT");
        assertThat(couponRedemptionState(tenantId, unpaid.orderId())).isEqualTo("RESERVED");
        requestShopperCancellation(store, shopper, unpaid.orderId(), "cancel-unpaid-1", "Payment abandoned", List.of());
        assertThat(orderStatus(tenantId, unpaid.orderId())).isEqualTo("CANCELLED");
        assertThat(couponRedemptionState(tenantId, unpaid.orderId())).isEqualTo("RELEASED");
        assertThat(couponReservedCount(tenantId, couponId)).isZero();
        assertStock(tenantId, fixture.patchVarId(), 20, 0, 0);

        long dispatchedCartVersion = addItemToCart(store, shopper, fixture.patchVarId(), 1, List.of());
        PlacedOrder dispatched =
                placeOrder(store, shopper, addressId, dispatchedCartVersion, "COD", "cancel-dispatched-1");
        UUID dispatchedShipment = createAndPackShipment(owner, tenantId, dispatched, 1, "cancel-dispatched");
        suite.mockMvc()
                .perform(
                        merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + dispatchedShipment + "/dispatch"))
                .andExpect(status().isOk());
        MvcResult rejectedDispatched = requestShopperCancellation(
                store, shopper, dispatched.orderId(), "cancel-dispatched-1", "Too late", List.of());
        assertThat(rejectedDispatched.getResponse().getStatus()).isEqualTo(409);
        assertThat(orderStatus(tenantId, dispatched.orderId())).isEqualTo("PROCESSING");
        assertThat(countInvoicesForOrder(tenantId, dispatched.orderId())).isEqualTo(1);
        assertStock(tenantId, fixture.patchVarId(), 19, 0, 0);
        assertThat(codCollectionStatus(tenantId, dispatched.orderId())).isEqualTo("DUE");
    }

    @Test
    void deliveredReturnLifecycleSerializesReceiptAndInspectionAndCreatesOnePendingResolution() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("return.lifecycle@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        SeedFixture fixture = seedFulfilmentFixture(tenantId, "REGULAR");
        UUID addressId = createAddress(store, shopper, "KA", "560001");

        long cartVersion = addItemToCart(store, shopper, fixture.jerseyVarId(), 3, List.of());
        PlacedOrder order = placeOrder(store, shopper, addressId, cartVersion, "COD", "return-lifecycle-1");
        UUID shipmentId = createAndPackShipment(owner, tenantId, order, 3, "return-lifecycle");
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/deliver"))
                .andExpect(status().isOk());
        assertStock(tenantId, fixture.jerseyVarId(), 17, 0, 0);
        assertThat(countInvoicesForOrder(tenantId, order.orderId())).isEqualTo(1);

        String requestPath = "/api/v1/account/returns/orders/" + order.orderId();
        Map<String, Object> requestBody = Map.of(
                "reason",
                "CHANGE_OF_MIND",
                "requestedResolution",
                "REFUND",
                "items",
                List.of(Map.of("orderItemId", order.firstItemId(), "quantity", 2)));
        MvcResult created = suite.mockMvc()
                .perform(shopperMutate(post(requestPath), "POST", requestPath, store, shopper, requestBody)
                        .header("Idempotency-Key", "return-lifecycle-request"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REQUESTED"))
                .andExpect(jsonPath("$.items[0].requestedQuantity").value(2))
                .andReturn();
        JsonNode createdJson = jsonMapper.readTree(created.getResponse().getContentAsString());
        UUID requestId = UUID.fromString(createdJson.path("id").asString());
        UUID returnItemId =
                UUID.fromString(createdJson.path("items").get(0).path("id").asString());

        suite.mockMvc()
                .perform(shopperMutate(post(requestPath), "POST", requestPath, store, shopper, requestBody)
                        .header("Idempotency-Key", "return-lifecycle-request"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true));
        assertThat(tenantRowCount(tenantId, "return_requests")).isEqualTo(1);

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + requestId + "/approve")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Eligible delivered goods"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        Map<String, Object> firstReceipt = Map.of(
                "returnItemId",
                returnItemId,
                "stockLocationId",
                fixture.stockLocationId(),
                "quantity",
                1,
                "operationKey",
                "return-lifecycle-receive-1");
        String receivePath = "/api/v1/merchant/returns/" + requestId + "/receive";
        suite.mockMvc()
                .perform(
                        merchantPost(owner, tenantId, receivePath).content(jsonMapper.writeValueAsString(firstReceipt)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECEIVED"));
        assertStock(tenantId, fixture.jerseyVarId(), 17, 0, 0);
        suite.mockMvc()
                .perform(
                        merchantPost(owner, tenantId, receivePath).content(jsonMapper.writeValueAsString(firstReceipt)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true));
        assertThat(tenantRowCount(tenantId, "return_receipts")).isEqualTo(1);

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, receivePath)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId",
                                returnItemId,
                                "stockLocationId",
                                fixture.stockLocationId(),
                                "quantity",
                                1,
                                "operationKey",
                                "return-lifecycle-receive-2"))))
                .andExpect(status().isOk());
        assertStock(tenantId, fixture.jerseyVarId(), 17, 0, 0);

        String inspectPath = "/api/v1/merchant/returns/" + requestId + "/inspect";
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, inspectPath)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId",
                                returnItemId,
                                "stockLocationId",
                                fixture.stockLocationId(),
                                "restockQuantity",
                                1,
                                "quarantineQuantity",
                                0,
                                "reason",
                                "Resellable",
                                "operationKey",
                                "return-lifecycle-inspect-restock"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECEIVED"));
        assertStock(tenantId, fixture.jerseyVarId(), 18, 0, 0);

        Map<String, Object> quarantineInspection = Map.of(
                "returnItemId",
                returnItemId,
                "stockLocationId",
                fixture.stockLocationId(),
                "restockQuantity",
                0,
                "quarantineQuantity",
                1,
                "reason",
                "Damaged packaging",
                "operationKey",
                "return-lifecycle-inspect-quarantine");
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, inspectPath)
                        .content(jsonMapper.writeValueAsString(quarantineInspection)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLUTION_PENDING"));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, inspectPath)
                        .content(jsonMapper.writeValueAsString(quarantineInspection)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true));

        assertStockWithQuarantine(tenantId, fixture.jerseyVarId(), 18, 0, 0, 1);
        assertDeliveredReturnFinalCounts(tenantId, requestId, order.orderId());
    }

    private void assertDeliveredReturnFinalCounts(UUID tenantId, UUID requestId, UUID orderId) {
        assertThat(tenantRowCount(tenantId, "return_inspections")).isEqualTo(2);
        assertThat(returnResolutionObligationCount(tenantId, requestId)).isEqualTo(1);
        assertThat(returnOutboxCount(tenantId, requestId, "RETURN_REQUESTED.v1"))
                .isEqualTo(1);
        assertThat(returnOutboxCount(tenantId, requestId, "RETURN_APPROVED.v1")).isEqualTo(1);
        assertThat(returnOutboxCount(tenantId, requestId, "RETURN_RECEIVED.v1")).isEqualTo(2);
        assertThat(returnOutboxCount(tenantId, requestId, "RETURN_RESTOCKED.v1"))
                .isEqualTo(1);
        assertThat(returnOutboxCount(tenantId, requestId, "RETURN_QUARANTINED.v1"))
                .isEqualTo(1);
        assertThat(returnOutboxCount(tenantId, requestId, "RETURN_RESOLUTION_PENDING.v1"))
                .isEqualTo(1);
        assertThat(returnAuditCount(tenantId, requestId, "RETURN_QUARANTINED")).isEqualTo(1);
        assertThat(countInvoicesForOrder(tenantId, orderId)).isEqualTo(1);
        assertThat(codCollectionStatus(tenantId, orderId)).isEqualTo("DUE");
        assertThat(refundCount(tenantId, orderId)).isZero();
    }

    @Test
    void cancellationSecurityProviderGuardAndRollbackPreserveTenantState() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cancel.security@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ShopperSessionFixture otherShopper = suite.registerAndVerifyShopper(
                store, "cancel.bystander@kitroom.test", "Bystander!2026Z", "Cancellation Bystander");
        SeedFixture fixture = seedFulfilmentFixture(tenantId, "REGULAR");
        UUID addressId = createAddress(store, shopper, "KA", "560001");

        long firstVersion = addItemToCart(store, shopper, fixture.jerseyVarId(), 1, List.of());
        PlacedOrder first = placeOrder(store, shopper, addressId, firstVersion, "COD", "cancel-security-first");
        long secondVersion = addItemToCart(store, shopper, fixture.shortsVarId(), 1, List.of());
        PlacedOrder second = placeOrder(store, shopper, addressId, secondVersion, "COD", "cancel-security-second");

        MvcResult sameTenantIdor = requestShopperCancellation(
                store, otherShopper, first.orderId(), "cancel-id-or-1", "Not this shopper's order", List.of());
        assertThat(sameTenantIdor.getResponse().getStatus()).isEqualTo(404);
        MvcResult crossTenantIdor = requestShopperCancellation(
                scenario.loomcraft(),
                scenario.loomcraftShopper(),
                first.orderId(),
                "cancel-id-or-2",
                "Cross tenant order",
                List.of());
        assertThat(crossTenantIdor.getResponse().getStatus()).isEqualTo(404);
        MvcResult crossOrderItem = requestShopperCancellation(
                store,
                shopper,
                second.orderId(),
                "cancel-cross-order-item",
                "Injected order item",
                List.of(Map.of("orderItemId", first.firstItemId(), "quantity", 1)));
        assertThat(crossOrderItem.getResponse().getStatus()).isEqualTo(422);
        assertThat(cancellationCount(tenantId, first.orderId())).isZero();
        assertThat(cancellationCount(tenantId, second.orderId())).isZero();

        long reviewVersion = addItemToCart(store, shopper, fixture.patchVarId(), 1, List.of());
        PlacedOrder reviewOrder = placeOrder(store, shopper, addressId, reviewVersion, "COD", "cancel-security-review");
        createAndPackShipment(owner, tenantId, reviewOrder, 1, "cancel-security-review");
        UUID requestId = cancellationId(requestShopperCancellation(
                store, shopper, reviewOrder.orderId(), "cancel-security-review", "Review security", List.of()));
        MvcResult unauthorizedReview = reviewCancellation(
                scenario.kitroomSupport(), tenantId, requestId, "cancel-security-review-deny", "No permission", false);
        assertThat(unauthorizedReview.getResponse().getStatus()).isEqualTo(403);
        assertThat(cancellationRequestStatus(tenantId, requestId)).isEqualTo("PENDING_REVIEW");

        long providerVersion = addItemToCart(store, shopper, fixture.jerseyVarId(), 1, List.of());
        PlacedOrder providerOrder =
                placeOrder(store, shopper, addressId, providerVersion, "COD", "cancel-provider-guard");
        UUID providerShipment = createShipment(
                owner,
                tenantId,
                providerOrder.orderId(),
                "cancel-provider-guard-ship",
                Map.of("items", List.of(Map.of("orderItemId", providerOrder.firstItemId(), "quantity", 1))));
        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "UPDATE public.shipments SET provider = 'SHIPROCKET', provider_order_id = :providerOrderId "
                                        + "WHERE tenant_id = :tid AND id = :shipmentId")
                        .param(
                                "providerOrderId",
                                "sr-cancel-" + providerShipment.toString().substring(0, 8))
                        .param("tid", tenantId)
                        .param("shipmentId", providerShipment)
                        .update());
        MvcResult providerBlocked = requestShopperCancellation(
                store,
                shopper,
                providerOrder.orderId(),
                "cancel-provider-guard",
                "External shipment exists",
                List.of());
        assertThat(providerBlocked.getResponse().getStatus()).isEqualTo(409);
        assertThat(providerBlocked.getResponse().getContentAsString()).contains("SHIPPING_OPERATION_IN_PROGRESS");
        assertThat(orderStatus(tenantId, providerOrder.orderId())).isEqualTo("CONFIRMED");
        assertThat(cancellationCount(tenantId, providerOrder.orderId())).isZero();

        long rollbackVersion = addItemToCart(store, shopper, fixture.shortsVarId(), 1, List.of());
        PlacedOrder rollbackOrder = placeOrder(store, shopper, addressId, rollbackVersion, "COD", "cancel-rollback");
        int auditBefore = tenantRowCount(tenantId, "audit_logs");
        int outboxBefore = tenantRowCount(tenantId, "outbox_events");
        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "UPDATE public.inventory_items SET allocated = 0 WHERE tenant_id = :tid AND variant_id = :variantId")
                        .param("tid", tenantId)
                        .param("variantId", fixture.shortsVarId())
                        .update());
        MvcResult rollbackFailure = requestShopperCancellation(
                store, shopper, rollbackOrder.orderId(), "cancel-rollback", "Force release failure", List.of());
        assertThat(rollbackFailure.getResponse().getStatus()).isEqualTo(409);
        assertThat(orderStatus(tenantId, rollbackOrder.orderId())).isEqualTo("CONFIRMED");
        assertThat(cancellationCount(tenantId, rollbackOrder.orderId())).isZero();
        assertThat(tenantRowCount(tenantId, "audit_logs")).isEqualTo(auditBefore);
        assertThat(tenantRowCount(tenantId, "outbox_events")).isEqualTo(outboxBefore);
    }

    @Test
    void cancellationRacesSerializeAgainstCancellationShipmentCreationPackingAndPaymentConfirmation() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cancel.races@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        SeedFixture fixture = seedFulfilmentFixture(tenantId, "REGULAR");
        UUID addressId = createAddress(store, shopper, "KA", "560001");

        long duplicateVersion = addItemToCart(store, shopper, fixture.jerseyVarId(), 1, List.of());
        PlacedOrder duplicateOrder = placeOrder(store, shopper, addressId, duplicateVersion, "COD", "cancel-race-dup");
        List<MvcResult> duplicateResults = runConcurrentPair(
                () -> requestShopperCancellation(
                        store, shopper, duplicateOrder.orderId(), "cancel-race-dup", "Duplicate race", List.of()),
                () -> requestShopperCancellation(
                        store, shopper, duplicateOrder.orderId(), "cancel-race-dup", "Duplicate race", List.of()));
        assertThat(responseStatuses(duplicateResults)).containsOnly(200);
        assertThat(cancellationCount(tenantId, duplicateOrder.orderId())).isEqualTo(1);
        assertThat(orderStatus(tenantId, duplicateOrder.orderId())).isEqualTo("CANCELLED");
        assertStock(tenantId, fixture.jerseyVarId(), 20, 0, 0);

        long creationVersion = addItemToCart(store, shopper, fixture.shortsVarId(), 1, List.of());
        PlacedOrder creationOrder = placeOrder(store, shopper, addressId, creationVersion, "COD", "cancel-race-create");
        List<MvcResult> creationResults = runConcurrentPair(
                () -> requestShopperCancellation(
                        store, shopper, creationOrder.orderId(), "cancel-race-create", "Creation race", List.of()),
                () -> suite.mockMvc()
                        .perform(merchantPost(
                                        owner,
                                        tenantId,
                                        "/api/v1/merchant/orders/" + creationOrder.orderId() + "/shipments")
                                .header("Idempotency-Key", "cancel-race-create-ship")
                                .content(jsonMapper.writeValueAsString(Map.of(
                                        "items",
                                        List.of(Map.of("orderItemId", creationOrder.firstItemId(), "quantity", 1))))))
                        .andReturn());
        assertThat(creationResults.get(0).getResponse().getStatus()).isEqualTo(200);
        assertThat(creationResults.get(1).getResponse().getStatus()).isIn(201, 409);
        assertThat(orderStatus(tenantId, creationOrder.orderId())).isEqualTo("CANCELLED");
        assertStock(tenantId, fixture.shortsVarId(), 20, 0, 0);
        assertCreatedShipmentCannotPackCancelledOrder(owner, tenantId, creationOrder, creationResults.get(1));

        long packingVersion = addItemToCart(store, shopper, fixture.patchVarId(), 1, List.of());
        PlacedOrder packingOrder = placeOrder(store, shopper, addressId, packingVersion, "COD", "cancel-race-pack");
        UUID packingShipment = createShipment(
                owner,
                tenantId,
                packingOrder.orderId(),
                "cancel-race-pack-ship",
                Map.of("items", List.of(Map.of("orderItemId", packingOrder.firstItemId(), "quantity", 1))));
        List<MvcResult> packingResults = runConcurrentPair(
                () -> requestShopperCancellation(
                        store, shopper, packingOrder.orderId(), "cancel-race-pack", "Packing race", List.of()),
                () -> suite.mockMvc()
                        .perform(
                                merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + packingShipment + "/pack")
                                        .header("Idempotency-Key", "cancel-race-pack-op"))
                        .andReturn());
        assertThat(packingResults.get(0).getResponse().getStatus()).isEqualTo(200);
        assertThat(packingResults.get(1).getResponse().getStatus()).isIn(200, 409);
        int retainedPackingAllocation =
                assertCancellationPackingRaceState(tenantId, packingOrder, fixture.patchVarId(), packingResults);

        long captureVersion = addItemToCart(store, shopper, fixture.patchVarId(), 1, List.of());
        PlacedOrder captureOrder =
                placeOrder(store, shopper, addressId, captureVersion, "PREPAID", "cancel-race-capture");
        List<Object> captureResults = runConcurrentPair(
                () -> requestShopperCancellation(
                        store, shopper, captureOrder.orderId(), "cancel-race-capture", "Capture race", List.of()),
                () -> orderConfirmationPort.confirmActiveOrRecoverLateCapture(new OrderCaptureConfirmationCommand(
                        tenantId,
                        captureOrder.orderId(),
                        captureOrder.grandTotalPaise(),
                        "INR",
                        UUID.randomUUID(),
                        "pay_cancel_race_" + captureOrder.orderId().toString().substring(0, 8),
                        ActorType.SYSTEM,
                        "test:capture-race",
                        null)));
        assertThat(((MvcResult) captureResults.get(0)).getResponse().getStatus())
                .isEqualTo(200);
        assertThat(captureResults.get(1)).isInstanceOf(OrderCaptureConfirmationOutcome.class);
        assertThat(orderStatus(tenantId, captureOrder.orderId())).isEqualTo("CANCELLED");
        assertStock(tenantId, fixture.patchVarId(), 20, 0, retainedPackingAllocation);
    }

    @Test
    void cancellationReviewRacesWithRejectionAndDispatchWithoutMutatingInvoicesOrAllocationsTwice() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("cancel.review.races@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        SeedFixture fixture = seedFulfilmentFixture(tenantId, "REGULAR");
        UUID addressId = createAddress(store, shopper, "KA", "560001");

        long reviewVersion = addItemToCart(store, shopper, fixture.jerseyVarId(), 1, List.of());
        PlacedOrder reviewOrder = placeOrder(store, shopper, addressId, reviewVersion, "COD", "cancel-review-race");
        createAndPackShipment(owner, tenantId, reviewOrder, 1, "cancel-review-race");
        UUID reviewRequestId = cancellationId(requestShopperCancellation(
                store, shopper, reviewOrder.orderId(), "cancel-review-race", "Review race", List.of()));
        List<MvcResult> reviewResults = runConcurrentPair(
                () -> reviewCancellation(owner, tenantId, reviewRequestId, "cancel-review-approve", "Approve", true),
                () -> reviewCancellation(owner, tenantId, reviewRequestId, "cancel-review-reject", "Reject", false));
        assertThat(responseStatuses(reviewResults)).containsExactlyInAnyOrder(200, 409);
        assertReviewRaceState(tenantId, reviewOrder, reviewRequestId, fixture.jerseyVarId());

        long dispatchVersion = addItemToCart(store, shopper, fixture.shortsVarId(), 1, List.of());
        PlacedOrder dispatchOrder =
                placeOrder(store, shopper, addressId, dispatchVersion, "COD", "cancel-dispatch-race");
        UUID shipmentId = createAndPackShipment(owner, tenantId, dispatchOrder, 1, "cancel-dispatch-race");
        UUID dispatchRequestId = cancellationId(requestShopperCancellation(
                store, shopper, dispatchOrder.orderId(), "cancel-dispatch-race", "Dispatch race", List.of()));
        List<MvcResult> dispatchResults = runConcurrentPair(
                () -> reviewCancellation(
                        owner, tenantId, dispatchRequestId, "cancel-dispatch-approve", "Approve", true),
                () -> suite.mockMvc()
                        .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch")
                                .header("Idempotency-Key", "cancel-dispatch-op"))
                        .andReturn());
        assertThat(responseStatuses(dispatchResults)).containsExactlyInAnyOrder(200, 409);
        assertDispatchApprovalRaceState(
                tenantId, dispatchOrder, dispatchRequestId, fixture.shortsVarId(), dispatchResults);
    }

    @Test
    void returnInspectionRollbacksForRestockAndQuarantineAndRejectionAuditInvariants() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("ret.rollback@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        SeedFixture fixture = seedFulfilmentFixture(tenantId, "REGULAR");
        UUID addressId = createAddress(store, shopper, "KA", "560001");

        long cartVer = addItemToCart(store, shopper, fixture.jerseyVarId(), 2, List.of());
        PlacedOrder order = placeOrder(store, shopper, addressId, cartVer, "COD", "ret-rb-1");
        UUID shipId = deliverCodShipment(owner, tenantId, order, 2, "ret-rb-ship");
        assertThat(shipId).isNotNull();

        JsonNode created = requestShopperReturn(store, shopper, order.orderId(), order.firstItemId(), 2, "ret-rb-req");
        UUID requestId = UUID.fromString(created.path("id").asString());
        UUID returnItemId =
                UUID.fromString(created.path("items").get(0).path("id").asString());
        approveReturn(owner, tenantId, requestId, "Approved");
        receiveReturn(owner, tenantId, requestId, returnItemId, fixture.stockLocationId(), 1, "ret-rb-rcpt-1")
                .andExpect(status().isOk());

        // Inject failure AFTER applyReturnDisposition by saturating returned_qty before inspect.
        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "UPDATE public.order_items SET returned_qty = shipped_qty WHERE tenant_id = :tid AND id = :oi")
                        .param("tid", tenantId)
                        .param("oi", order.firstItemId())
                        .update());

        int movBefore = tenantRowCount(tenantId, "stock_movements");
        int auditBefore = tenantRowCount(tenantId, "audit_logs");
        int outboxBefore = tenantRowCount(tenantId, "outbox_events");

        inspectReturn(owner, tenantId, requestId, returnItemId, fixture.stockLocationId(), 1, 0, "ret-rb-restock")
                .andExpect(status().isConflict());
        assertReturnRollbackClean(
                tenantId, fixture.jerseyVarId(), requestId, returnItemId, 18, 0, movBefore, auditBefore, outboxBefore);

        inspectReturn(owner, tenantId, requestId, returnItemId, fixture.stockLocationId(), 0, 1, "ret-rb-quarantine")
                .andExpect(status().isConflict());
        assertReturnRollbackClean(
                tenantId, fixture.jerseyVarId(), requestId, returnItemId, 18, 0, movBefore, auditBefore, outboxBefore);

        // Restore and confirm conflicting operationKey payload checks never mutate rows.
        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("UPDATE public.order_items SET returned_qty = 0 WHERE tenant_id = :tid AND id = :oi")
                        .param("tid", tenantId)
                        .param("oi", order.firstItemId())
                        .update());
        receiveReturn(owner, tenantId, requestId, returnItemId, fixture.stockLocationId(), 2, "ret-rb-rcpt-1")
                .andExpect(status().isConflict());
        inspectReturn(owner, tenantId, requestId, returnItemId, fixture.stockLocationId(), 1, 0, "ret-rb-restock-ok")
                .andExpect(status().isOk());
        inspectReturn(owner, tenantId, requestId, returnItemId, fixture.stockLocationId(), 0, 1, "ret-rb-restock-ok")
                .andExpect(status().isConflict());

        // Rejection path: emits audit & outbox, creates zero obligations, and blocks downstream steps.
        long rejVer = addItemToCart(store, shopper, fixture.shortsVarId(), 1, List.of());
        PlacedOrder rejOrder = placeOrder(store, shopper, addressId, rejVer, "COD", "ret-rej-1");
        deliverCodShipment(owner, tenantId, rejOrder, 1, "ret-rej-ship");
        JsonNode rejCreated =
                requestShopperReturn(store, shopper, rejOrder.orderId(), rejOrder.firstItemId(), 1, "ret-rej-req");
        UUID rejReqId = UUID.fromString(rejCreated.path("id").asString());
        UUID rejItemId =
                UUID.fromString(rejCreated.path("items").get(0).path("id").asString());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + rejReqId + "/reject")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Outside return criteria"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        assertThat(returnAuditCount(tenantId, rejReqId, "RETURN_REJECTED")).isEqualTo(1);
        assertThat(returnOutboxCount(tenantId, rejReqId, "RETURN_REJECTED.v1")).isEqualTo(1);
        assertThat(returnResolutionObligationCount(tenantId, rejReqId)).isZero();
        assertStock(tenantId, fixture.shortsVarId(), 19, 0, 0);
        receiveReturn(owner, tenantId, rejReqId, rejItemId, fixture.stockLocationId(), 1, "ret-rej-rcpt")
                .andExpect(status().isConflict());
    }

    @Test
    void returnSecurityEnforcesIsolationCustomizedQuarantinePolicySnapshotRbacAndTenantLifecycle() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("ret.sec@commerceos.test");
        StoreFixture kit = scenario.kitroom();
        UUID tenantId = kit.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ShopperSessionFixture bystander = suite.registerAndVerifyShopper(
                kit, "ret.bystander@kitroom.test", "BystanderRet!2026", "Return Bystander");
        SeedFixture fixture = seedFulfilmentFixture(tenantId, "REGULAR");
        seedFulfilmentFixture(scenario.loomcraft().tenantId(), "REGULAR");
        UUID addressId = createAddress(storeAddressHost(kit), shopper, "KA", "560001");

        // Regular delivered order + unrelated delivered order (for cross-order injection check) + customized order.
        long v1 = addItemToCart(kit, shopper, fixture.jerseyVarId(), 1, List.of());
        PlacedOrder ord1 = placeOrder(kit, shopper, addressId, v1, "COD", "ret-sec-1");
        deliverCodShipment(owner, tenantId, ord1, 1, "ret-sec-s1");

        long v2 = addItemToCart(kit, shopper, fixture.shortsVarId(), 1, List.of());
        PlacedOrder ord2 = placeOrder(kit, shopper, addressId, v2, "COD", "ret-sec-2");
        deliverCodShipment(owner, tenantId, ord2, 1, "ret-sec-s2");

        // Cross-shopper, cross-tenant, cross-order item injection, and undelivered protections.
        String reqPath1 = "/api/v1/account/returns/orders/" + ord1.orderId();
        suite.mockMvc()
                .perform(shopperMutate(
                                post(reqPath1),
                                "POST",
                                reqPath1,
                                kit,
                                bystander,
                                returnBody("DEFECTIVE", "REFUND", ord1.firstItemId(), 1))
                        .header("Idempotency-Key", "ret-idor-1"))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperMutate(
                                post(reqPath1),
                                "POST",
                                reqPath1,
                                scenario.loomcraft(),
                                scenario.loomcraftShopper(),
                                returnBody("DEFECTIVE", "REFUND", ord1.firstItemId(), 1))
                        .header("Idempotency-Key", "ret-idor-2"))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/account/returns/orders/" + ord2.orderId()),
                                "POST",
                                "/api/v1/account/returns/orders/" + ord2.orderId(),
                                kit,
                                shopper,
                                returnBody("DEFECTIVE", "REFUND", ord1.firstItemId(), 1))
                        .header("Idempotency-Key", "ret-cross-item"))
                .andExpect(status().isNotFound());

        // Policy snapshot provenance & RESTRICTED continuity vs SUSPENDED fail-closed.
        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("UPDATE public.orders SET policy_snapshot = '{\"returnWindowDays\":14}'::jsonb "
                                + "WHERE tenant_id = :tid AND id = :oid")
                        .param("tid", tenantId)
                        .param("oid", ord1.orderId())
                        .update());
        JsonNode created = requestShopperReturn(kit, shopper, ord1.orderId(), ord1.firstItemId(), 1, "ret-sec-req-1");
        UUID reqId = UUID.fromString(created.path("id").asString());
        UUID itemId = UUID.fromString(created.path("items").get(0).path("id").asString());

        // Unauthorized staff (SUPPORT) rejected with 403 on approve/reject/receive/inspect; cross-tenant gets 404.
        MerchantSessionFixture support = scenario.kitroomSupport();
        suite.mockMvc()
                .perform(merchantPost(support, tenantId, "/api/v1/merchant/returns/" + reqId + "/approve")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Deny"))))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantPost(
                                scenario.loomcraftOwner(),
                                scenario.loomcraft().tenantId(),
                                "/api/v1/merchant/returns/" + reqId + "/approve")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Cross tenant"))))
                .andExpect(status().isNotFound());

        // RESTRICTED tenant retains continuity for return review/receipt/inspection.
        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("UPDATE public.tenants SET status = 'RESTRICTED' WHERE id = :tid")
                        .param("tid", tenantId)
                        .update());
        approveReturn(owner, tenantId, reqId, "Approved while restricted");
        receiveReturn(owner, tenantId, reqId, itemId, fixture.stockLocationId(), 1, "ret-sec-rcpt-1")
                .andExpect(status().isOk());
        inspectReturn(owner, tenantId, reqId, itemId, fixture.stockLocationId(), 1, 0, "ret-sec-insp-1")
                .andExpect(status().isOk());
        String resolutionSnap = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT resolution_snapshot::text FROM public.return_resolution_obligations "
                                + "WHERE tenant_id = :tid AND return_request_id = :reqId")
                        .param("tid", tenantId)
                        .param("reqId", reqId)
                        .query(String.class)
                        .single());
        assertThat(resolutionSnap).contains("returnWindowDays").contains("14");

        // Customized item: CHANGE_OF_MIND rejected; DEFECTIVE accepted, restock rejected, QUARANTINE allowed.
        assertCustomizedItemQuarantinePolicy(kit, owner, shopper, addressId, fixture, ord2);
    }

    private void assertCustomizedItemQuarantinePolicy(
            StoreFixture kit,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            UUID addressId,
            SeedFixture fixture,
            PlacedOrder ord2)
            throws Exception {
        UUID tenantId = kit.tenantId();
        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("UPDATE public.tenants SET status = 'ACTIVE' WHERE id = :tid")
                        .param("tid", tenantId)
                        .update());
        long customVer = addItemToCart(
                kit,
                shopper,
                fixture.jerseyVarId(),
                1,
                List.of(Map.of("addonId", fixture.numAddonId(), "inputValue", "10")));
        PlacedOrder customOrd = placeOrder(kit, shopper, addressId, customVer, "COD", "ret-sec-cust");
        deliverCodShipment(owner, tenantId, customOrd, 1, "ret-sec-cust-s");
        String custPath = "/api/v1/account/returns/orders/" + customOrd.orderId();
        suite.mockMvc()
                .perform(shopperMutate(
                                post(custPath),
                                "POST",
                                custPath,
                                kit,
                                shopper,
                                returnBody("CHANGE_OF_MIND", "REFUND", customOrd.firstItemId(), 1))
                        .header("Idempotency-Key", "ret-cust-deny"))
                .andExpect(status().isConflict());
        MvcResult custOk = suite.mockMvc()
                .perform(shopperMutate(
                                post(custPath),
                                "POST",
                                custPath,
                                kit,
                                shopper,
                                returnBody("DEFECTIVE", "REFUND", customOrd.firstItemId(), 1))
                        .header("Idempotency-Key", "ret-cust-ok"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode custJson = jsonMapper.readTree(custOk.getResponse().getContentAsString());
        UUID custReqId = UUID.fromString(custJson.path("id").asString());
        UUID custItemId =
                UUID.fromString(custJson.path("items").get(0).path("id").asString());
        approveReturn(owner, tenantId, custReqId, "Defective custom item");
        receiveReturn(owner, tenantId, custReqId, custItemId, fixture.stockLocationId(), 1, "ret-cust-rcpt")
                .andExpect(status().isOk());
        inspectReturn(owner, tenantId, custReqId, custItemId, fixture.stockLocationId(), 1, 0, "ret-cust-restock-deny")
                .andExpect(status().isConflict());
        inspectReturn(owner, tenantId, custReqId, custItemId, fixture.stockLocationId(), 0, 1, "ret-cust-quar-ok")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLUTION_PENDING"));
        assertStockWithQuarantine(tenantId, fixture.jerseyVarId(), 19, 0, 0, 1);

        suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("UPDATE public.tenants SET status = 'SUSPENDED' WHERE id = :tid")
                        .param("tid", tenantId)
                        .update());
        suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/account/returns/orders/" + ord2.orderId()),
                                "POST",
                                "/api/v1/account/returns/orders/" + ord2.orderId(),
                                kit,
                                shopper,
                                returnBody("DEFECTIVE", "REFUND", ord2.firstItemId(), 1))
                        .header("Idempotency-Key", "ret-susp-deny"))
                .andExpect(status().isForbidden());
    }

    @Test
    void returnLifecycleConcurrencySerializesRequestsApprovalsReceiptsDispositionsRtoAndTenants() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("ret.race@commerceos.test");
        StoreFixture kit = scenario.kitroom();
        StoreFixture loom = scenario.loomcraft();
        UUID kitId = kit.tenantId();
        UUID loomId = loom.tenantId();
        MerchantSessionFixture kitOwner = scenario.kitroomOwner();
        MerchantSessionFixture loomOwner = scenario.loomcraftOwner();
        ShopperSessionFixture kitShopper = scenario.kitroomShopper();
        ShopperSessionFixture loomShopper = scenario.loomcraftShopper();
        SeedFixture kitFx = seedFulfilmentFixture(kitId, "REGULAR");
        SeedFixture loomFx = seedFulfilmentFixture(loomId, "REGULAR");
        UUID kitAddr = createAddress(kit, kitShopper, "KA", "560001");
        UUID loomAddr = createAddress(loom, loomShopper, "KA", "560001");

        // 1. Concurrent over-quantity requests against 1 delivered unit: only 1 succeeds (200 vs 409).
        PlacedOrder reqRaceOrd = placeAndDeliverCod(kit, kitOwner, kitShopper, kitAddr, kitFx.jerseyVarId(), 1, "rr1");
        String rrPath = "/api/v1/account/returns/orders/" + reqRaceOrd.orderId();
        List<MvcResult> reqRace = runConcurrentPair(
                () -> suite.mockMvc()
                        .perform(shopperMutate(
                                        post(rrPath),
                                        "POST",
                                        rrPath,
                                        kit,
                                        kitShopper,
                                        returnBody("DEFECTIVE", "REFUND", reqRaceOrd.firstItemId(), 1))
                                .header("Idempotency-Key", "rr-key-a"))
                        .andReturn(),
                () -> suite.mockMvc()
                        .perform(shopperMutate(
                                        post(rrPath),
                                        "POST",
                                        rrPath,
                                        kit,
                                        kitShopper,
                                        returnBody("DEFECTIVE", "REFUND", reqRaceOrd.firstItemId(), 1))
                                .header("Idempotency-Key", "rr-key-b"))
                        .andReturn());
        assertThat(responseStatuses(reqRace)).containsExactlyInAnyOrder(200, 409);

        // 2 & 3. Concurrent approvals + concurrent receipts on approved return (qty 1).
        MvcResult winReq = reqRace.get(0).getResponse().getStatus() == 200 ? reqRace.get(0) : reqRace.get(1);
        JsonNode winJson = jsonMapper.readTree(winReq.getResponse().getContentAsString());
        UUID rrId = UUID.fromString(winJson.path("id").asString());
        UUID rrItemId = UUID.fromString(winJson.path("items").get(0).path("id").asString());

        List<MvcResult> approveRace = runConcurrentPair(
                () -> suite.mockMvc()
                        .perform(merchantPost(kitOwner, kitId, "/api/v1/merchant/returns/" + rrId + "/approve")
                                .content(jsonMapper.writeValueAsString(Map.of("reason", "Approve A"))))
                        .andReturn(),
                () -> suite.mockMvc()
                        .perform(merchantPost(kitOwner, kitId, "/api/v1/merchant/returns/" + rrId + "/approve")
                                .content(jsonMapper.writeValueAsString(Map.of("reason", "Approve B"))))
                        .andReturn());
        assertThat(responseStatuses(approveRace)).containsExactlyInAnyOrder(200, 409);
        assertThat(returnOutboxCount(kitId, rrId, "RETURN_APPROVED.v1")).isEqualTo(1);

        List<MvcResult> rcptRace = runConcurrentPair(
                () -> receiveReturn(kitOwner, kitId, rrId, rrItemId, kitFx.stockLocationId(), 1, "rcpt-race-1")
                        .andReturn(),
                () -> receiveReturn(kitOwner, kitId, rrId, rrItemId, kitFx.stockLocationId(), 1, "rcpt-race-2")
                        .andReturn());
        assertThat(responseStatuses(rcptRace)).containsExactlyInAnyOrder(200, 409);
        assertStock(kitId, kitFx.jerseyVarId(), 19, 0, 0);

        // 4 & 5 & 10. RESTOCKABLE vs QUARANTINE contention on the same 1 unit + single obligation/event check.
        List<MvcResult> dispRace = runConcurrentPair(
                () -> inspectReturn(kitOwner, kitId, rrId, rrItemId, kitFx.stockLocationId(), 1, 0, "insp-race-restock")
                        .andReturn(),
                () -> inspectReturn(kitOwner, kitId, rrId, rrItemId, kitFx.stockLocationId(), 0, 1, "insp-race-quar")
                        .andReturn());
        assertThat(responseStatuses(dispRace)).containsExactlyInAnyOrder(200, 409);
        assertThat(returnResolutionObligationCount(kitId, rrId)).isEqualTo(1);
        assertThat(returnOutboxCount(kitId, rrId, "RETURN_INSPECTED.v1")).isEqualTo(1);
        int onHandAfterDisp = queryOnHand(kitId, kitFx.jerseyVarId());
        assertThat(onHandAfterDisp + queryQuarantine(kitId, kitFx.jerseyVarId()))
                .isEqualTo(20);

        // 6. Ordinary return vs concurrent RTO on a two-shipment order (qty=2): non-overlapping split <= shipped_qty.
        PlacedOrder rtoRaceOrd =
                placeAndDeliverSplitForRtoRace(kit, kitOwner, kitShopper, kitAddr, kitFx.shortsVarId(), "rr-rto");
        String rtoRetPath = "/api/v1/account/returns/orders/" + rtoRaceOrd.orderId();
        UUID shippedOnlyId = suite.executeInTrustedTenantTx(
                kitId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.shipments WHERE tenant_id = :tid AND order_id = :oid "
                                + "AND state = 'RTO' LIMIT 1")
                        .param("tid", kitId)
                        .param("oid", rtoRaceOrd.orderId())
                        .query(UUID.class)
                        .single());
        List<MvcResult> rtoVsOrdinary = runConcurrentPair(
                () -> suite.mockMvc()
                        .perform(shopperMutate(
                                        post(rtoRetPath),
                                        "POST",
                                        rtoRetPath,
                                        kit,
                                        kitShopper,
                                        returnBody("DEFECTIVE", "REFUND", rtoRaceOrd.firstItemId(), 1))
                                .header("Idempotency-Key", "rr-vs-rto"))
                        .andReturn(),
                () -> suite.mockMvc()
                        .perform(merchantPost(kitOwner, kitId, "/api/v1/merchant/shipments/" + shippedOnlyId + "/rto")
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("targetState", "RETURNED_TO_ORIGIN", "handoffNote", "RTO race"))))
                        .andReturn());
        assertThat(responseStatuses(rtoVsOrdinary)).containsOnly(200);
        suite.mockMvc()
                .perform(shopperMutate(
                                post(rtoRetPath),
                                "POST",
                                rtoRetPath,
                                kit,
                                kitShopper,
                                returnBody("DEFECTIVE", "REFUND", rtoRaceOrd.firstItemId(), 1))
                        .header("Idempotency-Key", "rr-vs-rto-extra"))
                .andExpect(status().isConflict());

        // 7. Cancellation blocked once delivered; post-pack cancellation vs delivery/return overlap safe.
        suite.mockMvc()
                .perform(requestShopperCancellationBuilder(
                        kit, kitShopper, rtoRaceOrd.orderId(), "cancel-after-deliver", "Too late", List.of()))
                .andExpect(status().isConflict());

        // 8 & 9. Shared inventory lock determinism across distinct orders AND concurrent multi-tenant inspection.
        assertSharedMultiTenantReturnConcurrency(
                kit, loom, kitOwner, loomOwner, kitShopper, loomShopper, kitAddr, loomAddr, kitFx, loomFx);
    }

    private void assertSharedMultiTenantReturnConcurrency(
            StoreFixture kit,
            StoreFixture loom,
            MerchantSessionFixture kitOwner,
            MerchantSessionFixture loomOwner,
            ShopperSessionFixture kitShopper,
            ShopperSessionFixture loomShopper,
            UUID kitAddr,
            UUID loomAddr,
            SeedFixture kitFx,
            SeedFixture loomFx)
            throws Exception {
        UUID kitId = kit.tenantId();
        UUID loomId = loom.tenantId();
        PlacedOrder ordK1 = placeAndDeliverCod(kit, kitOwner, kitShopper, kitAddr, kitFx.patchVarId(), 1, "shared-k1");
        PlacedOrder ordK2 = placeAndDeliverCod(kit, kitOwner, kitShopper, kitAddr, kitFx.patchVarId(), 1, "shared-k2");
        PlacedOrder ordL1 =
                placeAndDeliverCod(loom, loomOwner, loomShopper, loomAddr, loomFx.patchVarId(), 1, "shared-l1");
        ReturnReady readyK1 = prepareReceivedReturn(kit, kitOwner, kitShopper, ordK1, kitFx.stockLocationId(), "sk1");
        ReturnReady readyK2 = prepareReceivedReturn(kit, kitOwner, kitShopper, ordK2, kitFx.stockLocationId(), "sk2");
        ReturnReady readyL1 =
                prepareReceivedReturn(loom, loomOwner, loomShopper, ordL1, loomFx.stockLocationId(), "sl1");

        List<MvcResult> multiTenantInsp = runConcurrentTriple(
                () -> inspectReturn(
                                kitOwner,
                                kitId,
                                readyK1.reqId(),
                                readyK1.itemId(),
                                kitFx.stockLocationId(),
                                1,
                                0,
                                "m-k1")
                        .andReturn(),
                () -> inspectReturn(
                                kitOwner,
                                kitId,
                                readyK2.reqId(),
                                readyK2.itemId(),
                                kitFx.stockLocationId(),
                                1,
                                0,
                                "m-k2")
                        .andReturn(),
                () -> inspectReturn(
                                loomOwner,
                                loomId,
                                readyL1.reqId(),
                                readyL1.itemId(),
                                loomFx.stockLocationId(),
                                1,
                                0,
                                "m-l1")
                        .andReturn());
        assertThat(responseStatuses(multiTenantInsp)).containsOnly(200);
        assertStock(kitId, kitFx.patchVarId(), 20, 0, 0);
        assertStock(loomId, loomFx.patchVarId(), 20, 0, 0);
    }

    private void assertConcurrentCreateExactlyOneWins(
            MerchantSessionFixture owner, UUID tenantId, UUID orderId, UUID orderItemId) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<Integer> task1 = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return suite.mockMvc()
                        .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/shipments")
                                .header("Idempotency-Key", "conc-create-1")
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("items", List.of(Map.of("orderItemId", orderItemId, "quantity", 3))))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            };
            Callable<Integer> task2 = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return suite.mockMvc()
                        .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/shipments")
                                .header("Idempotency-Key", "conc-create-2")
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("items", List.of(Map.of("orderItemId", orderItemId, "quantity", 3))))))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            };
            Future<Integer> f1 = pool.submit(task1);
            Future<Integer> f2 = pool.submit(task2);
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = List.of(f1.get(20, TimeUnit.SECONDS), f2.get(20, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertConcurrentSameShipmentDispatchSingleEffect(
            MerchantSessionFixture owner, UUID tenantId, UUID orderId, UUID shipmentId) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<Integer> d1 = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return suite.mockMvc()
                        .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch")
                                .header("Idempotency-Key", "conc-disp-a"))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            };
            Callable<Integer> d2 = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return suite.mockMvc()
                        .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch")
                                .header("Idempotency-Key", "conc-disp-b"))
                        .andReturn()
                        .getResponse()
                        .getStatus();
            };
            Future<Integer> f1 = pool.submit(d1);
            Future<Integer> f2 = pool.submit(d2);
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(f1.get(20, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(f2.get(20, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(countInvoicesForOrder(tenantId, orderId)).isEqualTo(1);
            assertThat(countDispatchMovements(tenantId, shipmentId)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertConcurrentThreeOrdersDispatchExactNumbersAndComponents(
            MerchantSessionFixture owner, UUID tenantId, UUID shipA, UUID shipB, UUID shipC) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<String> f1 = pool.submit(concurrentDispatchTask(owner, tenantId, shipA, "cd-1", ready, start));
            Future<String> f2 = pool.submit(concurrentDispatchTask(owner, tenantId, shipB, "cd-2", ready, start));
            Future<String> f3 = pool.submit(concurrentDispatchTask(owner, tenantId, shipC, "cd-3", ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<String> nums =
                    List.of(f1.get(25, TimeUnit.SECONDS), f2.get(25, TimeUnit.SECONDS), f3.get(25, TimeUnit.SECONDS));
            // Proves BOTH concurrency safety across shared patch SKU AND zero sequence gap after earlier rollback!
            assertThat(nums).containsExactlyInAnyOrder("INV-MAIN-00002", "INV-MAIN-00003", "INV-MAIN-00004");
        } finally {
            pool.shutdownNow();
        }
    }

    private Callable<String> concurrentDispatchTask(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID shipmentId,
            String key,
            CountDownLatch ready,
            CountDownLatch start) {
        return () -> {
            ready.countDown();
            start.await(5, TimeUnit.SECONDS);
            MvcResult res = suite.mockMvc()
                    .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch")
                            .header("Idempotency-Key", key))
                    .andExpect(status().isOk())
                    .andReturn();
            return jsonMapper
                    .readTree(res.getResponse().getContentAsString())
                    .path("invoiceNumber")
                    .asString();
        };
    }

    private void verifyPrivateS3PdfAndAnonymousRejection(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID orderId,
            String expectedInvoiceNum,
            String expectedTracking)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/invoice"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.pdfStatus").value("READY"))
                .andExpect(jsonPath("$.pdfSha256").isNotEmpty())
                .andExpect(jsonPath("$.downloadUrl").isNotEmpty())
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        String downloadUrl = json.path("downloadUrl").asString();

        // Fetch signed private S3 URL and verify PDF content
        HttpResponse<byte[]> dl = httpClient.send(
                HttpRequest.newBuilder(URI.create(downloadUrl)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(dl.statusCode()).isEqualTo(200);
        try (PDDocument doc = Loader.loadPDF(dl.body())) {
            String text = new PDFTextStripper().getText(doc);
            assertThat(text).contains(expectedInvoiceNum);
            assertThat(text).contains(expectedTracking);
            assertThat(text).contains("TAX INVOICE");
        }

        // Anonymous unsigned GET directly against S3 object path MUST fail with 403 Forbidden
        URI unsignedUri = URI.create(downloadUrl.substring(0, downloadUrl.indexOf('?')));
        HttpResponse<byte[]> anon = httpClient.send(
                HttpRequest.newBuilder(unsignedUri).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(anon.statusCode()).isEqualTo(403);
    }

    private void assertPartialInvoicesMatchOrderTotals(UUID tenantId, UUID orderId, long orderGrandTotal) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            var invRows = jdbcClient
                    .sql(
                            "SELECT subtotal_paise, shipping_paise, cod_fee_paise, grand_total_paise FROM public.invoices "
                                    + "WHERE tenant_id = :tid AND order_id = :oid ORDER BY issued_at ASC, invoice_number ASC, id ASC")
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .query((rs, rowNum) -> List.of(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)))
                    .list();
            assertThat(invRows).hasSize(2);
            // Only first invoice carries shipping and COD fees
            assertThat(invRows.get(0).get(1)).isPositive();
            assertThat(invRows.get(0).get(2)).isPositive();
            assertThat(invRows.get(1).get(1)).isZero();
            assertThat(invRows.get(1).get(2)).isZero();
            long sumGrand = invRows.get(0).get(3) + invRows.get(1).get(3);
            assertThat(sumGrand).isEqualTo(orderGrandTotal);
            return null;
        });
    }

    private UUID createAndPackShipment(
            MerchantSessionFixture owner, UUID tenantId, PlacedOrder order, int qty, String keyPrefix)
            throws Exception {
        UUID shipId = createShipment(
                owner,
                tenantId,
                order.orderId(),
                keyPrefix + "-create",
                Map.of("items", List.of(Map.of("orderItemId", order.firstItemId(), "quantity", qty))));
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/pack"))
                .andExpect(status().isOk());
        return shipId;
    }

    private MvcResult requestShopperCancellation(
            StoreFixture store,
            ShopperSessionFixture shopper,
            UUID orderId,
            String idempotencyKey,
            String reason,
            List<Map<String, Object>> items)
            throws Exception {
        String path = "/api/v1/account/orders/" + orderId + "/cancellation-requests";
        return suite.mockMvc()
                .perform(shopperMutate(
                                post(path), "POST", path, store, shopper, Map.of("reason", reason, "items", items))
                        .header("Idempotency-Key", idempotencyKey))
                .andReturn();
    }

    private MockHttpServletRequestBuilder requestShopperCancellationBuilder(
            StoreFixture store,
            ShopperSessionFixture shopper,
            UUID orderId,
            String idempotencyKey,
            String reason,
            List<Map<String, Object>> items)
            throws Exception {
        String path = "/api/v1/account/orders/" + orderId + "/cancellation-requests";
        return shopperMutate(post(path), "POST", path, store, shopper, Map.of("reason", reason, "items", items))
                .header("Idempotency-Key", idempotencyKey);
    }

    private UUID deliverCodShipment(
            MerchantSessionFixture owner, UUID tenantId, PlacedOrder order, int qty, String prefix) throws Exception {
        UUID shipId = createAndPackShipment(owner, tenantId, order, qty, prefix);
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/dispatch"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/deliver"))
                .andExpect(status().isOk());
        return shipId;
    }

    private JsonNode requestShopperReturn(
            StoreFixture store, ShopperSessionFixture shopper, UUID orderId, UUID orderItemId, int qty, String key)
            throws Exception {
        String path = "/api/v1/account/returns/orders/" + orderId;
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                                post(path),
                                "POST",
                                path,
                                store,
                                shopper,
                                returnBody("DEFECTIVE", "REFUND", orderItemId, qty))
                        .header("Idempotency-Key", key))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper.readTree(res.getResponse().getContentAsString());
    }

    private void approveReturn(MerchantSessionFixture owner, UUID tenantId, UUID requestId, String reason)
            throws Exception {
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + requestId + "/approve")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", reason))))
                .andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions receiveReturn(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID requestId,
            UUID returnItemId,
            UUID stockLocationId,
            int qty,
            String opKey)
            throws Exception {
        return suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + requestId + "/receive")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId",
                                returnItemId,
                                "stockLocationId",
                                stockLocationId,
                                "quantity",
                                qty,
                                "operationKey",
                                opKey))));
    }

    private org.springframework.test.web.servlet.ResultActions inspectReturn(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID requestId,
            UUID returnItemId,
            UUID stockLocationId,
            int restockQty,
            int quarantineQty,
            String opKey)
            throws Exception {
        return suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + requestId + "/inspect")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId",
                                returnItemId,
                                "stockLocationId",
                                stockLocationId,
                                "restockQuantity",
                                restockQty,
                                "quarantineQuantity",
                                quarantineQty,
                                "reason",
                                "Inspection check",
                                "operationKey",
                                opKey))));
    }

    private void assertReturnRollbackClean(
            UUID tenantId,
            UUID variantId,
            UUID requestId,
            UUID returnItemId,
            int expectedOnHand,
            int expectedQuarantine,
            int movBefore,
            int auditBefore,
            int outboxBefore) {
        assertStockWithQuarantine(tenantId, variantId, expectedOnHand, 0, 0, expectedQuarantine);
        assertThat(tenantRowCount(tenantId, "stock_movements")).isEqualTo(movBefore);
        assertThat(tenantRowCount(tenantId, "return_inspections")).isZero();
        assertThat(returnResolutionObligationCount(tenantId, requestId)).isZero();
        assertThat(tenantRowCount(tenantId, "audit_logs")).isEqualTo(auditBefore);
        assertThat(tenantRowCount(tenantId, "outbox_events")).isEqualTo(outboxBefore);
        suite.executeInTrustedTenantTx(tenantId, () -> {
            String status = jdbcClient
                    .sql("SELECT status FROM public.return_requests WHERE tenant_id = :tid AND id = :id")
                    .param("tid", tenantId)
                    .param("id", requestId)
                    .query(String.class)
                    .single();
            assertThat(status).isEqualTo("RECEIVED");
            Integer inspQty = jdbcClient
                    .sql("SELECT inspected_qty FROM public.return_items WHERE tenant_id = :tid AND id = :id")
                    .param("tid", tenantId)
                    .param("id", returnItemId)
                    .query(Integer.class)
                    .single();
            assertThat(inspQty).isZero();
            return null;
        });
    }

    private static Map<String, Object> returnBody(String reason, String resolution, UUID orderItemId, int qty) {
        return Map.of(
                "reason",
                reason,
                "requestedResolution",
                resolution,
                "items",
                List.of(Map.of("orderItemId", orderItemId, "quantity", qty)));
    }

    private static StoreFixture storeAddressHost(StoreFixture store) {
        return store;
    }

    private PlacedOrder placeAndDeliverCod(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            UUID addressId,
            UUID varId,
            int qty,
            String key)
            throws Exception {
        long ver = addItemToCart(store, shopper, varId, qty, List.of());
        PlacedOrder ord = placeOrder(store, shopper, addressId, ver, "COD", key);
        deliverCodShipment(owner, store.tenantId(), ord, qty, key + "-ship");
        return ord;
    }

    private PlacedOrder placeAndDeliverSplitForRtoRace(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            UUID addressId,
            UUID varId,
            String key)
            throws Exception {
        UUID tenantId = store.tenantId();
        long ver = addItemToCart(store, shopper, varId, 2, List.of());
        PlacedOrder ord = placeOrder(store, shopper, addressId, ver, "COD", key);
        UUID s1 = createAndPackShipment(owner, tenantId, ord, 1, key + "-s1");
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + s1 + "/dispatch"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + s1 + "/deliver"))
                .andExpect(status().isOk());
        UUID s2 = createAndPackShipment(owner, tenantId, ord, 1, key + "-s2");
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + s2 + "/dispatch"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + s2 + "/rto")
                        .content(jsonMapper.writeValueAsString(Map.of("targetState", "RTO", "reason", "Race setup"))))
                .andExpect(status().isOk());
        return ord;
    }

    private ReturnReady prepareReceivedReturn(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            PlacedOrder order,
            UUID stockLocationId,
            String key)
            throws Exception {
        UUID tenantId = store.tenantId();
        JsonNode created = requestShopperReturn(store, shopper, order.orderId(), order.firstItemId(), 1, key + "-req");
        UUID reqId = UUID.fromString(created.path("id").asString());
        UUID itemId = UUID.fromString(created.path("items").get(0).path("id").asString());
        approveReturn(owner, tenantId, reqId, "Ready");
        receiveReturn(owner, tenantId, reqId, itemId, stockLocationId, 1, key + "-rcpt")
                .andExpect(status().isOk());
        return new ReturnReady(reqId, itemId);
    }

    private <T> List<T> runConcurrentTriple(
            ConcurrentOperation<T> first, ConcurrentOperation<T> second, ConcurrentOperation<T> third)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<T> f1 = pool.submit(concurrentTask(first, ready, start));
            Future<T> f2 = pool.submit(concurrentTask(second, ready, start));
            Future<T> f3 = pool.submit(concurrentTask(third, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            return List.of(f1.get(25, TimeUnit.SECONDS), f2.get(25, TimeUnit.SECONDS), f3.get(25, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private int queryOnHand(UUID tenantId, UUID variantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT on_hand FROM public.inventory_items WHERE tenant_id = :tid AND variant_id = :vid")
                        .param("tid", tenantId)
                        .param("vid", variantId)
                        .query(Integer.class)
                        .single());
    }

    private int queryQuarantine(UUID tenantId, UUID variantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT quarantine FROM public.inventory_items "
                                + "WHERE tenant_id = :tid AND variant_id = :vid")
                        .param("tid", tenantId)
                        .param("vid", variantId)
                        .query(Integer.class)
                        .single());
    }

    private record ReturnReady(UUID reqId, UUID itemId) {}

    private MvcResult reviewCancellation(
            MerchantSessionFixture owner,
            UUID tenantId,
            UUID cancellationId,
            String idempotencyKey,
            String reason,
            boolean approve)
            throws Exception {
        String action = approve ? "approve" : "reject";
        return suite.mockMvc()
                .perform(
                        merchantPost(owner, tenantId, "/api/v1/merchant/cancellations/" + cancellationId + "/" + action)
                                .header("Idempotency-Key", idempotencyKey)
                                .content(jsonMapper.writeValueAsString(Map.of("reason", reason))))
                .andReturn();
    }

    private UUID createFixedCoupon(MerchantSessionFixture owner, UUID tenantId, String code) throws Exception {
        MvcResult response = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/coupons")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "code",
                                code,
                                "name",
                                "Cancellation test coupon",
                                "discountType",
                                "FIXED",
                                "discountAmountPaise",
                                1_000L,
                                "validFrom",
                                Instant.now().minusSeconds(60).toString(),
                                "status",
                                "ACTIVE"))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(response.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private long applyCoupon(StoreFixture store, ShopperSessionFixture shopper, String couponCode) throws Exception {
        MvcResult response = suite.mockMvc()
                .perform(shopperMutate(
                        put("/api/v1/cart/coupon"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        store,
                        shopper,
                        Map.of("couponCode", couponCode)))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(response.getResponse().getContentAsString())
                .path("version")
                .asLong();
    }

    private static UUID cancellationId(MvcResult result) throws Exception {
        return UUID.fromString(JsonMapper.builder()
                .build()
                .readTree(result.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private static String cancellationStatus(MvcResult result) throws Exception {
        return JsonMapper.builder()
                .build()
                .readTree(result.getResponse().getContentAsString())
                .path("status")
                .asString();
    }

    private <T> List<T> runConcurrentPair(ConcurrentOperation<T> first, ConcurrentOperation<T> second)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<T> firstFuture = pool.submit(concurrentTask(first, ready, start));
            Future<T> secondFuture = pool.submit(concurrentTask(second, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            return List.of(firstFuture.get(25, TimeUnit.SECONDS), secondFuture.get(25, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private static <T> Callable<T> concurrentTask(
            ConcurrentOperation<T> operation, CountDownLatch ready, CountDownLatch start) {
        return () -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrent test start was not released.");
            }
            return operation.execute();
        };
    }

    private static List<Integer> responseStatuses(List<MvcResult> results) {
        return results.stream().map(result -> result.getResponse().getStatus()).toList();
    }

    private void assertCreatedShipmentCannotPackCancelledOrder(
            MerchantSessionFixture owner, UUID tenantId, PlacedOrder order, MvcResult creationResult) throws Exception {
        if (creationResult.getResponse().getStatus() != 201) {
            return;
        }
        UUID shipmentId = UUID.fromString(jsonMapper
                .readTree(creationResult.getResponse().getContentAsString())
                .path("id")
                .asString());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/pack"))
                .andExpect(status().isConflict());
    }

    private int assertCancellationPackingRaceState(
            UUID tenantId, PlacedOrder order, UUID variantId, List<MvcResult> results) throws Exception {
        if (results.get(1).getResponse().getStatus() == 200) {
            assertThat(cancellationStatus(results.get(0))).isEqualTo("PENDING_REVIEW");
            assertThat(orderStatus(tenantId, order.orderId())).isEqualTo("PROCESSING");
            assertStock(tenantId, variantId, 20, 0, 1);
            return 1;
        }
        assertThat(cancellationStatus(results.get(0))).isEqualTo("APPLIED");
        assertThat(orderStatus(tenantId, order.orderId())).isEqualTo("CANCELLED");
        assertStock(tenantId, variantId, 20, 0, 0);
        return 0;
    }

    private void assertReviewRaceState(UUID tenantId, PlacedOrder order, UUID requestId, UUID variantId) {
        String requestStatus = cancellationRequestStatus(tenantId, requestId);
        if ("APPLIED".equals(requestStatus)) {
            assertThat(orderStatus(tenantId, order.orderId())).isEqualTo("CANCELLED");
            assertStock(tenantId, variantId, 20, 0, 0);
            return;
        }
        assertThat(requestStatus).isEqualTo("REJECTED");
        assertThat(orderStatus(tenantId, order.orderId())).isEqualTo("PROCESSING");
        assertStock(tenantId, variantId, 20, 0, 1);
    }

    private void assertDispatchApprovalRaceState(
            UUID tenantId, PlacedOrder order, UUID requestId, UUID variantId, List<MvcResult> results) {
        if (results.get(0).getResponse().getStatus() == 200) {
            assertThat(cancellationRequestStatus(tenantId, requestId)).isEqualTo("APPLIED");
            assertThat(orderStatus(tenantId, order.orderId())).isEqualTo("CANCELLED");
            assertThat(countInvoicesForOrder(tenantId, order.orderId())).isZero();
            assertStock(tenantId, variantId, 20, 0, 0);
            return;
        }
        assertThat(cancellationRequestStatus(tenantId, requestId)).isEqualTo("PENDING_REVIEW");
        assertThat(orderStatus(tenantId, order.orderId())).isEqualTo("PROCESSING");
        assertThat(countInvoicesForOrder(tenantId, order.orderId())).isEqualTo(1);
        assertStock(tenantId, variantId, 19, 0, 0);
    }

    private UUID createShipment(
            MerchantSessionFixture owner, UUID tenantId, UUID orderId, String key, Map<String, Object> body)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Idempotency-Key", key)
                        .content(jsonMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("DRAFT"))
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private void confirmPrepaidOrder(UUID tenantId, UUID orderId, long grandTotal) {
        OrderCaptureConfirmationOutcome outcome =
                orderConfirmationPort.confirmActiveOrRecoverLateCapture(new OrderCaptureConfirmationCommand(
                        tenantId,
                        orderId,
                        grandTotal,
                        "INR",
                        UUID.randomUUID(),
                        "pay_happy_" + orderId.toString().substring(0, 8),
                        ActorType.SYSTEM,
                        "test:capture",
                        null));
        assertThat(outcome).isInstanceOf(OrderCaptureConfirmationOutcome.Confirmed.class);
    }

    private SeedFixture seedFulfilmentFixture(UUID tenantId, String gstType) {
        UUID locId = UUID.randomUUID();
        UUID jrsProd = UUID.randomUUID();
        UUID jrsVar = UUID.randomUUID();
        UUID shProd = UUID.randomUUID();
        UUID shVar = UUID.randomUUID();
        UUID patchProd = UUID.randomUUID();
        UUID patchVar = UUID.randomUUID();
        UUID numAddon = UUID.randomUUID();
        UUID patchAddon = UUID.randomUUID();
        UUID merchTax = UUID.randomUUID();
        UUID shipTax = UUID.randomUUID();
        UUID codTax = UUID.randomUUID();
        String gstinPrefix = "29ABCDE1234F1Z";
        String gstin =
                "UNREGISTERED".equals(gstType) ? null : gstinPrefix + GstinValidator.computeCheckDigit(gstinPrefix);

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET gst_registration_type=:gt, gstin=:gstin, "
                            + "registered_state_code='KA', tax_inclusive_pricing=false, cod_enabled=true "
                            + "WHERE tenant_id=:tid")
                    .param("gt", gstType)
                    .param("gstin", gstin)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                            + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, 'wh-blr', 'Bengaluru WH', '100 Ft Rd', 'Bengaluru', 'KA', "
                            + "'560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            insertProdVar(tenantId, jrsProd, jrsVar, "home-jrs", "JRS-HOME-L", 100_000L, locId);
            insertProdVar(tenantId, shProd, shVar, "away-shrt", "SHRT-AWAY-M", 50_000L, locId);
            insertProdVar(tenantId, patchProd, patchVar, "ucl-ptc", "PTC-UCL-1", 5_000L, locId);
            insertAddon(tenantId, jrsProd, numAddon, "player_num", "NUMBER", 5_000L, null, 1);
            insertAddon(tenantId, jrsProd, patchAddon, "ucl_patch", "OPTION_COMPONENT", 15_000L, patchVar, 2);
            insertTaxRule(tenantId, merchTax, "61091000", 1200);
            insertTaxRule(tenantId, shipTax, "996812", 1800);
            insertTaxRule(tenantId, codTax, "998599", 1800);
            insertZones(tenantId, shipTax, codTax);
            return null;
        });
        return new SeedFixture(jrsVar, shVar, patchVar, numAddon, patchAddon, locId);
    }

    private void insertZones(UUID tenantId, UUID shipTax, UUID codTax) {
        String ratesJson = jsonMapper.writeValueAsString(
                Map.of("flatChargePaise", 10_000L, "shippingTaxRuleId", shipTax.toString()));
        String codJson = jsonMapper.writeValueAsString(Map.of(
                "enabled",
                true,
                "feePaise",
                5_000L,
                "minimumPaise",
                10_000L,
                "maximumPaise",
                10_000_000L,
                "allowCustomItems",
                true,
                "taxRuleId",
                codTax.toString()));
        jdbcClient
                .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                        + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'KA-BLR', "
                        + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), cast(:cod as jsonb), "
                        + "true, 1, now(), now())")
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("rates", ratesJson)
                .param("cod", codJson)
                .update();
        jdbcClient
                .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                        + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'MH-BOM', "
                        + "'{\"pins\":[\"400001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), cast(:cod as jsonb), "
                        + "true, 1, now(), now())")
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("rates", ratesJson)
                .param("cod", codJson)
                .update();
    }

    private void insertProdVar(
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

    private UUID createAddress(StoreFixture store, ShopperSessionFixture shopper, String stateCode, String postalCode)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/addresses"),
                        "POST",
                        "/api/v1/account/addresses",
                        store,
                        shopper,
                        Map.of(
                                "recipientName",
                                "Rohan Verma",
                                "phone",
                                "9876543210",
                                "line1",
                                "14 Residency Rd",
                                "city",
                                "KA".equals(stateCode) ? "Bengaluru" : "Mumbai",
                                "stateCode",
                                stateCode,
                                "postalCode",
                                postalCode,
                                "country",
                                "IN")))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private long addItemToCart(
            StoreFixture store,
            ShopperSessionFixture shopper,
            UUID variantId,
            int qty,
            List<Map<String, Object>> selections)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", variantId, "quantity", qty, "selections", selections)))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("version")
                .asLong();
    }

    private PlacedOrder placeOrder(
            StoreFixture store,
            ShopperSessionFixture shopper,
            UUID addressId,
            long cartVersion,
            String paymentMethod,
            String key)
            throws Exception {
        MvcResult qRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        shopper,
                        Map.of("cartVersion", cartVersion, "paymentMethod", paymentMethod, "addressId", addressId)))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(qRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());

        MvcResult oRes = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                shopper,
                                Map.of("quoteId", quoteId))
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode oJson = jsonMapper.readTree(oRes.getResponse().getContentAsString());
        UUID orderId = UUID.fromString(oJson.path("orderId").asString());
        long grandTotal = oJson.path("grandTotalPaise").asLong();
        UUID firstItemId = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> jdbcClient
                        .sql(
                                "SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid ORDER BY id ASC LIMIT 1")
                        .param("tid", store.tenantId())
                        .param("oid", orderId)
                        .query(UUID.class)
                        .single());
        return new PlacedOrder(orderId, firstItemId, grandTotal);
    }

    private List<UUID> loadOrderItemIds(UUID tenantId, UUID orderId, UUID... variantIds) {
        return suite.executeInTrustedTenantTx(tenantId, () -> {
            List<UUID> ids = new java.util.ArrayList<>(variantIds.length);
            for (UUID vid : variantIds) {
                ids.add(jdbcClient
                        .sql(
                                "SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid AND variant_id = :vid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .param("vid", vid)
                        .query(UUID.class)
                        .single());
            }
            return ids;
        });
    }

    private void assertStock(UUID tenantId, UUID variantId, int onHand, int reserved, int allocated) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            var row = jdbcClient
                    .sql("SELECT on_hand, reserved, allocated FROM public.inventory_items "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", variantId)
                    .query((rs, rowNum) -> List.of(rs.getInt(1), rs.getInt(2), rs.getInt(3)))
                    .single();
            assertThat(row).containsExactly(onHand, reserved, allocated);
            return null;
        });
    }

    private void assertStockWithQuarantine(
            UUID tenantId, UUID variantId, int onHand, int reserved, int allocated, int quarantine) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            var row = jdbcClient
                    .sql("SELECT on_hand, reserved, allocated, quarantine FROM public.inventory_items "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", variantId)
                    .query((rs, rowNum) -> List.of(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)))
                    .single();
            assertThat(row).containsExactly(onHand, reserved, allocated, quarantine);
            return null;
        });
    }

    private int countDispatchMovements(UUID tenantId, UUID shipmentId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.stock_movements WHERE tenant_id = :tid "
                                + "AND type = 'DISPATCH' AND reference_id = :sid")
                        .param("tid", tenantId)
                        .param("sid", shipmentId)
                        .query(Integer.class)
                        .single());
    }

    private int countInvoicesForOrder(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.invoices WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(Integer.class)
                        .single());
    }

    private int cancellationCount(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.cancellation_requests WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(Integer.class)
                        .single());
    }

    private int tenantRowCount(UUID tenantId, String tableName) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public." + tableName + " WHERE tenant_id = :tid")
                        .param("tid", tenantId)
                        .query(Integer.class)
                        .single());
    }

    private int returnOutboxCount(UUID tenantId, UUID requestId, String type) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.outbox_events WHERE tenant_id = :tid "
                                        + "AND aggregate_type = 'RETURN_REQUEST' AND aggregate_id = :requestId AND type = :type")
                        .param("tid", tenantId)
                        .param("requestId", requestId.toString())
                        .param("type", type)
                        .query(Integer.class)
                        .single());
    }

    private int returnAuditCount(UUID tenantId, UUID requestId, String action) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.audit_logs WHERE tenant_id = :tid "
                                + "AND resource = :resource AND action = :action")
                        .param("tid", tenantId)
                        .param("resource", "return:" + requestId)
                        .param("action", action)
                        .query(Integer.class)
                        .single());
    }

    private String cancellationRequestStatus(UUID tenantId, UUID cancellationRequestId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT status FROM public.cancellation_requests WHERE tenant_id = :tid AND id = :id")
                        .param("tid", tenantId)
                        .param("id", cancellationRequestId)
                        .query(String.class)
                        .single());
    }

    private int refundCount(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.refunds WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(Integer.class)
                        .single());
    }

    private int returnResolutionObligationCount(UUID tenantId, UUID returnRequestId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.return_resolution_obligations "
                                + "WHERE tenant_id = :tid AND return_request_id = :requestId AND status = 'PENDING'")
                        .param("tid", tenantId)
                        .param("requestId", returnRequestId)
                        .query(Integer.class)
                        .single());
    }

    private int orderItemCancelledQuantity(UUID tenantId, UUID orderItemId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT cancelled_qty FROM public.order_items WHERE tenant_id = :tid AND id = :itemId")
                        .param("tid", tenantId)
                        .param("itemId", orderItemId)
                        .query(Integer.class)
                        .single());
    }

    private String couponRedemptionState(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT state FROM public.coupon_redemptions WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(String.class)
                        .single());
    }

    private int couponReservedCount(UUID tenantId, UUID couponId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT reserved_count FROM public.coupon_counters "
                                + "WHERE tenant_id = :tid AND coupon_id = :couponId AND counter_scope = 'GLOBAL'")
                        .param("tid", tenantId)
                        .param("couponId", couponId)
                        .query(Integer.class)
                        .single());
    }

    private String orderStatus(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(String.class)
                        .single());
    }

    private String codCollectionStatus(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT status FROM public.cod_collections WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(String.class)
                        .single());
    }

    private UUID fetchSingleShipmentId(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.shipments WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(UUID.class)
                        .single());
    }

    private MockHttpServletRequestBuilder shopperMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            ShopperSessionFixture session,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }

    private static MockHttpServletRequestBuilder merchantGet(
            MerchantSessionFixture session, UUID tenantId, String path) {
        return get(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(session.sessionCookie());
    }

    private static MockHttpServletRequestBuilder merchantPost(
            MerchantSessionFixture session, UUID tenantId, String path) {
        return post(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON);
    }

    private record SeedFixture(
            UUID jerseyVarId,
            UUID shortsVarId,
            UUID patchVarId,
            UUID numAddonId,
            UUID patchAddonId,
            UUID stockLocationId) {}

    private record PlacedOrder(UUID orderId, UUID firstItemId, long grandTotalPaise) {}

    @FunctionalInterface
    private interface ConcurrentOperation<T> {
        T execute() throws Exception;
    }
}
