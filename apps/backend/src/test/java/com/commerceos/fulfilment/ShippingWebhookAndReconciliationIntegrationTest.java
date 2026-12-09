package com.commerceos.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.fulfilment.application.ShippingReconciliationService;
import com.commerceos.fulfilment.application.ShippingReconciliationService.ShippingReconcileCycleOutcome;
import com.commerceos.fulfilment.application.ShippingWebhookProcessingService;
import com.commerceos.fulfilment.application.ShippingWebhookProcessingService.BatchOutcome;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.application.OrderConfirmationPort;
import com.commerceos.orders.application.OrderConfirmationPort.OrderCaptureConfirmationCommand;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.tenancy.application.GstinValidator;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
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
 * Full-stack PostgreSQL + Redis + embedded Shiprocket HTTP server integration tests for Phase 7B.3:
 * raw-body webhook {@code x-api-key} authentication, 24-hour rotation grace, payload bounds,
 * deduplication and conflict detection, authoritative tracking API confirmation, monotonic state
 * progression without COD auto-settlement or premature stock restock, and durable reconciliation.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class ShippingWebhookAndReconciliationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7B3_4mK9x";
    private static final String MIGRATION_PW = "TestMig7B3_7qL2v";
    private static final String RUNTIME_PW = "TestApp7B3_9tR5w";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final MockTrackingShiprocketServer SHIPROCKET = MockTrackingShiprocketServer.start();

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
        registry.add("commerceos.shipping.webhook.max-payload-bytes", () -> "2048");
    }

    @AfterAll
    static void stopMockServer() {
        SHIPROCKET.stop();
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private ShippingWebhookProcessingService webhookProcessingService;

    @Autowired
    private ShippingReconciliationService reconciliationService;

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
    void webhookAuthRotationGraceBoundsDeduplicationAndConflictDetection() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("wh.sec@kitroom.in");
        UUID tenantId = s.kitroom().tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());

        String secretV1 = "synthetic-wh-v1-" + UUID.randomUUID();
        String secretV2 = "synthetic-wh-v2-" + UUID.randomUUID();
        ConfiguredConnection conn = putConnection(owner, tenantId, null, secretV1);
        String url = "/api/v1/webhooks/shipping/" + conn.ref();

        byte[] sampleBody = MAPPER.writeValueAsBytes(Map.of(
                "awb", "AWB-SEC-1", "shipment_id", 88001, "current_status_id", 18, "current_status", "In Transit"));

        // Reject missing/invalid x-api-key, unknown connectionRef, client X-Tenant-Id, and oversized payload.
        suite.mockMvc()
                .perform(post(url).contentType(MediaType.APPLICATION_JSON).content(sampleBody))
                .andExpect(status().isUnauthorized());
        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", "wrong-key-value")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isUnauthorized());
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/shipping/sconn_unknownref123")
                        .header("x-api-key", secretV1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", secretV1)
                        .header("X-Tenant-Id", tenantId.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));
        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", secretV1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pad\":\"" + "x".repeat(2500) + "\"}"))
                .andExpect(status().isContentTooLarge());

        // Accept with active secret v1 -> first accept, identical retry = duplicate=true, conflicting payload = 409.
        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", secretV1)
                        .header("X-Shiprocket-Event-Id", "evt-sec-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(false));

        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", secretV1)
                        .header("X-Shiprocket-Event-Id", "evt-sec-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));

        byte[] conflictingBody = MAPPER.writeValueAsBytes(Map.of(
                "awb", "AWB-SEC-1", "shipment_id", 88001, "current_status_id", 38, "current_status", "Delivered"));
        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", secretV1)
                        .header("X-Shiprocket-Event-Id", "evt-sec-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(conflictingBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // Rotate secret to v2 -> both v1 (within 24h grace window) and v2 are accepted.
        putConnection(owner, tenantId, "\"" + conn.version() + "\"", secretV2);
        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", secretV1)
                        .header("X-Shiprocket-Event-Id", "evt-grace-v1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isOk());

        // Expire previous secret grace window in DB -> v1 rejected, v2 accepted.
        expirePreviousSecretGraceWindow(tenantId, conn.id());
        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", secretV1)
                        .header("X-Shiprocket-Event-Id", "evt-expired-v1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isUnauthorized());

        // RESTRICTED tenant retains webhook continuity; SUSPENDED tenant rejects.
        setTenantStatus(tenantId, "RESTRICTED");
        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", secretV2)
                        .header("X-Shiprocket-Event-Id", "evt-restricted-v2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isOk());

        setTenantStatus(tenantId, "SUSPENDED");
        suite.mockMvc()
                .perform(post(url)
                        .header("x-api-key", secretV2)
                        .header("X-Shiprocket-Event-Id", "evt-suspended-v2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sampleBody))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_SUSPENDED"));
    }

    @Test
    void webhookRequiresApiConfirmationForDeliveryKeepsCodDueIndependentAndPreventsRegression() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("wh.cod@kitroom.in");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        SeedFixture fx = seedFulfilmentFixture(tenantId);

        String whSecret = "synthetic-wh-cod-" + UUID.randomUUID();
        ConfiguredConnection conn = putConnection(owner, tenantId, null, whSecret);

        UUID addressId = createAddress(store, shopper, "KA", "560001");
        long cartVer = addItemToCart(store, shopper, fx.jerseyVarId(), 1);
        PlacedOrder codOrder = placeOrder(store, shopper, addressId, cartVer, "COD", "wh-cod-order-1");
        UUID shipmentId =
                createDraftShipment(owner, tenantId, codOrder.orderId(), "wh-cod-ship-1", codOrder.firstItemId(), 1);

        // Register, assign AWB, pack & dispatch to SHIPPED.
        suite.mockMvc()
                .perform(
                        merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/create")
                                .content("{}"))
                .andExpect(status().isOk());
        MvcResult awbRes = suite.mockMvc()
                .perform(merchantPost(
                                owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/shiprocket/assign-awb")
                        .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode awbJson = jsonMapper.readTree(awbRes.getResponse().getContentAsString());
        String awbCode = awbJson.path("trackingNumber").asString();
        String providerShipId = awbJson.path("providerShipmentId").asString();

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/pack")
                        .header("Idempotency-Key", "wh-pack-1"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/dispatch")
                        .header("Idempotency-Key", "wh-disp-1")
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("SHIPPED"));

        // Send Delivered webhook BEFORE Shiprocket live tracking confirms Delivered -> stays SHIPPED & schedules retry!
        SHIPROCKET.setTrackingState(awbCode, 18, "In Transit");
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/shipping/" + conn.ref())
                        .header("x-api-key", whSecret)
                        .header("X-Shiprocket-Event-Id", "evt-deliv-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(Map.of(
                                "awb",
                                awbCode,
                                "shipment_id",
                                Long.parseLong(providerShipId),
                                "current_status_id",
                                38,
                                "current_status",
                                "Delivered"))))
                .andExpect(status().isOk());

        BatchOutcome firstPass = webhookProcessingService.processDueEventsForTenant(tenantId, "worker-1", 10);
        assertThat(firstPass.retried()).isEqualTo(1);
        assertThat(shipmentState(tenantId, shipmentId)).isEqualTo("SHIPPED");

        // Now Shiprocket tracking API confirms Delivered -> make retry due immediately -> applies DELIVERED +
        // COMPLETED!
        SHIPROCKET.setTrackingState(awbCode, 38, "Delivered");
        makePendingWebhooksDueImmediately(tenantId);
        BatchOutcome secondPass = webhookProcessingService.processDueEventsForTenant(tenantId, "worker-1", 10);
        assertThat(secondPass.processed()).isEqualTo(1);
        assertThat(shipmentState(tenantId, shipmentId)).isEqualTo("DELIVERED");
        assertThat(orderStatus(tenantId, codOrder.orderId())).isEqualTo("COMPLETED");
        assertThat(codCollectionStatus(tenantId, codOrder.orderId())).isEqualTo("DUE");

        // Late out-of-order In-Transit webhook must NOT regress DELIVERED!
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/shipping/" + conn.ref())
                        .header("x-api-key", whSecret)
                        .header("X-Shiprocket-Event-Id", "evt-late-transit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(Map.of(
                                "awb",
                                awbCode,
                                "shipment_id",
                                Long.parseLong(providerShipId),
                                "current_status_id",
                                18,
                                "current_status",
                                "In Transit"))))
                .andExpect(status().isOk());
        webhookProcessingService.processDueEventsForTenant(tenantId, "worker-1", 10);
        assertThat(shipmentState(tenantId, shipmentId)).isEqualTo("DELIVERED");
    }

    @Test
    void reconciliationRecoversTimeoutCreateTransitionsExceptionToRtoDeliveredAndPreservesStock() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("wh.recon@kitroom.in");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        SeedFixture fx = seedFulfilmentFixture(tenantId);

        String whSecret = "synthetic-wh-rec-" + UUID.randomUUID();
        ConfiguredConnection conn = putConnection(owner, tenantId, null, whSecret);

        UUID addressId = createAddress(store, shopper, "KA", "560001");
        long cartVer = addItemToCart(store, shopper, fx.jerseyVarId(), 2);
        PlacedOrder prepaid = placeOrder(store, shopper, addressId, cartVer, "PREPAID", "wh-recon-order");
        confirmPrepaidOrder(tenantId, prepaid.orderId(), prepaid.grandTotalPaise());
        UUID shipId =
                createDraftShipment(owner, tenantId, prepaid.orderId(), "wh-recon-ship", prepaid.firstItemId(), 2);

        // 1. Timeout ambiguity on create -> reconcileTenant recovers providerShipmentId without duplicate create!
        SHIPROCKET.armCreateTimeoutWithLookupUnavailable();
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/shiprocket/create")
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SHIPPING_OUTCOME_UNRESOLVED"));

        SHIPROCKET.clearLookupFailure();
        int createsBeforeRecon = SHIPROCKET.createAdhocCount();
        ShippingReconcileCycleOutcome createRecon = reconciliationService.reconcileTenant(tenantId, "recon-w1", 20);
        assertThat(createRecon.ambiguousOperationsResolved()).isEqualTo(1);
        assertThat(SHIPROCKET.createAdhocCount()).isEqualTo(createsBeforeRecon);

        // 2. Assign AWB, pack & dispatch -> stock 18 on_hand / 0 allocated.
        MvcResult awbRes = suite.mockMvc()
                .perform(
                        merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/shiprocket/assign-awb")
                                .content("{}"))
                .andExpect(status().isOk())
                .andReturn();
        String awbCode = jsonMapper
                .readTree(awbRes.getResponse().getContentAsString())
                .path("trackingNumber")
                .asString();
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/pack")
                        .header("Idempotency-Key", "rec-pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/dispatch")
                        .header("Idempotency-Key", "rec-disp")
                        .content("{}"))
                .andExpect(status().isOk());
        assertStock(tenantId, fx.jerseyVarId(), 18, 0, 0);

        // 3. Tracking poll -> DELIVERY_EXCEPTION (40), then RTO Initiated (17), then webhook RTO Delivered (42)!
        SHIPROCKET.setTrackingState(awbCode, 40, "Undelivered");
        ageShipmentLastSync(tenantId, shipId);
        reconciliationService.reconcileTenant(tenantId, "recon-w1", 20);
        assertThat(shipmentState(tenantId, shipId)).isEqualTo("DELIVERY_EXCEPTION");

        SHIPROCKET.setTrackingState(awbCode, 17, "RTO Initiated");
        ageShipmentLastSync(tenantId, shipId);
        reconciliationService.reconcileTenant(tenantId, "recon-w1", 20);
        assertThat(shipmentState(tenantId, shipId)).isEqualTo("RTO");

        SHIPROCKET.setTrackingState(awbCode, 42, "RTO Delivered");
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/shipping/" + conn.ref())
                        .header("x-api-key", whSecret)
                        .header("X-Shiprocket-Event-Id", "evt-rto-deliv")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(
                                Map.of("awb", awbCode, "current_status_id", 42, "current_status", "RTO Delivered"))))
                .andExpect(status().isOk());
        reconciliationService.reconcileTenant(tenantId, "recon-w1", 20);
        assertThat(shipmentState(tenantId, shipId)).isEqualTo("RETURNED_TO_ORIGIN");

        // Phase 7B rule: RTO receipt NEVER blindly restocks inventory (Phase 7C inspection owns restock).
        assertStock(tenantId, fx.jerseyVarId(), 18, 0, 0);
        assertThat(trackingEventCount(tenantId, shipId)).isGreaterThanOrEqualTo(3);
    }

    private ConfiguredConnection putConnection(
            MerchantSessionFixture owner, UUID tenantId, String ifMatch, String webhookSecret) throws Exception {
        MockHttpServletRequestBuilder req = merchantPut(owner, tenantId, "/api/v1/merchant/integrations/shipping")
                .content(jsonMapper.writeValueAsString(Map.of(
                        "provider",
                        "SHIPROCKET",
                        "mode",
                        "LIVE",
                        "externalAccountId",
                        "sr_acct_wh_1",
                        "pickupLocationName",
                        "Bengaluru Main",
                        "apiEmail",
                        "wh@kitroom.in",
                        "apiPassword",
                        "synthetic-sr-pass-" + UUID.randomUUID(),
                        "webhookSecret",
                        webhookSecret)));
        if (ifMatch != null) {
            req.header("If-Match", ifMatch);
        }
        MvcResult res = suite.mockMvc().perform(req).andExpect(status().isOk()).andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return new ConfiguredConnection(
                UUID.fromString(json.path("id").asString()),
                json.path("connectionRef").asString(),
                json.path("version").asLong());
    }

    private void expirePreviousSecretGraceWindow(UUID tenantId, UUID connId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.shipping_connections "
                            + "SET previous_webhook_secret_expires_at = now() - interval '1 hour' "
                            + "WHERE tenant_id = :tid AND id = :cid")
                    .param("tid", tenantId)
                    .param("cid", connId)
                    .update();
            return null;
        });
    }

    private void makePendingWebhooksDueImmediately(UUID tenantId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.shipping_webhook_events SET next_retry_at = now() - interval '1 second' "
                            + "WHERE tenant_id = :tid AND status = 'RECEIVED'")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
    }

    private void ageShipmentLastSync(UUID tenantId, UUID shipmentId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.shipments SET last_provider_sync_at = now() - interval '5 minutes' "
                            + "WHERE tenant_id = :tid AND id = :sid")
                    .param("tid", tenantId)
                    .param("sid", shipmentId)
                    .update();
            return null;
        });
    }

    private String shipmentState(UUID tenantId, UUID shipmentId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT state FROM public.shipments WHERE tenant_id = :tid AND id = :sid")
                        .param("tid", tenantId)
                        .param("sid", shipmentId)
                        .query(String.class)
                        .single());
    }

    private int trackingEventCount(UUID tenantId, UUID shipmentId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.shipping_tracking_events "
                                + "WHERE tenant_id = :tid AND shipment_id = :sid")
                        .param("tid", tenantId)
                        .param("sid", shipmentId)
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
        orderConfirmationPort.confirmActiveOrRecoverLateCapture(new OrderCaptureConfirmationCommand(
                tenantId,
                orderId,
                grandTotalPaise,
                "INR",
                UUID.randomUUID(),
                "pay_wh_" + orderId.toString().substring(0, 8),
                ActorType.SYSTEM,
                "shiprocket-wh-test",
                "corr-wh"));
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

    private record ConfiguredConnection(UUID id, String ref, long version) {}

    private record SeedFixture(UUID jerseyVarId) {}

    private record PlacedOrder(UUID orderId, UUID firstItemId, long grandTotalPaise) {}

    private static final class MockTrackingShiprocketServer {

        private final HttpServer server;
        private final AtomicInteger createAdhocCalls = new AtomicInteger();
        private final AtomicInteger orderSeq = new AtomicInteger(95000);
        private final AtomicInteger shipSeq = new AtomicInteger(85000);
        private final AtomicInteger awbSeq = new AtomicInteger(77100);
        private final Map<String, long[]> storedOrders = new ConcurrentHashMap<>();
        private final Map<String, TrackState> trackingByAwb = new ConcurrentHashMap<>();
        private volatile boolean timeoutCreateOnNext;
        private volatile boolean failLookupWith503;

        private record TrackState(int statusCode, String rawStatus) {}

        private MockTrackingShiprocketServer(HttpServer server) {
            this.server = server;
        }

        static MockTrackingShiprocketServer start() {
            try {
                HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                MockTrackingShiprocketServer mock = new MockTrackingShiprocketServer(httpServer);
                httpServer.createContext("/v1/external/", mock::handle);
                httpServer.setExecutor(Executors.newCachedThreadPool());
                httpServer.start();
                return mock;
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to start mock Shiprocket server", ex);
            }
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void stop() {
            server.stop(0);
        }

        void reset() {
            createAdhocCalls.set(0);
            orderSeq.set(95000);
            shipSeq.set(85000);
            awbSeq.set(77100);
            storedOrders.clear();
            trackingByAwb.clear();
            timeoutCreateOnNext = false;
            failLookupWith503 = false;
        }

        int createAdhocCount() {
            return createAdhocCalls.get();
        }

        void armCreateTimeoutWithLookupUnavailable() {
            timeoutCreateOnNext = true;
            failLookupWith503 = true;
        }

        void clearLookupFailure() {
            failLookupWith503 = false;
        }

        void setTrackingState(String awb, int statusCode, String rawStatus) {
            trackingByAwb.put(awb, new TrackState(statusCode, rawStatus));
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getRawQuery();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            if ("/v1/external/auth/login".equals(path)) {
                sendJson(ex, 200, MAPPER.writeValueAsString(Map.of("token", "sr_wh_tok_1")));
                return;
            }
            if ("/v1/external/orders/create/adhoc".equals(path)) {
                handleCreate(ex, body);
                return;
            }
            if ("/v1/external/orders".equals(path)) {
                handleOrdersGet(ex, query);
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
            if (path.startsWith("/v1/external/courier/track/awb/")) {
                String awb = path.substring("/v1/external/courier/track/awb/".length());
                TrackState st = trackingByAwb.getOrDefault(awb, new TrackState(18, "In Transit"));
                sendJson(
                        ex,
                        200,
                        MAPPER.writeValueAsString(Map.of(
                                "tracking_data",
                                Map.of(
                                        "track_status",
                                        1,
                                        "track_url",
                                        "https://shiprocket.co/tracking/" + awb,
                                        "shipment_track",
                                        List.of(Map.of(
                                                "awb_code",
                                                awb,
                                                "shipment_status_id",
                                                st.statusCode(),
                                                "current_status",
                                                st.rawStatus()))))));
                return;
            }
            sendJson(ex, 404, "{\"message\":\"Unknown path\"}");
        }

        private void handleCreate(HttpExchange ex, String body) throws IOException {
            createAdhocCalls.incrementAndGet();
            String chOrderId = MAPPER.readTree(body).path("order_id").asString();
            long[] ids = storedOrders.computeIfAbsent(
                    chOrderId, k -> new long[] {orderSeq.incrementAndGet(), shipSeq.incrementAndGet()});
            if (timeoutCreateOnNext) {
                timeoutCreateOnNext = false;
                try {
                    Thread.sleep(1300L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            sendJson(
                    ex,
                    200,
                    MAPPER.writeValueAsString(Map.of("order_id", ids[0], "shipment_id", ids[1], "status", "NEW")));
        }

        private void handleOrdersGet(HttpExchange ex, String query) throws IOException {
            if (failLookupWith503) {
                sendJson(ex, 503, "{\"message\":\"Lookup unavailable\"}");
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
                                                List.of(Map.of("id", entry.getValue()[1])))))));
                        return;
                    }
                }
            }
            sendJson(ex, 200, "{\"data\":[]}");
        }

        private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        }
    }
}
