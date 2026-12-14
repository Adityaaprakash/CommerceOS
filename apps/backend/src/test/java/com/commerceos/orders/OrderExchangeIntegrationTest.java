package com.commerceos.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * Real PostgreSQL + Redis + S3 integration tests for Phase 7C.3: equal-price exchanges, zero-total
 * replacement orders with fresh base + OPTION_COMPONENT allocation, stock-unavailable refund
 * fallback, undispatched replacement cancellation rollback, RBAC/IDOR, RESTRICTED tenant
 * continuity, and CountDownLatch concurrency invariants.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class OrderExchangeIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7C3_4mK9x";
    private static final String MIGRATION_PW = "TestMig7C3_7qL2v";
    private static final String RUNTIME_PW = "TestApp7C3_9tR5w";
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
        registry.add("commerceos.checkout.quote-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.guest-token-hmac-secret", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.payments.master-key", IsolationTestSupport::randomSecretBase64);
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
    private JdbcClient jdbcClient;

    @Autowired
    private OrderConfirmationPort orderConfirmationPort;

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeEach
    void resetDb() throws Exception {
        String s3Endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        IsolationTestSupport.ensurePrivateBucketsExist(
                s3Endpoint, S3_ACCESS, S3_SECRET, QUARANTINE_BUCKET, MEDIA_BUCKET);
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void equalPriceExchangeCreatesReplacementOrderReservesComponentsFulfillsAtZeroAndKeepsOriginalImmutable()
            throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("exch.happy@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ExchangeFixture f = seedExchangeFixture(tenantId, 10, 10);
        UUID addressId = createAddress(store, shopper, "KA", "560001");

        long cartVer = addItemToCart(
                store,
                shopper,
                f.jerseyMediumVarId(),
                1,
                List.of(Map.of("addonId", f.numAddonId(), "inputValue", "07"), Map.of("addonId", f.patchAddonId())));
        PlacedOrder original = placeAndDeliverPrepaidOrder(store, owner, shopper, addressId, cartVer, "exch-h1");
        assertStock(tenantId, f.jerseyMediumVarId(), 9, 0, 0, 0);
        assertStock(tenantId, f.patchVarId(), 9, 0, 0, 0);

        InspectedReturn ret = requestApproveReceiveAndInspect(
                store,
                owner,
                shopper,
                f.locationId(),
                original.orderId(),
                original.firstItemId(),
                "DEFECTIVE",
                "EXCHANGE",
                1,
                0,
                1,
                "exch-h1-ret");
        assertStock(tenantId, f.jerseyMediumVarId(), 9, 0, 0, 1);

        String exchangePath = "/api/v1/account/returns/" + ret.requestId() + "/exchange";
        Map<String, Object> reqBody = Map.of(
                "returnItemId", ret.returnItemId(),
                "targetVariantId", f.jerseyLargeVarId(),
                "quantity", 1);
        MvcResult exRes = suite.mockMvc()
                .perform(shopperMutate(post(exchangePath), "POST", exchangePath, store, shopper, reqBody)
                        .header("Idempotency-Key", "exch-create-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REPLACEMENT_CREATED"))
                .andExpect(jsonPath("$.replacementOrderId").isNotEmpty())
                .andExpect(jsonPath("$.fallbackRecommended").value(false))
                .andReturn();
        JsonNode exJson = jsonMapper.readTree(exRes.getResponse().getContentAsString());
        UUID exchangeId = UUID.fromString(exJson.path("id").asString());
        UUID replacementOrderId =
                UUID.fromString(exJson.path("replacementOrderId").asString());

        // Idempotent replay vs mismatched payload conflict
        suite.mockMvc()
                .perform(shopperMutate(post(exchangePath), "POST", exchangePath, store, shopper, reqBody)
                        .header("Idempotency-Key", "exch-create-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true))
                .andExpect(jsonPath("$.replacementOrderId").value(replacementOrderId.toString()));
        suite.mockMvc()
                .perform(shopperMutate(
                                post(exchangePath),
                                "POST",
                                exchangePath,
                                store,
                                shopper,
                                Map.of("returnItemId", ret.returnItemId(), "targetVariantId", f.jerseyMediumVarId()))
                        .header("Idempotency-Key", "exch-create-1"))
                .andExpect(status().isConflict());

        // Replacement order + fresh stock + original immutability invariants
        assertThat(orderStatus(tenantId, replacementOrderId)).isEqualTo("CONFIRMED");
        assertThat(orderGrandTotal(tenantId, replacementOrderId)).isZero();
        assertThat(orderParentId(tenantId, replacementOrderId)).isEqualTo(original.orderId());
        assertThat(itemReplacementQty(tenantId, original.firstItemId())).isEqualTo(1);
        assertThat(itemVariantId(tenantId, original.firstItemId())).isEqualTo(f.jerseyMediumVarId());
        assertThat(obligationStatus(tenantId, ret.returnItemId())).isEqualTo("EXCHANGE_CREATED");
        assertThat(returnStatus(tenantId, ret.requestId())).isEqualTo("RESOLVED");
        assertStock(tenantId, f.jerseyLargeVarId(), 10, 0, 1, 0);
        assertStock(tenantId, f.patchVarId(), 9, 0, 1, 0);
        assertStock(tenantId, f.jerseyMediumVarId(), 9, 0, 0, 1);

        // Fulfil, dispatch, and deliver the zero-total replacement order
        UUID repItemId = loadSingleOrderItemId(tenantId, replacementOrderId);
        UUID repShip = createPackDispatchAndDeliver(owner, tenantId, replacementOrderId, repItemId, "exch-rep-ship");
        assertThat(repShip).isNotNull();
        assertStock(tenantId, f.jerseyLargeVarId(), 9, 0, 0, 0);
        assertStock(tenantId, f.patchVarId(), 8, 0, 0, 0);
        assertThat(orderStatus(tenantId, replacementOrderId)).isEqualTo("COMPLETED");
        assertThat(countZeroInvoicesForOrder(tenantId, replacementOrderId)).isEqualTo(1);
        assertThat(obligationStatus(tenantId, ret.returnItemId())).isEqualTo("RESOLVED");
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/exchanges/" + exchangeId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    void exchangeRejectsUnequalPriceAndTransitionsOutOfStockToRefundFallbackWithoutOrphans() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("exch.fallback@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ExchangeFixture f = seedExchangeFixture(tenantId, 1, 10);
        UUID addressId = createAddress(store, shopper, "KA", "560001");

        long cartVer = addItemToCart(store, shopper, f.jerseyMediumVarId(), 1, List.of());
        PlacedOrder delivered = placeAndDeliverPrepaidOrder(store, owner, shopper, addressId, cartVer, "exch-fb1");
        InspectedReturn ret = requestApproveReceiveAndInspect(
                store,
                owner,
                shopper,
                f.locationId(),
                delivered.orderId(),
                delivered.firstItemId(),
                "CHANGE_OF_MIND",
                "EXCHANGE",
                1,
                1,
                0,
                "exch-fb1-ret");

        // Returned restocked unit sits in medium variant; large variant has 0 fresh stock and is not boosted by it.
        jdbcClientUpdateInventoryZeroAvailable(tenantId, f.jerseyLargeVarId());

        // Unequal price variant (shorts 50000 vs jersey 100000) rejected cleanly
        String merchExPath = "/api/v1/merchant/returns/" + ret.requestId() + "/exchange";
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, merchExPath)
                        .header("Idempotency-Key", "exch-unequal-1")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("returnItemId", ret.returnItemId(), "targetVariantId", f.shortsVarId()))))
                .andExpect(status().isConflict());
        assertThat(tenantRowCount(tenantId, "exchanges")).isZero();
        assertThat(obligationStatus(tenantId, ret.returnItemId())).isEqualTo("PENDING");

        // Out-of-stock target triggers clean STOCK_UNAVAILABLE_REFUND_FALLBACK without orphan orders/reservations
        MvcResult fallbackRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, merchExPath)
                        .header("Idempotency-Key", "exch-oos-1")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("returnItemId", ret.returnItemId(), "targetVariantId", f.jerseyLargeVarId()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("STOCK_UNAVAILABLE_REFUND_FALLBACK"))
                .andExpect(jsonPath("$.fallbackRecommended").value(true))
                .andExpect(jsonPath("$.refundFallbackPending").value(true))
                .andExpect(jsonPath("$.replacementOrderId").isEmpty())
                .andReturn();
        assertThat(fallbackRes.getResponse().getContentAsString()).contains("Insufficient available inventory");
        assertThat(tenantRowCount(tenantId, "orders")).isEqualTo(1);
        assertThat(obligationStatus(tenantId, ret.returnItemId())).isEqualTo("REFUND_FALLBACK_PENDING");
        assertThat(itemReplacementQty(tenantId, delivered.firstItemId())).isZero();
    }

    @Test
    void cancellationOfUndispatchedReplacementOrderIsolationRestrictedModeAndConcurrencyInvariantsHold()
            throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("exch.conc@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = scenario.kitroomOwner();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ExchangeFixture f = seedExchangeFixture(tenantId, 1, 10);
        UUID addressId = createAddress(store, shopper, "KA", "560001");

        long cartVer = addItemToCart(store, shopper, f.jerseyMediumVarId(), 1, List.of());
        PlacedOrder delivered = placeAndDeliverPrepaidOrder(store, owner, shopper, addressId, cartVer, "exch-c1");
        InspectedReturn ret = requestApproveReceiveAndInspect(
                store,
                owner,
                shopper,
                f.locationId(),
                delivered.orderId(),
                delivered.firstItemId(),
                "DAMAGED",
                "EXCHANGE",
                1,
                0,
                1,
                "exch-c1-ret");

        // Cross-tenant & cross-shopper IDOR rejection
        String shopperPath = "/api/v1/account/returns/" + ret.requestId() + "/exchange";
        Map<String, Object> body = Map.of("returnItemId", ret.returnItemId(), "targetVariantId", f.jerseyLargeVarId());
        suite.mockMvc()
                .perform(shopperMutate(post(shopperPath), "POST", shopperPath, store, scenario.loomcraftShopper(), body)
                        .header("Idempotency-Key", "idor-1"))
                .andExpect(status().is4xxClientError());
        suite.mockMvc()
                .perform(merchantGet(scenario.loomcraftOwner(), tenantId, "/api/v1/merchant/exchanges"))
                .andExpect(status().isForbidden());

        // Concurrency race: two threads try distinct keys for the same return item concurrently -> 1 wins, 1 conflicts
        List<Integer> raceStatuses = runConcurrent(() -> List.of(
                (Callable<Integer>) () -> suite.mockMvc()
                        .perform(shopperMutate(post(shopperPath), "POST", shopperPath, store, shopper, body)
                                .header("Idempotency-Key", "exch-race-a"))
                        .andReturn()
                        .getResponse()
                        .getStatus(),
                (Callable<Integer>) () -> suite.mockMvc()
                        .perform(shopperMutate(post(shopperPath), "POST", shopperPath, store, shopper, body)
                                .header("Idempotency-Key", "exch-race-b"))
                        .andReturn()
                        .getResponse()
                        .getStatus()));
        assertThat(raceStatuses).containsExactlyInAnyOrder(200, 409);
        assertThat(tenantRowCount(tenantId, "exchanges")).isEqualTo(1);
        assertThat(itemReplacementQty(tenantId, delivered.firstItemId())).isEqualTo(1);
        assertStock(tenantId, f.jerseyLargeVarId(), 1, 0, 1, 0);

        UUID replacementOrderId = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT replacement_order_id FROM public.exchanges WHERE tenant_id = :tid")
                        .param("tid", tenantId)
                        .query(UUID.class)
                        .single());

        // Cancel undispatched replacement order -> releases allocated stock & obligation cleanly with 0 bogus refunds
        String cancelPath = "/api/v1/account/orders/" + replacementOrderId + "/cancellation-requests";
        suite.mockMvc()
                .perform(shopperMutate(
                                post(cancelPath),
                                "POST",
                                cancelPath,
                                store,
                                shopper,
                                Map.of("reason", "Cancel replacement before packing"))
                        .header("Idempotency-Key", "cancel-rep-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderStatus").value("CANCELLED"));
        assertThat(orderStatus(tenantId, replacementOrderId)).isEqualTo("CANCELLED");
        assertStock(tenantId, f.jerseyLargeVarId(), 1, 0, 0, 0);
        assertThat(refundCount(tenantId, replacementOrderId)).isZero();
        assertThat(itemReplacementQty(tenantId, delivered.firstItemId())).isZero();
        assertThat(obligationStatus(tenantId, ret.returnItemId())).isEqualTo("PENDING");
        assertThat(returnStatus(tenantId, ret.requestId())).isEqualTo("RESOLUTION_PENDING");

        // RESTRICTED tenant continuity still permits merchant replacement exchange on the restored obligation
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenants SET status = 'RESTRICTED' WHERE id = :tid")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        String merchExPath = "/api/v1/merchant/returns/" + ret.requestId() + "/exchange";
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, merchExPath)
                        .header("Idempotency-Key", "exch-restricted-1")
                        .content(jsonMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REPLACEMENT_CREATED"));
        assertStock(tenantId, f.jerseyLargeVarId(), 1, 0, 1, 0);
        suite.mockMvc()
                .perform(shopperMutate(
                                get("/api/v1/account/returns/orders/" + delivered.orderId() + "/exchanges"),
                                "GET",
                                "/api/v1/account/returns/orders/" + delivered.orderId() + "/exchanges",
                                store,
                                shopper,
                                null)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    private ExchangeFixture seedExchangeFixture(UUID tenantId, int largeInitialQty, int patchInitialQty) {
        UUID locId = UUID.randomUUID();
        UUID jrsProd = UUID.randomUUID();
        UUID jrsMed = UUID.randomUUID();
        UUID jrsLg = UUID.randomUUID();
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
            insertProduct(tenantId, jrsProd, "home-jrs");
            insertVariant(tenantId, jrsProd, jrsMed, "JRS-HOME-M", "SIZE:M", 100_000L, locId, 10);
            insertVariant(tenantId, jrsProd, jrsLg, "JRS-HOME-L", "SIZE:L", 100_000L, locId, largeInitialQty);
            insertProduct(tenantId, shProd, "away-shrt");
            insertVariant(tenantId, shProd, shVar, "SHRT-AWAY-M", "SIZE:M", 50_000L, locId, 10);
            insertProduct(tenantId, patchProd, "ucl-ptc");
            insertVariant(tenantId, patchProd, patchVar, "PTC-UCL-1", "DEFAULT", 5_000L, locId, patchInitialQty);
            insertAddon(tenantId, jrsProd, numAddon, "player_num", "NUMBER", 5_000L, null, 1);
            insertAddon(tenantId, jrsProd, patchAddon, "ucl_patch", "OPTION_COMPONENT", 15_000L, patchVar, 2);
            insertTaxRule(tenantId, merchTax, "61091000", 1200);
            insertTaxRule(tenantId, shipTax, "996812", 1800);
            insertTaxRule(tenantId, codTax, "998599", 1800);
            insertZones(tenantId, shipTax, codTax);
            return null;
        });
        return new ExchangeFixture(jrsMed, jrsLg, shVar, patchVar, numAddon, patchAddon, locId);
    }

    private void insertProduct(UUID tenantId, UUID prodId, String slug) {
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
    }

    private void insertVariant(
            UUID tenantId,
            UUID prodId,
            UUID varId,
            String sku,
            String sig,
            long pricePaise,
            UUID locId,
            int initialStock) {
        jdbcClient
                .sql("INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                        + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, :pid, :sku, :sig, :price, NULL, 'INR', true, 250, 1, now(), now())")
                .param("id", varId)
                .param("tid", tenantId)
                .param("pid", prodId)
                .param("sku", sku)
                .param("sig", sig)
                .param("price", pricePaise)
                .update();
        jdbcClient
                .sql("INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                        + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                        + "VALUES (:id, :tid, :vid, :lid, :qty, 0, 0, 0, 2, false, 1, now(), now())")
                .param("id", UUID.randomUUID())
                .param("tid", tenantId)
                .param("vid", varId)
                .param("lid", locId)
                .param("qty", initialStock)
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
    }

    private UUID createAddress(StoreFixture store, ShopperSessionFixture shopper, String stateCode, String pin)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/addresses"),
                        "POST",
                        "/api/v1/account/addresses",
                        store,
                        shopper,
                        Map.of(
                                "recipientName", "Exchange Shopper",
                                "phone", "+919876543210",
                                "line1", "10 Residency Rd",
                                "city", "Bengaluru",
                                "stateCode", stateCode,
                                "postalCode", pin,
                                "country", "IN")))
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

    private PlacedOrder placeAndDeliverPrepaidOrder(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            UUID addressId,
            long cartVer,
            String key)
            throws Exception {
        UUID tenantId = store.tenantId();
        MvcResult qRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        shopper,
                        Map.of("cartVersion", cartVer, "paymentMethod", "PREPAID", "addressId", addressId)))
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
        OrderCaptureConfirmationOutcome outcome =
                orderConfirmationPort.confirmActiveOrRecoverLateCapture(new OrderCaptureConfirmationCommand(
                        tenantId,
                        orderId,
                        grandTotal,
                        "INR",
                        UUID.randomUUID(),
                        "pay_exch_" + key,
                        ActorType.SYSTEM,
                        "test:capture",
                        null));
        assertThat(outcome).isInstanceOf(OrderCaptureConfirmationOutcome.Confirmed.class);
        UUID firstItemId = loadSingleOrderItemId(tenantId, orderId);
        createPackDispatchAndDeliver(owner, tenantId, orderId, firstItemId, key + "-ship");
        return new PlacedOrder(orderId, firstItemId, grandTotal);
    }

    private UUID createPackDispatchAndDeliver(
            MerchantSessionFixture owner, UUID tenantId, UUID orderId, UUID orderItemId, String key) throws Exception {
        String createPath = "/api/v1/merchant/orders/" + orderId + "/shipments";
        MvcResult sRes = suite.mockMvc()
                .perform(merchantPost(owner, tenantId, createPath)
                        .header("Idempotency-Key", key)
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "carrier",
                                "MANUAL",
                                "items",
                                List.of(Map.of("orderItemId", orderItemId, "quantity", 1))))))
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
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/shipments/" + shipmentId + "/deliver"))
                .andExpect(status().isOk());
        return shipmentId;
    }

    private InspectedReturn requestApproveReceiveAndInspect(
            StoreFixture store,
            MerchantSessionFixture owner,
            ShopperSessionFixture shopper,
            UUID locationId,
            UUID orderId,
            UUID orderItemId,
            String reason,
            String resolution,
            int totalQty,
            int restockQty,
            int quarantineQty,
            String prefix)
            throws Exception {
        UUID tenantId = store.tenantId();
        String reqPath = "/api/v1/account/returns/orders/" + orderId;
        MvcResult created = suite.mockMvc()
                .perform(shopperMutate(
                                post(reqPath),
                                "POST",
                                reqPath,
                                store,
                                shopper,
                                Map.of(
                                        "reason", reason,
                                        "requestedResolution", resolution,
                                        "items", List.of(Map.of("orderItemId", orderItemId, "quantity", totalQty))))
                        .header("Idempotency-Key", prefix + "-req"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode reqJson = jsonMapper.readTree(created.getResponse().getContentAsString());
        UUID requestId = UUID.fromString(reqJson.path("id").asString());
        UUID returnItemId =
                UUID.fromString(reqJson.path("items").get(0).path("id").asString());

        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + requestId + "/approve")
                        .content(jsonMapper.writeValueAsString(Map.of("reason", "Approved for exchange"))))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + requestId + "/receive")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId", returnItemId,
                                "stockLocationId", locationId,
                                "quantity", totalQty,
                                "operationKey", prefix + "-rcpt"))))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(owner, tenantId, "/api/v1/merchant/returns/" + requestId + "/inspect")
                        .content(jsonMapper.writeValueAsString(Map.of(
                                "returnItemId", returnItemId,
                                "stockLocationId", locationId,
                                "restockQuantity", restockQty,
                                "quarantineQuantity", quarantineQty,
                                "reason", "Inspected for exchange",
                                "operationKey", prefix + "-insp"))))
                .andExpect(status().isOk());
        return new InspectedReturn(requestId, returnItemId);
    }

    private void jdbcClientUpdateInventoryZeroAvailable(UUID tenantId, UUID variantId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 0, reserved = 0, allocated = 0 "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", variantId)
                    .update();
            return null;
        });
    }

    private UUID loadSingleOrderItemId(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid LIMIT 1")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(UUID.class)
                        .single());
    }

    private void assertStock(UUID tenantId, UUID variantId, int onHand, int reserved, int allocated, int quarantine) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            Map<String, Object> row = jdbcClient
                    .sql("SELECT on_hand, reserved, allocated, quarantine FROM public.inventory_items "
                            + "WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", variantId)
                    .query()
                    .singleRow();
            assertThat(((Number) row.get("on_hand")).intValue()).isEqualTo(onHand);
            assertThat(((Number) row.get("reserved")).intValue()).isEqualTo(reserved);
            assertThat(((Number) row.get("allocated")).intValue()).isEqualTo(allocated);
            assertThat(((Number) row.get("quarantine")).intValue()).isEqualTo(quarantine);
            return null;
        });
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

    private String orderStatus(UUID tenantId, UUID orderId) {
        return queryString(tenantId, "SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :id", orderId);
    }

    private long orderGrandTotal(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT grand_total_paise FROM public.orders WHERE tenant_id = :tid AND id = :id")
                        .param("tid", tenantId)
                        .param("id", orderId)
                        .query(Long.class)
                        .single());
    }

    private UUID orderParentId(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT parent_order_id FROM public.orders WHERE tenant_id = :tid AND id = :id")
                        .param("tid", tenantId)
                        .param("id", orderId)
                        .query(UUID.class)
                        .single());
    }

    private int itemReplacementQty(UUID tenantId, UUID itemId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT replacement_qty FROM public.order_items WHERE tenant_id = :tid AND id = :id")
                        .param("tid", tenantId)
                        .param("id", itemId)
                        .query(Integer.class)
                        .single());
    }

    private UUID itemVariantId(UUID tenantId, UUID itemId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT variant_id FROM public.order_items WHERE tenant_id = :tid AND id = :id")
                        .param("tid", tenantId)
                        .param("id", itemId)
                        .query(UUID.class)
                        .single());
    }

    private String obligationStatus(UUID tenantId, UUID returnItemId) {
        return queryString(
                tenantId,
                "SELECT status FROM public.return_resolution_obligations WHERE tenant_id = :tid AND return_item_id = :id",
                returnItemId);
    }

    private String returnStatus(UUID tenantId, UUID requestId) {
        return queryString(
                tenantId, "SELECT status FROM public.return_requests WHERE tenant_id = :tid AND id = :id", requestId);
    }

    private int countZeroInvoicesForOrder(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.invoices WHERE tenant_id = :tid "
                                + "AND order_id = :id AND grand_total_paise = 0")
                        .param("tid", tenantId)
                        .param("id", orderId)
                        .query(Integer.class)
                        .single());
    }

    private int refundCount(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.refunds WHERE tenant_id = :tid AND order_id = :id")
                        .param("tid", tenantId)
                        .param("id", orderId)
                        .query(Integer.class)
                        .single());
    }

    private String queryString(UUID tenantId, String sql, UUID id) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql(sql)
                        .param("tid", tenantId)
                        .param("id", id)
                        .query(String.class)
                        .single());
    }

    private List<Integer> runConcurrent(java.util.function.Supplier<List<Callable<Integer>>> tasksSupplier)
            throws Exception {
        List<Callable<Integer>> tasks = tasksSupplier.get();
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<Integer> outcomes = new ArrayList<>(futures.size());
            for (Future<Integer> future : futures) {
                outcomes.add(future.get(30, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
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
                .cookie(session.sessionCookie());
        if (body != null) {
            base.contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body));
        }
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

    private record ExchangeFixture(
            UUID jerseyMediumVarId,
            UUID jerseyLargeVarId,
            UUID shortsVarId,
            UUID patchVarId,
            UUID numAddonId,
            UUID patchAddonId,
            UUID locationId) {}

    private record PlacedOrder(UUID orderId, UUID firstItemId, long grandTotalPaise) {}

    private record InspectedReturn(UUID requestId, UUID returnItemId) {}
}
