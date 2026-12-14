package com.commerceos.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.fulfilment.application.ShippingWebhookProcessingService;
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
import com.commerceos.tenancy.application.SystemRole;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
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
 * Full-stack PostgreSQL + Redis + embedded mock Shiprocket HTTP server integration tests for
 * Phase 7B.4: delivery exceptions, recovery vs RTO receipt, Phase 7C inspection handoff (no blind
 * inventory restock, no auto-refunds, independent COD ledger), safe manual fallback blocking on
 * unresolved Shiprocket leases, webhook suppression on manual fallback, RBAC, and tenant status.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class ShipmentExceptionsRtoAndFallbackIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7B4_4mK9x";
    private static final String MIGRATION_PW = "TestMig7B4_7qL2v";
    private static final String RUNTIME_PW = "TestApp7B4_9tR5w";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final OutageSimulatingShiprocketServer SHIPROCKET = OutageSimulatingShiprocketServer.start();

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
    }

    @AfterAll
    static void stopServer() {
        SHIPROCKET.stop();
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private ShippingWebhookProcessingService webhookProcessingService;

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
    void exceptionRecoveryAndRtoReceiptPreserveCodIndependenceZeroAutoRefundsAndNoBlindRestock() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("exc.rto@kitroom.in");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        UUID jerseyVarId = seedFulfilmentFixture(tenantId);

        UUID addressId = createAddress(store, shopper, "KA", "560001");

        // 1. COD Order: SHIPPED -> DELIVERY_EXCEPTION -> recover via /deliver -> COMPLETED, COD stays DUE.
        long v1 = addItemToCart(store, shopper, jerseyVarId, 1);
        PlacedOrder codOrder = placeOrder(store, shopper, addressId, v1, "COD", "exc-cod-1");
        UUID ship1 = createPackAndDispatch(owner, tenantId, codOrder, "s1");

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/exception")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("reasonCode", "CUSTOMER_UNAVAILABLE", "notes", "Door locked"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("DELIVERY_EXCEPTION"));

        // Re-attempt / deliver succeeds cleanly; COD ledger remains DUE.
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/deliver")
                        .header("Idempotency-Key", "exc-deliv-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("DELIVERED"));
        assertThat(orderStatus(tenantId, codOrder.orderId())).isEqualTo("COMPLETED");
        assertThat(codCollectionStatus(tenantId, codOrder.orderId())).isEqualTo("DUE");

        // Terminal DELIVERED cannot revert to exception or RTO.
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/exception")
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        // 2. Prepaid Order: SHIPPED -> RTO -> RETURNED_TO_ORIGIN preserves deducted stock & zero auto-refunds.
        long v2 = addItemToCart(store, shopper, jerseyVarId, 2);
        PlacedOrder prepaid = placeOrder(store, shopper, addressId, v2, "PREPAID", "exc-pre-2");
        confirmPrepaidOrder(tenantId, prepaid.orderId(), prepaid.grandTotalPaise());
        UUID ship2 = createPackAndDispatch(owner, tenantId, prepaid, "s2");
        assertStock(tenantId, jerseyVarId, 17, 0, 0);

        // Cannot jump directly SHIPPED -> RETURNED_TO_ORIGIN without entering RTO.
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/rto")
                        .content(jsonMapper.writeValueAsString(Map.of("targetState", "RETURNED_TO_ORIGIN"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/rto")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("targetState", "RTO", "reason", "Customer refused COD/delivery"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("RTO"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/rto")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("targetState", "RETURNED_TO_ORIGIN", "handoffNote", "Box intact at hub"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("RETURNED_TO_ORIGIN"));

        // Verify no blind restock, zero refunds auto-created, and Phase 7C inspection handoff timeline recorded.
        assertStock(tenantId, jerseyVarId, 17, 0, 0);
        assertThat(refundCount(tenantId)).isZero();
        RtoReturn rtoReturn = rtoReturn(tenantId, ship2);
        assertThat(rtoReturn.status()).isEqualTo("RECEIVED");
        assertThat(rtoReturn.shipmentId()).isEqualTo(ship2);
        assertThat(rtoReturn.resolutionReference()).contains("rto:" + ship2).contains(":invoice:");
        assertThat(countAuditForReturn(tenantId, rtoReturn.requestId(), "RETURN_RTO_ASSOCIATED"))
                .isEqualTo(1);
        assertThat(countOutboxForReturn(tenantId, rtoReturn.requestId(), "RETURN_RTO_ASSOCIATED.v1"))
                .isEqualTo(1);
        assertThat(countAuditForReturn(tenantId, rtoReturn.requestId(), "RETURN_RECEIVED"))
                .isEqualTo(1);
        assertThat(countOutboxForReturn(tenantId, rtoReturn.requestId(), "RETURN_RECEIVED.v1"))
                .isEqualTo(1);

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + rtoReturn.requestId() + "/inspect")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId",
                                rtoReturn.itemId(),
                                "stockLocationId",
                                stockLocationId(tenantId, jerseyVarId),
                                "restockQuantity",
                                2,
                                "quarantineQuantity",
                                0,
                                "reason",
                                "Factory inspection passed",
                                "operationKey",
                                "rto-inspect-" + ship2))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLUTION_PENDING"));
        assertStock(tenantId, jerseyVarId, 19, 0, 0);
        assertThat(refundCount(tenantId)).isZero();
        assertThat(returnResolutionCount(tenantId, rtoReturn.itemId())).isEqualTo(1);
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/tracking"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events[0].mappedState").value("RETURNED_TO_ORIGIN"))
                .andExpect(jsonPath("$.events[0].activitySummary")
                        .value(org.hamcrest.Matchers.containsString("phase7c_handoff: awaiting_return_inspection")));
    }

    @Test
    void manualFallbackBlocksWhileAmbiguousWorksDuringOutageBlocksShiprocketAndEnforcesRbacAndTenantStatus()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("fb.guard@kitroom.in");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = suite.stepUpMerchant(s.kitroomOwner());
        ShopperSessionFixture shopper = s.kitroomShopper();
        UUID jerseyVarId = seedFulfilmentFixture(tenantId);

        String whSecret = "synthetic-fb-wh-" + UUID.randomUUID();
        String connRef = configureShiprocketConnection(owner, tenantId, whSecret);

        MerchantSessionFixture finance =
                suite.enrollMfa(suite.registerAndVerifyMerchant("fb.fin@kitroom.in", "FinPass!2026A", "Finance"));
        suite.inviteAndAccept(owner, tenantId, "fb.fin@kitroom.in", SystemRole.FINANCE, List.of(), finance);

        UUID addressId = createAddress(store, shopper, "KA", "560001");
        long cartVer = addItemToCart(store, shopper, jerseyVarId, 2);
        PlacedOrder prepaid = placeOrder(store, shopper, addressId, cartVer, "PREPAID", "fb-order-1");
        confirmPrepaidOrder(tenantId, prepaid.orderId(), prepaid.grandTotalPaise());
        UUID shipId = createDraftShipment(owner, tenantId, prepaid.orderId(), "fb-ship-1", prepaid.firstItemId(), 2);

        // RBAC & cross-tenant checks on new endpoints.
        suite.mockMvc()
                .perform(merchantGet(finance, tenantId, "/api/v1/merchant/shipments/" + shipId + "/tracking"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(finance, tenantId, "/api/v1/merchant/shipments/" + shipId + "/manual-fallback")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Shiprocket outage"))))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantPost(
                                s.loomcraftOwner(),
                                s.loomcraft().tenantId(),
                                "/api/v1/merchant/shipments/" + shipId + "/manual-fallback")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Cross tenant probe"))))
                .andExpect(status().isNotFound());

        // 1. Ambiguous Shiprocket create -> MUST block manual-fallback with 409 SHIPPING_OUTCOME_UNRESOLVED.
        SHIPROCKET.armAmbiguousTimeout(true);
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/shiprocket/create")
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SHIPPING_OUTCOME_UNRESOLVED"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/manual-fallback")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Shiprocket outage"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SHIPPING_OUTCOME_UNRESOLVED"));

        // 2. Lookup confirms remote NOT created -> lease transitions to FAILED -> manual-fallback succeeds cleanly!
        SHIPROCKET.setLookupReturnsNotFound();
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/shiprocket/create")
                        .content("{}"))
                .andExpect(status().isConflict());

        // RESTRICTED tenant retains continuity for manual fallback and completion.
        setTenantStatus(tenantId, "RESTRICTED");
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/manual-fallback")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "reason",
                                "Shiprocket regional outage - switching to BlueDart",
                                "carrier",
                                "BlueDart",
                                "trackingNumber",
                                "BD-MAN-9001",
                                "trackingUrl",
                                "https://bluedart.example.test/track/BD-MAN-9001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.manualFallback").value(true))
                .andExpect(jsonPath("$.carrier").value("BlueDart"))
                .andExpect(jsonPath("$.trackingNumber").value("BD-MAN-9001"));

        // Further Shiprocket orchestration calls blocked; Phase 7A pack/dispatch/deliver completes cleanly!
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/shiprocket/create")
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/pack")
                        .header("Idempotency-Key", "fb-pack-1"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/dispatch")
                        .header("Idempotency-Key", "fb-disp-1")
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("SHIPPED"))
                .andExpect(jsonPath("$.manualFallback").value(true))
                .andExpect(jsonPath("$.invoiceNumber").isNotEmpty());

        assertStock(tenantId, jerseyVarId, 18, 0, 0);

        // Even if a Shiprocket webhook arrives matching trackingNumber, manualFallback=true ignores it!
        suite.mockMvc()
                .perform(post("/api/v1/webhooks/shipping/" + connRef)
                        .header("x-api-key", whSecret)
                        .header("X-Shiprocket-Event-Id", "evt-fb-ignore")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(Map.of(
                                "awb", "BD-MAN-9001",
                                "current_status_id", 40,
                                "current_status", "Undelivered"))))
                .andExpect(status().isOk());
        var whOutcome = webhookProcessingService.processDueEventsForTenant(tenantId, "fb-w1", 10);
        assertThat(whOutcome.processed()).isZero();
        assertThat(shipmentState(tenantId, shipId)).isEqualTo("SHIPPED");

        // SUSPENDED tenant blocks exception/rto/manual mutations.
        setTenantStatus(tenantId, "SUSPENDED");
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/exception")
                        .content("{}"))
                .andExpect(status().isForbidden());
    }

    private UUID createPackAndDispatch(MerchantSessionFixture owner, UUID tenantId, PlacedOrder order, String keyPrefix)
            throws Exception {
        UUID shipId = createDraftShipment(
                owner, tenantId, order.orderId(), keyPrefix + "-create", order.firstItemId(), order.qty());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/pack")
                        .header("Idempotency-Key", keyPrefix + "-pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipId + "/dispatch")
                        .header("Idempotency-Key", keyPrefix + "-disp")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("carrier", "BlueDart", "trackingNumber", "AWB-" + keyPrefix))))
                .andExpect(status().isOk());
        return shipId;
    }

    private String configureShiprocketConnection(MerchantSessionFixture owner, UUID tenantId, String whSecret)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(put("/api/v1/merchant/integrations/shipping")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "provider",
                                "SHIPROCKET",
                                "mode",
                                "LIVE",
                                "externalAccountId",
                                "sr_acct_fb_1",
                                "pickupLocationName",
                                "Bengaluru Main",
                                "apiEmail",
                                "fb@kitroom.in",
                                "apiPassword",
                                "synthetic-fb-pass-" + UUID.randomUUID(),
                                "webhookSecret",
                                whSecret))))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("connectionRef")
                .asString();
    }

    private UUID seedFulfilmentFixture(UUID tenantId) {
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
        return jrsVar;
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
        var itemRow = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id, ordered_qty FROM public.order_items "
                                + "WHERE tenant_id = :tid AND order_id = :oid LIMIT 1")
                        .param("tid", store.tenantId())
                        .param("oid", orderId)
                        .query((rs, n) -> Map.entry(rs.getObject(1, UUID.class), rs.getInt(2)))
                        .single());
        return new PlacedOrder(orderId, itemRow.getKey(), itemRow.getValue(), grandTotal);
    }

    private void confirmPrepaidOrder(UUID tenantId, UUID orderId, long grandTotalPaise) {
        orderConfirmationPort.confirmActiveOrRecoverLateCapture(new OrderCaptureConfirmationCommand(
                tenantId,
                orderId,
                grandTotalPaise,
                "INR",
                UUID.randomUUID(),
                "pay_fb_" + orderId.toString().substring(0, 8),
                ActorType.SYSTEM,
                "fb-test",
                "corr-fb"));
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

    private int refundCount(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.refunds WHERE tenant_id = :tid")
                        .param("tid", tenantId)
                        .query(Integer.class)
                        .single());
    }

    private RtoReturn rtoReturn(UUID tenantId, UUID shipmentId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT rr.id AS request_id, ri.id AS item_id, rr.status, rr.resolution_reference, "
                                + "ri.shipment_id FROM public.return_requests rr JOIN public.return_items ri "
                                + "ON ri.tenant_id = rr.tenant_id AND ri.return_request_id = rr.id "
                                + "WHERE rr.tenant_id = :tid AND ri.shipment_id = :sid")
                        .param("tid", tenantId)
                        .param("sid", shipmentId)
                        .query((rs, rowNum) -> new RtoReturn(
                                rs.getObject("request_id", UUID.class),
                                rs.getObject("item_id", UUID.class),
                                rs.getString("status"),
                                rs.getString("resolution_reference"),
                                rs.getObject("shipment_id", UUID.class)))
                        .single());
    }

    private UUID stockLocationId(UUID tenantId, UUID variantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT location_id FROM public.inventory_items "
                                + "WHERE tenant_id = :tid AND variant_id = :vid")
                        .param("tid", tenantId)
                        .param("vid", variantId)
                        .query(UUID.class)
                        .single());
    }

    private int returnResolutionCount(UUID tenantId, UUID returnItemId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.return_resolution_obligations "
                                + "WHERE tenant_id = :tid AND return_item_id = :itemId")
                        .param("tid", tenantId)
                        .param("itemId", returnItemId)
                        .query(Integer.class)
                        .single());
    }

    private int countAuditForReturn(UUID tenantId, UUID requestId, String action) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.audit_logs WHERE tenant_id = :tid "
                                + "AND resource = :res AND action = :act")
                        .param("tid", tenantId)
                        .param("res", "return:" + requestId)
                        .param("act", action)
                        .query(Integer.class)
                        .single());
    }

    private int countOutboxForReturn(UUID tenantId, UUID requestId, String type) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.outbox_events WHERE tenant_id = :tid "
                                + "AND aggregate_type = 'RETURN_REQUEST' AND aggregate_id = :id AND type = :type")
                        .param("tid", tenantId)
                        .param("id", requestId.toString())
                        .param("type", type)
                        .query(Integer.class)
                        .single());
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

    private record PlacedOrder(UUID orderId, UUID firstItemId, int qty, long grandTotalPaise) {}

    private record RtoReturn(UUID requestId, UUID itemId, String status, String resolutionReference, UUID shipmentId) {}

    private static final class OutageSimulatingShiprocketServer {

        private final HttpServer server;
        private volatile boolean timeoutCreate;
        private volatile boolean lookup503;

        private OutageSimulatingShiprocketServer(HttpServer server) {
            this.server = server;
        }

        static OutageSimulatingShiprocketServer start() {
            try {
                HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                OutageSimulatingShiprocketServer mock = new OutageSimulatingShiprocketServer(httpServer);
                httpServer.createContext("/v1/external/", mock::handle);
                httpServer.setExecutor(Executors.newCachedThreadPool());
                httpServer.start();
                return mock;
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to start outage mock server", ex);
            }
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void stop() {
            server.stop(0);
        }

        void reset() {
            timeoutCreate = false;
            lookup503 = false;
        }

        void armAmbiguousTimeout(boolean failLookup) {
            timeoutCreate = true;
            lookup503 = failLookup;
        }

        void setLookupReturnsNotFound() {
            lookup503 = false;
        }

        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            ex.getRequestBody().readAllBytes();
            if ("/v1/external/auth/login".equals(path)) {
                sendJson(ex, 200, MAPPER.writeValueAsString(Map.of("token", "sr_fb_tok")));
                return;
            }
            if ("/v1/external/orders/create/adhoc".equals(path) && timeoutCreate) {
                timeoutCreate = false;
                try {
                    Thread.sleep(1300L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            if ("/v1/external/orders".equals(path)) {
                if (lookup503) {
                    sendJson(ex, 503, "{\"message\":\"Outage\"}");
                } else {
                    sendJson(ex, 200, "{\"data\":[]}");
                }
                return;
            }
            sendJson(ex, 404, "{\"message\":\"Not mocked\"}");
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
