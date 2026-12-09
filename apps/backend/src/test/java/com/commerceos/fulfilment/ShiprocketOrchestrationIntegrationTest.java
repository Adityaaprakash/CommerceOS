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
import com.commerceos.shared.audit.ActorType;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.SystemRole;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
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
 * Full-stack PostgreSQL + Redis + embedded Shiprocket HTTP server integration tests for Phase 7B.2:
 * token caching/401 refresh/credential-version eviction, two-TX leased orchestration, inventory &
 * ADR-009 invoice deferral until dispatch, timeout lookup reconciliation, concurrent create lease
 * safety, TEST/LIVE isolation, RBAC, and tenant lifecycle boundaries.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class ShiprocketOrchestrationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7B2_4mK9x";
    private static final String MIGRATION_PW = "TestMig7B2_7qL2v";
    private static final String RUNTIME_PW = "TestApp7B2_9tR5w";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final MockShiprocketServer SHIPROCKET = MockShiprocketServer.start();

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
        registry.add("commerceos.shipping.master-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.shipping.shiprocket.allow-custom-base-url", () -> "true");
        registry.add("commerceos.shipping.shiprocket.base-url", SHIPROCKET::baseUrl);
        registry.add("commerceos.shipping.shiprocket.connect-timeout", () -> "800ms");
        registry.add("commerceos.shipping.shiprocket.read-timeout", () -> "800ms");
        registry.add("commerceos.shipping.shiprocket.operation-lease-duration", () -> "30s");
    }

    @AfterAll
    static void stopMockServer() {
        SHIPROCKET.stop();
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private OrderConfirmationPort orderConfirmationPort;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeEach
    void resetState() throws Exception {
        SHIPROCKET.reset();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void fullShiprocketFlowCachesTokenRefreshesOn401RotatesCredentialsAndDefersStockAndInvoiceUntilDispatch()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("sr.flow@kitroom.in");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        SeedFixture fx = seedFulfilmentFixture(tenantId);

        ConfiguredConnection conn = configureLiveShiprocketConnection(owner, tenantId, "Bengaluru Main");

        UUID addressId = createAddress(store, shopper, "KA", "560001");
        long cartVer = addItemToCart(store, shopper, fx.jerseyVarId(), 2);
        PlacedOrder placed = placeOrder(store, shopper, addressId, cartVer, "PREPAID", "sr-happy-order-1");
        confirmPrepaidOrder(tenantId, placed.orderId(), placed.grandTotalPaise());
        assertStock(tenantId, fx.jerseyVarId(), 20, 0, 2);

        UUID shipmentId = createDraftShipment(owner, tenantId, placed.orderId(), "sr-ship-1", placed.firstItemId(), 2);

        // 1. Validate credentials explicitly (not cached in Redis token slot).
        MvcResult testRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/integrations/shipping/test?mode=LIVE")
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.validationStatus").value("VERIFIED"))
                .andReturn();
        long verifiedConnVersion = jsonMapper
                .readTree(testRes.getResponse().getContentAsString())
                .path("version")
                .asLong();
        int loginsAfterValidate = SHIPROCKET.loginCount();

        // 2. Serviceability checks live HTTP -> acquires & caches Redis token once, returns couriers & server weight.
        suite.mockMvc()
                .perform(merchantGet(
                        owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/serviceability"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.pickupPostcode").value("560001"))
                .andExpect(jsonPath("$.deliveryPostcode").value("560001"))
                .andExpect(jsonPath("$.weightKg").value(0.5))
                .andExpect(jsonPath("$.cod").value(false))
                .andExpect(jsonPath("$.couriers[0].courierName").value("Delhivery Air"));

        // 3. Create external Shiprocket shipment -> single Redis token reused, zero stock/invoice mutation.
        suite.mockMvc()
                .perform(
                        merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/create")
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("lengthCm", 32.5, "breadthCm", 24.0, "heightCm", 6.5))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.provider").value("SHIPROCKET"))
                .andExpect(jsonPath("$.providerOrderId").value("91001"))
                .andExpect(jsonPath("$.providerShipmentId").value("81001"))
                .andExpect(jsonPath("$.state").value("DRAFT"));

        JsonNode createReq = SHIPROCKET.lastCreateBody();
        assertThat(createReq.path("pickup_location").asString()).isEqualTo("Bengaluru Main");
        assertThat(createReq.path("payment_method").asString()).isEqualTo("Prepaid");
        assertThat(createReq.path("weight").asDouble()).isEqualTo(0.5);
        assertThat(createReq.path("length").asDouble()).isEqualTo(32.5);

        // 4. Assign AWB -> reuses cached Redis token, sets carrier + tracking, still zero stock/invoice mutation.
        suite.mockMvc()
                .perform(merchantPost(
                                owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/assign-awb")
                        .content(jsonMapper.writeValueAsString(Map.of("courierCompanyId", 29))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.carrier").value("Delhivery Air"))
                .andExpect(jsonPath("$.trackingNumber").value("SR-AWB-77001"))
                .andExpect(jsonPath("$.courierCompanyId").value("29"))
                .andExpect(jsonPath("$.state").value("DRAFT"));

        // 5. Schedule pickup -> reuses cached Redis token.
        suite.mockMvc()
                .perform(merchantPost(
                        owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/schedule-pickup"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pickupTokenNumber").value("PKP-9901"))
                .andExpect(jsonPath("$.pickupScheduledAt").isNotEmpty());

        // Single login shared across serviceability + create + assign-awb + schedule-pickup.
        assertThat(SHIPROCKET.loginCount() - loginsAfterValidate).isEqualTo(1);
        assertStock(tenantId, fx.jerseyVarId(), 20, 0, 2);
        assertThat(countInvoicesForOrder(tenantId, placed.orderId())).isZero();

        // 6. 401 refresh: next Shiprocket call encounters 401 once, evicts Redis cache, re-logs in, succeeds.
        SHIPROCKET.armNextGet401();
        suite.mockMvc()
                .perform(merchantGet(
                        owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/serviceability"))
                .andExpect(status().isOk());
        assertThat(SHIPROCKET.loginCount() - loginsAfterValidate).isEqualTo(2);

        // 7. Credential version rotation -> invalidates prior Redis cache key, triggers new login for v2.
        rotateLiveShiprocketConnection(owner, tenantId, verifiedConnVersion, "Bengaluru V2");
        suite.mockMvc()
                .perform(merchantGet(
                        owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/serviceability"))
                .andExpect(status().isOk());
        assertThat(SHIPROCKET.loginCount() - loginsAfterValidate).isEqualTo(3);

        // 8. Pack + Dispatch -> atomic stock deduction + ADR-009 invoice preserving Shiprocket fields.
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/pack")
                        .header("Idempotency-Key", "sr-pack-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PACKED"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch")
                        .header("Idempotency-Key", "sr-disp-1")
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("SHIPPED"))
                .andExpect(jsonPath("$.trackingNumber").value("SR-AWB-77001"))
                .andExpect(jsonPath("$.providerShipmentId").value("81001"))
                .andExpect(jsonPath("$.invoiceNumber").isNotEmpty());

        assertStock(tenantId, fx.jerseyVarId(), 18, 0, 0);
        assertThat(countInvoicesForOrder(tenantId, placed.orderId())).isEqualTo(1);
    }

    @Test
    void timeoutAmbiguityReconcilesByChannelOrderIdBlocksDisableDuringAmbiguityAndHandlesNotFoundRetry()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("sr.timeout@kitroom.in");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        SeedFixture fx = seedFulfilmentFixture(tenantId);
        ConfiguredConnection conn = configureLiveShiprocketConnection(owner, tenantId, "Bengaluru Main");

        UUID addressId = createAddress(store, shopper, "KA", "560001");
        long cartVer1 = addItemToCart(store, shopper, fx.jerseyVarId(), 1);
        PlacedOrder orderA = placeOrder(store, shopper, addressId, cartVer1, "COD", "sr-to-cod-1");
        UUID shipA = createDraftShipment(owner, tenantId, orderA.orderId(), "sr-ship-to-a", orderA.firstItemId(), 1);

        // Case A: /create/adhoc times out (1300ms > 800ms) after server created order -> immediate lookup reconciles!
        SHIPROCKET.armCreateTimeout(true);
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipA + "/shiprocket/create"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providerOrderId").isNotEmpty())
                .andExpect(jsonPath("$.providerShipmentId").isNotEmpty());
        assertThat(SHIPROCKET.lastCreateBody().path("payment_method").asString())
                .isEqualTo("COD");
        assertThat(operationState(tenantId, shipA, "CREATE_ORDER")).isEqualTo("RECONCILED");
        assertThat(SHIPROCKET.createAdhocCount()).isEqualTo(1);

        // Case B: /create/adhoc times out AND lookup returns 503 -> 409 SHIPPING_OUTCOME_UNRESOLVED + blocks disable!
        long cartVer2 = addItemToCart(store, shopper, fx.jerseyVarId(), 1);
        PlacedOrder orderB = placeOrder(store, shopper, addressId, cartVer2, "PREPAID", "sr-to-unavail-2");
        confirmPrepaidOrder(tenantId, orderB.orderId(), orderB.grandTotalPaise());
        UUID shipB = createDraftShipment(owner, tenantId, orderB.orderId(), "sr-ship-to-b", orderB.firstItemId(), 1);

        SHIPROCKET.armCreateTimeoutWithLookupUnavailable();
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipB + "/shiprocket/create"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SHIPPING_OUTCOME_UNRESOLVED"));
        assertThat(operationState(tenantId, shipB, "CREATE_ORDER")).isEqualTo("TIMEOUT_AMBIGUOUS");

        // Connection disable blocked while an unresolved TIMEOUT_AMBIGUOUS operation exists.
        suite.mockMvc()
                .perform(merchantPost(
                                owner, tenantId, "/api/v1/merchant/integrations/shipping/" + conn.id() + "/disable")
                        .header("If-Match", "\"" + conn.version() + "\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        // Retry with lookup now returning the created order -> resolves via lookup WITHOUT calling create/adhoc again!
        int createsBeforeRetryB = SHIPROCKET.createAdhocCount();
        SHIPROCKET.clearLookupFailure();
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipB + "/shiprocket/create"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providerShipmentId").isNotEmpty());
        assertThat(SHIPROCKET.createAdhocCount()).isEqualTo(createsBeforeRetryB);
        assertThat(operationState(tenantId, shipB, "CREATE_ORDER")).isEqualTo("RECONCILED");

        // Case C: /create/adhoc times out without creating remote order -> retry sees NotFound -> FAILED -> safe retry!
        long cartVer3 = addItemToCart(store, shopper, fx.jerseyVarId(), 1);
        PlacedOrder orderC = placeOrder(store, shopper, addressId, cartVer3, "PREPAID", "sr-to-nf-3");
        confirmPrepaidOrder(tenantId, orderC.orderId(), orderC.grandTotalPaise());
        UUID shipC = createDraftShipment(owner, tenantId, orderC.orderId(), "sr-ship-to-c", orderC.firstItemId(), 1);

        SHIPROCKET.armCreateTimeoutWithoutRemoteCreate();
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipC + "/shiprocket/create"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SHIPPING_OUTCOME_UNRESOLVED"));

        SHIPROCKET.clearLookupFailure();
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipC + "/shiprocket/create"))
                .andExpect(status().isConflict());
        assertThat(operationState(tenantId, shipC, "CREATE_ORDER")).isEqualTo("FAILED");

        // Next call cleanly acquires fresh lease and succeeds.
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipC + "/shiprocket/create"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.providerShipmentId").isNotEmpty());
    }

    @Test
    void concurrentCreateExecutesAtMostOnceAndEnforcesModeIsolationRbacAndTenantStatus() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("sr.race@kitroom.in");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        SeedFixture fx = seedFulfilmentFixture(tenantId);
        configureLiveShiprocketConnection(owner, tenantId, "Bengaluru Main");

        MerchantSessionFixture finance =
                suite.enrollMfa(suite.registerAndVerifyMerchant("sr.finance@kitroom.in", "FinPass!2026A", "Finance"));
        suite.inviteAndAccept(owner, tenantId, "sr.finance@kitroom.in", SystemRole.FINANCE, List.of(), finance);

        UUID addressId = createAddress(store, shopper, "KA", "560001");
        long cartVer = addItemToCart(store, shopper, fx.jerseyVarId(), 2);
        PlacedOrder placed = placeOrder(store, shopper, addressId, cartVer, "PREPAID", "sr-race-order");
        confirmPrepaidOrder(tenantId, placed.orderId(), placed.grandTotalPaise());
        UUID shipmentId =
                createDraftShipment(owner, tenantId, placed.orderId(), "sr-race-ship", placed.firstItemId(), 2);

        // RBAC & cross-tenant isolation before concurrent test.
        suite.mockMvc()
                .perform(merchantGet(
                        finance, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/serviceability"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(
                        finance, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/create"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantPost(
                        s.loomcraftOwner(),
                        s.loomcraft().tenantId(),
                        "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/create"))
                .andExpect(status().isNotFound());

        // TEST/LIVE isolation: live order rejects explicit TEST mode request.
        suite.mockMvc()
                .perform(
                        merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/create")
                                .content(jsonMapper.writeValueAsString(Map.of("mode", "TEST"))))
                .andExpect(status().isConflict());

        // Concurrent create race -> single Shiprocket /create/adhoc call guaranteed.
        SHIPROCKET.setCreateDelayMs(250L);
        int baseCreates = SHIPROCKET.createAdhocCount();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Integer> createCall = () -> {
            start.await(5, TimeUnit.SECONDS);
            return suite.mockMvc()
                    .perform(merchantPost(
                            owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/create"))
                    .andReturn()
                    .getResponse()
                    .getStatus();
        };
        List<Future<Integer>> results;
        try {
            Future<Integer> f1 = pool.submit(createCall);
            Future<Integer> f2 = pool.submit(createCall);
            start.countDown();
            results = List.of(f1, f2);
            List<Integer> statuses = List.of(
                    results.get(0).get(10, TimeUnit.SECONDS), results.get(1).get(10, TimeUnit.SECONDS));
            assertThat(statuses).contains(200);
            assertThat(statuses).allSatisfy(code -> assertThat(code).isIn(200, 409));
        } finally {
            pool.shutdownNow();
            SHIPROCKET.setCreateDelayMs(0L);
        }
        assertThat(SHIPROCKET.createAdhocCount() - baseCreates).isEqualTo(1);

        // Tenant RESTRICTED continues operating; SUSPENDED is denied.
        setTenantStatus(tenantId, "RESTRICTED");
        suite.mockMvc()
                .perform(merchantPost(
                                owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/assign-awb")
                        .content("{}"))
                .andExpect(status().isOk());

        setTenantStatus(tenantId, "SUSPENDED");
        suite.mockMvc()
                .perform(merchantPost(
                        owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/schedule-pickup"))
                .andExpect(status().isForbidden());
    }

    @Test
    void partialShiprocketShipmentsAndConcurrentMultiTenantCallsIsolateProvidersAndInvoices() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("sr.multi@kitroom.in");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();
        UUID kitId = kit.tenantId();
        UUID loomId = loom.tenantId();
        MerchantSessionFixture kitOwner = suite.stepUpMerchant(s.kitroomOwner());
        MerchantSessionFixture loomOwner = suite.stepUpMerchant(s.loomcraftOwner());
        ShopperSessionFixture kitShopper = s.kitroomShopper();
        ShopperSessionFixture loomShopper = s.loomcraftShopper();

        SeedFixture kitFx = seedFulfilmentFixture(kitId);
        SeedFixture loomFx = seedFulfilmentFixture(loomId);
        configureLiveShiprocketConnection(kitOwner, kitId, "Kitroom Hub", "sr-kit@kitroom.in");
        configureLiveShiprocketConnection(loomOwner, loomId, "Loomcraft Hub", "sr-loom@loomcraft.in");

        // 1. Golden Scenario C: 1 Prepaid order (qty=2) split into 2 partial Shiprocket shipments -> independent
        // IDs/AWBs & exact paise sum.
        UUID kitAddr = createAddress(kit, kitShopper, "KA", "560001");
        long kitCartVer = addItemToCart(kit, kitShopper, kitFx.jerseyVarId(), 2);
        PlacedOrder kitOrder = placeOrder(kit, kitShopper, kitAddr, kitCartVer, "PREPAID", "sr-partial-kit");
        confirmPrepaidOrder(kitId, kitOrder.orderId(), kitOrder.grandTotalPaise());

        UUID partial1 =
                createDraftShipment(kitOwner, kitId, kitOrder.orderId(), "sr-part-1", kitOrder.firstItemId(), 1);
        UUID partial2 =
                createDraftShipment(kitOwner, kitId, kitOrder.orderId(), "sr-part-2", kitOrder.firstItemId(), 1);

        JsonNode p1Create = jsonMapper.readTree(suite.mockMvc()
                .perform(merchantPost(kitOwner, kitId, "/api/v1/merchant/shipments/" + partial1 + "/shiprocket/create")
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        JsonNode p2Create = jsonMapper.readTree(suite.mockMvc()
                .perform(merchantPost(kitOwner, kitId, "/api/v1/merchant/shipments/" + partial2 + "/shiprocket/create")
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        assertThat(p1Create.path("providerShipmentId").asString())
                .isNotEqualTo(p2Create.path("providerShipmentId").asString());

        JsonNode p1Awb = jsonMapper.readTree(suite.mockMvc()
                .perform(merchantPost(
                                kitOwner, kitId, "/api/v1/merchant/shipments/" + partial1 + "/shiprocket/assign-awb")
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        JsonNode p2Awb = jsonMapper.readTree(suite.mockMvc()
                .perform(merchantPost(
                                kitOwner, kitId, "/api/v1/merchant/shipments/" + partial2 + "/shiprocket/assign-awb")
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
        assertThat(p1Awb.path("trackingNumber").asString())
                .isNotEqualTo(p2Awb.path("trackingNumber").asString());

        for (int i = 0; i < 2; i++) {
            UUID sid = i == 0 ? partial1 : partial2;
            suite.mockMvc()
                    .perform(merchantPost(kitOwner, kitId, "/api/v1/merchant/shipments/" + sid + "/pack")
                            .header("Idempotency-Key", "sr-part-pack-" + i))
                    .andExpect(status().isOk());
            suite.mockMvc()
                    .perform(merchantPost(kitOwner, kitId, "/api/v1/merchant/shipments/" + sid + "/dispatch")
                            .header("Idempotency-Key", "sr-part-disp-" + i)
                            .content("{}"))
                    .andExpect(status().isOk());
        }
        assertThat(countInvoicesForOrder(kitId, kitOrder.orderId())).isEqualTo(2);
        assertThat(sumInvoicesForOrder(kitId, kitOrder.orderId())).isEqualTo(kitOrder.grandTotalPaise());
        assertStock(kitId, kitFx.jerseyVarId(), 18, 0, 0);

        // 2. Golden Scenario I: Concurrent multi-tenant Shiprocket creates maintain separate tokens & shipments without
        // leakage.
        UUID loomAddr = createAddress(loom, loomShopper, "KA", "560001");
        long loomCartVer = addItemToCart(loom, loomShopper, loomFx.jerseyVarId(), 1);
        PlacedOrder loomOrder = placeOrder(loom, loomShopper, loomAddr, loomCartVer, "PREPAID", "sr-multi-loom");
        confirmPrepaidOrder(loomId, loomOrder.orderId(), loomOrder.grandTotalPaise());
        UUID loomShip =
                createDraftShipment(loomOwner, loomId, loomOrder.orderId(), "sr-loom-ship", loomOrder.firstItemId(), 1);

        long kitCartVer2 = addItemToCart(kit, kitShopper, kitFx.jerseyVarId(), 1);
        PlacedOrder kitOrder2 = placeOrder(kit, kitShopper, kitAddr, kitCartVer2, "PREPAID", "sr-multi-kit2");
        confirmPrepaidOrder(kitId, kitOrder2.orderId(), kitOrder2.grandTotalPaise());
        UUID kitShip2 =
                createDraftShipment(kitOwner, kitId, kitOrder2.orderId(), "sr-kit2-ship", kitOrder2.firstItemId(), 1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch latch = new CountDownLatch(1);
        try {
            Future<MvcResult> fKit = pool.submit(() -> {
                latch.await(5, TimeUnit.SECONDS);
                return suite.mockMvc()
                        .perform(merchantPost(
                                        kitOwner,
                                        kitId,
                                        "/api/v1/merchant/shipments/" + kitShip2 + "/shiprocket/create")
                                .content("{}"))
                        .andReturn();
            });
            Future<MvcResult> fLoom = pool.submit(() -> {
                latch.await(5, TimeUnit.SECONDS);
                return suite.mockMvc()
                        .perform(merchantPost(
                                        loomOwner,
                                        loomId,
                                        "/api/v1/merchant/shipments/" + loomShip + "/shiprocket/create")
                                .content("{}"))
                        .andReturn();
            });
            latch.countDown();
            MvcResult rKit = fKit.get(10, TimeUnit.SECONDS);
            MvcResult rLoom = fLoom.get(10, TimeUnit.SECONDS);
            assertThat(rKit.getResponse().getStatus()).isEqualTo(200);
            assertThat(rLoom.getResponse().getStatus()).isEqualTo(200);
            String kitProvShip = jsonMapper
                    .readTree(rKit.getResponse().getContentAsString())
                    .path("providerShipmentId")
                    .asString();
            String loomProvShip = jsonMapper
                    .readTree(rLoom.getResponse().getContentAsString())
                    .path("providerShipmentId")
                    .asString();
            assertThat(kitProvShip).isNotBlank().isNotEqualTo(loomProvShip);
        } finally {
            pool.shutdownNow();
        }
        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, "/api/v1/merchant/shipments/" + loomShip))
                .andExpect(status().isNotFound());
    }

    private ConfiguredConnection configureLiveShiprocketConnection(
            MerchantSessionFixture owner, UUID tenantId, String pickupLocation) throws Exception {
        return configureLiveShiprocketConnection(owner, tenantId, pickupLocation, "shiprocket@kitroom.in");
    }

    private ConfiguredConnection configureLiveShiprocketConnection(
            MerchantSessionFixture owner, UUID tenantId, String pickupLocation, String apiEmail) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(merchantPut(owner, tenantId, "/api/v1/merchant/integrations/shipping")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "provider",
                                "SHIPROCKET",
                                "mode",
                                "LIVE",
                                "externalAccountId",
                                "sr_acct_live_1",
                                "pickupLocationName",
                                pickupLocation,
                                "apiEmail",
                                apiEmail,
                                "apiPassword",
                                "synthetic-sr-pass-" + UUID.randomUUID(),
                                "webhookSecret",
                                "synthetic-sr-wh-" + UUID.randomUUID()))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return new ConfiguredConnection(
                UUID.fromString(json.path("id").asString()),
                json.path("version").asLong());
    }

    private void rotateLiveShiprocketConnection(
            MerchantSessionFixture owner, UUID tenantId, long expectedVersion, String pickupLocation) throws Exception {
        suite.mockMvc()
                .perform(merchantPut(owner, tenantId, "/api/v1/merchant/integrations/shipping")
                        .header("If-Match", "\"" + expectedVersion + "\"")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "provider",
                                "SHIPROCKET",
                                "mode",
                                "LIVE",
                                "externalAccountId",
                                "sr_acct_live_1",
                                "pickupLocationName",
                                pickupLocation,
                                "apiEmail",
                                "shiprocket-v2@kitroom.in",
                                "apiPassword",
                                "synthetic-sr-pass-v2-" + UUID.randomUUID(),
                                "webhookSecret",
                                "synthetic-sr-wh-v2-" + UUID.randomUUID()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credentialVersion").value(2));
    }

    private SeedFixture seedFulfilmentFixture(UUID tenantId) {
        UUID locId = UUID.randomUUID();
        UUID jrsProd = UUID.randomUUID();
        UUID jrsVar = UUID.randomUUID();
        UUID merchTax = UUID.randomUUID();
        UUID shipTax = UUID.randomUUID();
        UUID codTax = UUID.randomUUID();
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
                    .sql("INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                            + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, 'wh-blr', 'Bengaluru WH', '100 Ft Rd', 'Bengaluru', 'KA', "
                            + "'560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                            + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, 'Home Jersey', 'home-jrs', 'PUBLISHED', :tc, '61091000', "
                            + "'IN', true, now(), 1, now(), now())")
                    .param("id", jrsProd)
                    .param("tid", tenantId)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'JRS-HOME-L', 'DEFAULT', 100000, NULL, 'INR', true, 250, 1, now(), now())")
                    .param("id", jrsVar)
                    .param("tid", tenantId)
                    .param("pid", jrsProd)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                                    + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :vid, :lid, 20, 0, 0, 0, 2, false, 1, now(), now())")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", jrsVar)
                    .param("lid", locId)
                    .update();
            insertTaxRule(tenantId, merchTax, "61091000", 1200);
            insertTaxRule(tenantId, shipTax, "996812", 1800);
            insertTaxRule(tenantId, codTax, "998599", 1800);
            insertZone(tenantId, shipTax, codTax);
            return null;
        });
        return new SeedFixture(jrsVar);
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

    private void insertZone(UUID tenantId, UUID shipTax, UUID codTax) {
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
                                "Bengaluru",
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

    private long addItemToCart(StoreFixture store, ShopperSessionFixture shopper, UUID variantId, int qty)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", variantId, "quantity", qty, "selections", List.of())))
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
                        .sql("SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid LIMIT 1")
                        .param("tid", store.tenantId())
                        .param("oid", orderId)
                        .query(UUID.class)
                        .single());
        return new PlacedOrder(orderId, firstItemId, grandTotal);
    }

    private void confirmPrepaidOrder(UUID tenantId, UUID orderId, long grandTotalPaise) {
        OrderCaptureConfirmationOutcome outcome =
                orderConfirmationPort.confirmActiveOrRecoverLateCapture(new OrderCaptureConfirmationCommand(
                        tenantId,
                        orderId,
                        grandTotalPaise,
                        "INR",
                        UUID.randomUUID(),
                        "pay_sr_" + orderId.toString().substring(0, 8),
                        ActorType.SYSTEM,
                        "shiprocket-test",
                        "corr-sr-test"));
        assertThat(outcome).isInstanceOf(OrderCaptureConfirmationOutcome.Confirmed.class);
    }

    private UUID createDraftShipment(
            MerchantSessionFixture owner, UUID tenantId, UUID orderId, String key, UUID orderItemId, int qty)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Idempotency-Key", key)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", orderItemId, "quantity", qty))))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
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

    private long sumInvoicesForOrder(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT COALESCE(SUM(grand_total_paise), 0) FROM public.invoices "
                                + "WHERE tenant_id = :tid AND order_id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(Long.class)
                        .single());
    }

    private String operationState(UUID tenantId, UUID shipmentId, String opType) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT state FROM public.shipping_provider_operations "
                                + "WHERE tenant_id = :tid AND shipment_id = :sid AND operation_type = :ot "
                                + "ORDER BY created_at DESC LIMIT 1")
                        .param("tid", tenantId)
                        .param("sid", shipmentId)
                        .param("ot", opType)
                        .query(String.class)
                        .single());
    }

    private void setTenantStatus(UUID tenantId, String status) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenants SET status = :st WHERE id = :tid")
                    .param("st", status)
                    .param("tid", tenantId)
                    .update();
            return null;
        });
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

    private static MockHttpServletRequestBuilder merchantPut(
            MerchantSessionFixture session, UUID tenantId, String path) {
        return put(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON);
    }

    private record ConfiguredConnection(UUID id, long version) {}

    private record SeedFixture(UUID jerseyVarId) {}

    private record PlacedOrder(UUID orderId, UUID firstItemId, long grandTotalPaise) {}

    private static final class MockShiprocketServer {

        private final HttpServer server;
        private final AtomicInteger loginCalls = new AtomicInteger();
        private final AtomicInteger createAdhocCalls = new AtomicInteger();
        private final AtomicInteger nextGet401 = new AtomicInteger();
        private final AtomicInteger tokenSeq = new AtomicInteger();
        private final AtomicInteger orderIdSeq = new AtomicInteger(91000);
        private final AtomicInteger shipmentIdSeq = new AtomicInteger(81000);
        private final AtomicInteger awbSeq = new AtomicInteger(77000);
        private final AtomicLong createDelayMs = new AtomicLong();
        private final AtomicReference<JsonNode> lastCreateReq = new AtomicReference<>();
        private final Map<String, long[]> storedOrders = new java.util.concurrent.ConcurrentHashMap<>();
        private volatile boolean failLookupWith503;
        private volatile boolean timeoutCreateOnNext;
        private volatile boolean omitRemoteCreateOnTimeout;

        private MockShiprocketServer(HttpServer server) {
            this.server = server;
        }

        static MockShiprocketServer start() {
            try {
                HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                MockShiprocketServer mock = new MockShiprocketServer(httpServer);
                httpServer.createContext("/v1/external/", mock::handle);
                httpServer.setExecutor(Executors.newCachedThreadPool());
                httpServer.start();
                return mock;
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to start embedded mock Shiprocket server", ex);
            }
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void stop() {
            server.stop(0);
        }

        void reset() {
            loginCalls.set(0);
            createAdhocCalls.set(0);
            nextGet401.set(0);
            orderIdSeq.set(91000);
            shipmentIdSeq.set(81000);
            awbSeq.set(77000);
            createDelayMs.set(0L);
            lastCreateReq.set(null);
            storedOrders.clear();
            failLookupWith503 = false;
            timeoutCreateOnNext = false;
            omitRemoteCreateOnTimeout = false;
        }

        int loginCount() {
            return loginCalls.get();
        }

        int createAdhocCount() {
            return createAdhocCalls.get();
        }

        JsonNode lastCreateBody() {
            return lastCreateReq.get();
        }

        void armNextGet401() {
            nextGet401.set(1);
        }

        void armCreateTimeout(boolean persistRemoteOrder) {
            timeoutCreateOnNext = true;
            omitRemoteCreateOnTimeout = !persistRemoteOrder;
            failLookupWith503 = false;
        }

        void armCreateTimeoutWithLookupUnavailable() {
            timeoutCreateOnNext = true;
            omitRemoteCreateOnTimeout = false;
            failLookupWith503 = true;
        }

        void armCreateTimeoutWithoutRemoteCreate() {
            timeoutCreateOnNext = true;
            omitRemoteCreateOnTimeout = true;
            failLookupWith503 = true;
        }

        void clearLookupFailure() {
            failLookupWith503 = false;
        }

        void setCreateDelayMs(long delayMs) {
            createDelayMs.set(delayMs);
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getRawQuery();
            String reqBody = readBody(ex.getRequestBody());

            if ("/v1/external/auth/login".equals(path)) {
                loginCalls.incrementAndGet();
                String tok = "sr_tok_" + tokenSeq.incrementAndGet();
                sendJson(ex, 200, MAPPER.writeValueAsString(Map.of("token", tok)));
                return;
            }
            if ("GET".equalsIgnoreCase(ex.getRequestMethod()) && nextGet401.getAndSet(0) > 0) {
                sendJson(ex, 401, "{\"message\":\"Token expired\"}");
                return;
            }
            if ("/v1/external/orders/create/adhoc".equals(path)) {
                handleCreateOrder(ex, reqBody);
                return;
            }
            if ("/v1/external/orders".equals(path)) {
                handleOrdersGet(ex, query);
                return;
            }
            if ("/v1/external/courier/serviceability/".equals(path)) {
                sendJson(
                        ex,
                        200,
                        MAPPER.writeValueAsString(Map.of(
                                "data",
                                Map.of(
                                        "available_courier_companies",
                                        List.of(Map.of(
                                                "courier_company_id",
                                                29,
                                                "courier_name",
                                                "Delhivery Air",
                                                "freight_charge",
                                                72.5,
                                                "cod_charges",
                                                25.0,
                                                "estimated_delivery_days",
                                                "3"))))));
                return;
            }
            if ("/v1/external/courier/assign/awb".equals(path)) {
                String awb = "SR-AWB-" + awbSeq.incrementAndGet();
                sendJson(
                        ex,
                        200,
                        MAPPER.writeValueAsString(Map.of(
                                "awb_assign_status",
                                1,
                                "response",
                                Map.of(
                                        "data",
                                        Map.of(
                                                "awb_code",
                                                awb,
                                                "courier_company_id",
                                                29,
                                                "courier_name",
                                                "Delhivery Air")))));
                return;
            }
            if ("/v1/external/courier/generate/pickup".equals(path)) {
                sendJson(
                        ex,
                        200,
                        MAPPER.writeValueAsString(Map.of(
                                "pickup_status",
                                1,
                                "response",
                                Map.of(
                                        "pickup_scheduled_date",
                                        "2026-12-10 10:00:00",
                                        "pickup_token_number",
                                        "PKP-9901"))));
                return;
            }
            sendJson(ex, 404, "{\"message\":\"Unknown path\"}");
        }

        private void handleCreateOrder(HttpExchange ex, String reqBody) throws IOException {
            createAdhocCalls.incrementAndGet();
            JsonNode req = MAPPER.readTree(reqBody);
            lastCreateReq.set(req);
            String channelOrderId = req.path("order_id").asString();
            long delay = createDelayMs.get();
            if (delay > 0) {
                sleepQuietly(delay);
            }
            if (timeoutCreateOnNext) {
                timeoutCreateOnNext = false;
                if (!omitRemoteCreateOnTimeout) {
                    storedOrders.computeIfAbsent(channelOrderId, k ->
                            new long[] {orderIdSeq.incrementAndGet(), shipmentIdSeq.incrementAndGet()});
                }
                sleepQuietly(1300L);
                return;
            }
            long[] ids = storedOrders.computeIfAbsent(
                    channelOrderId, k -> new long[] {orderIdSeq.incrementAndGet(), shipmentIdSeq.incrementAndGet()});
            sendJson(
                    ex,
                    200,
                    MAPPER.writeValueAsString(Map.of("order_id", ids[0], "shipment_id", ids[1], "status", "NEW")));
        }

        private void handleOrdersGet(HttpExchange ex, String query) throws IOException {
            if (query != null && query.contains("per_page=1")) {
                sendJson(ex, 200, "{\"data\":[]}");
                return;
            }
            if (failLookupWith503) {
                sendJson(ex, 503, "{\"message\":\"Upstream temporarily unavailable\"}");
                return;
            }
            if (query != null) {
                for (Map.Entry<String, long[]> entry : storedOrders.entrySet()) {
                    if (query.contains(entry.getKey())) {
                        sendJson(
                                ex,
                                200,
                                MAPPER.writeValueAsString(Map.of(
                                        "data",
                                        List.of(Map.of(
                                                "id",
                                                entry.getValue()[0],
                                                "channel_order_id",
                                                entry.getKey(),
                                                "status",
                                                "NEW",
                                                "shipments",
                                                List.of(Map.of(
                                                        "id", entry.getValue()[1], "awb", "", "courier", "")))))));
                        return;
                    }
                }
            }
            sendJson(ex, 200, "{\"data\":[]}");
        }

        private static String readBody(InputStream in) throws IOException {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        }

        private static void sleepQuietly(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
