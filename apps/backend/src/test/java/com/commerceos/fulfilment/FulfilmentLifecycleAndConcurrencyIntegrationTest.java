package com.commerceos.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
        return new SeedFixture(jrsVar, shVar, patchVar, numAddon, patchAddon);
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
            UUID jerseyVarId, UUID shortsVarId, UUID patchVarId, UUID numAddonId, UUID patchAddonId) {}

    private record PlacedOrder(UUID orderId, UUID firstItemId, long grandTotalPaise) {}
}
