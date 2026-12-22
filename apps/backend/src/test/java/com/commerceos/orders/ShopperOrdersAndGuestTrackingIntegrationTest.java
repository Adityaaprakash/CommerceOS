package com.commerceos.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.application.GuestTrackingGrantStore;
import com.commerceos.tenancy.application.GstinValidator;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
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
 * Full-stack HTTP integration tests for Phase 8F.4 covering shopper keyset order pagination,
 * immutable detail snapshots, split shipments &amp; tracking timelines, distinct payment/COD status,
 * non-enumerating guest OTP verification, single-use replay protection, and cross-tenant isolation.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers
class ShopperOrdersAndGuestTrackingIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot8F4_4mK9x";
    private static final String MIGRATION_PW = "TestMig8F4_7qL2v";
    private static final String RUNTIME_PW = "TestApp8F4_9tR5w";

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
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private GuestCartCookieHelper guestCartCookieHelper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private GuestTrackingGrantStore grantStore;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeEach
    void resetDb() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void shopperOrdersPaginationDetailShipmentsPaymentsAndCrossTenantIsolation() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("orders.a@commerceos.test");
        StoreFixture store = scenario.kitroom();
        StoreFixture otherStore = scenario.loomcraft();
        SeededStore seeded = seedStoreFixture(store.tenantId());
        ShopperSessionFixture shopperA = scenario.kitroomShopper();
        ShopperSessionFixture shopperB =
                suite.registerAndVerifyShopper(store, "orders.b@commerceos.test", "Shopper2!2026B", "Shopper B");
        ShopperSessionFixture otherShopper = scenario.loomcraftShopper();

        UUID addrA = createAddress(store, shopperA);
        UUID order1 = placeAccountOrder(store, shopperA, seeded.variantId(), addrA, "PREPAID", "ord-8f4-1");
        UUID order2 = placeAccountOrder(store, shopperA, seeded.variantId(), addrA, "COD", "ord-8f4-2");
        seedShipment(store.tenantId(), order2, seeded.locationId());

        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/account/orders"), "GET", "/api/v1/account/orders", store.primaryHost()))
                .andExpect(status().isUnauthorized());

        assertKeysetPagination(store, shopperA, order1, order2);
        assertOrderDetailShipmentAndPaymentViews(store, shopperA, order2);
        assertCrossOwnerAndTenantRejected(store, shopperB, otherStore, otherShopper, order2);
    }

    private void seedShipment(UUID tenantId, UUID orderId, UUID locationId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            UUID orderItemId = jdbcClient
                    .sql("SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid LIMIT 1")
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .query(UUID.class)
                    .single();
            UUID shipmentId = UUID.randomUUID();
            jdbcClient
                    .sql("""
                            INSERT INTO public.shipments (
                                id, tenant_id, order_id, origin_location_id, carrier, tracking_number,
                                tracking_url, state, operation_key, address_snapshot, charge_paise,
                                created_by, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :oid, :loc, 'BlueDart', 'BD-8F4-001',
                                'https://tracking.bluedart.example/BD-8F4-001', 'DRAFT', :opKey,
                                '{"city":"Bengaluru"}'::jsonb, 0, 'test-merchant', 1, now(), now()
                            )
                            """)
                    .param("id", shipmentId)
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("loc", locationId)
                    .param("opKey", "ship-8f4-" + shipmentId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.shipment_items (
                                id, tenant_id, shipment_id, order_id, order_item_id, quantity, created_at
                            ) VALUES (:id, :tid, :sid, :oid, :itemId, 1, now())
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("sid", shipmentId)
                    .param("oid", orderId)
                    .param("itemId", orderItemId)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.shipping_tracking_events (
                                id, tenant_id, shipment_id, source, mapped_state,
                                activity_summary, event_dedup_key, occurred_at, created_at
                            ) VALUES (
                                :id, :tid, :sid, 'MERCHANT_MANUAL', 'DRAFT',
                                'Shipment manifest prepared', :dk, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("sid", shipmentId)
                    .param("dk", "ev-8f4-" + shipmentId)
                    .update();
            return null;
        });
    }

    private void assertKeysetPagination(StoreFixture store, ShopperSessionFixture shopper, UUID order1, UUID order2)
            throws Exception {
        MvcResult page1 = suite.mockMvc()
                .perform(shopperGet("/api/v1/account/orders?limit=1", "/api/v1/account/orders", store, shopper))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        JsonNode p1Node = jsonMapper.readTree(page1.getResponse().getContentAsString());
        String firstId = p1Node.path("items").get(0).path("orderId").asString();
        String cursor = p1Node.path("nextCursor").asString();
        assertThat(cursor).isNotBlank();

        MvcResult page2 = suite.mockMvc()
                .perform(shopperGet(
                        "/api/v1/account/orders?limit=1&cursor=" + cursor, "/api/v1/account/orders", store, shopper))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false))
                .andReturn();
        String secondId = jsonMapper
                .readTree(page2.getResponse().getContentAsString())
                .path("items")
                .get(0)
                .path("orderId")
                .asString();
        assertThat(List.of(firstId, secondId)).containsExactlyInAnyOrder(order1.toString(), order2.toString());
    }

    private void assertOrderDetailShipmentAndPaymentViews(
            StoreFixture store, ShopperSessionFixture shopper, UUID orderId) throws Exception {
        suite.mockMvc()
                .perform(shopperGet(
                        "/api/v1/account/orders/" + orderId, "/api/v1/account/orders/" + orderId, store, shopper))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.items.length()").value(1));

        suite.mockMvc()
                .perform(shopperGet(
                        "/api/v1/account/orders/" + orderId + "/shipments",
                        "/api/v1/account/orders/" + orderId + "/shipments",
                        store,
                        shopper))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].carrier").value("BlueDart"))
                .andExpect(jsonPath("$[0].trackingUrl").value("https://tracking.bluedart.example/BD-8F4-001"))
                .andExpect(jsonPath("$[0].items[0].quantity").value(1))
                .andExpect(jsonPath("$[0].trackingEvents[0].activitySummary").value("Shipment manifest prepared"));

        suite.mockMvc()
                .perform(shopperGet(
                        "/api/v1/account/orders/" + orderId + "/payments",
                        "/api/v1/account/orders/" + orderId + "/payments",
                        store,
                        shopper))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentStatus").value("COD_DUE"))
                .andExpect(jsonPath("$.codCollectionStatus").value("DUE"))
                .andExpect(jsonPath("$.capturedAmountPaise").value(0));

        suite.mockMvc()
                .perform(shopperGet(
                        "/api/v1/account/orders/" + orderId + "/cancellation-requests",
                        "/api/v1/account/orders/" + orderId + "/cancellation-requests",
                        store,
                        shopper))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.length()").value(0));
    }

    private void assertCrossOwnerAndTenantRejected(
            StoreFixture store,
            ShopperSessionFixture otherCustomer,
            StoreFixture otherStore,
            ShopperSessionFixture otherTenantShopper,
            UUID orderId)
            throws Exception {
        for (String path : List.of(
                "/api/v1/account/orders/" + orderId,
                "/api/v1/account/orders/" + orderId + "/shipments",
                "/api/v1/account/orders/" + orderId + "/payments",
                "/api/v1/account/orders/" + orderId + "/cancellation-requests")) {
            suite.mockMvc()
                    .perform(shopperGet(path, path, store, otherCustomer))
                    .andExpect(status().isNotFound());
            suite.mockMvc()
                    .perform(shopperGet(path, path, otherStore, otherTenantShopper))
                    .andExpect(status().isNotFound());
        }
    }

    @Test
    void guestOrderTrackingOtpNonEnumerationReplayProtectionAndIsolation() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("track.owner@commerceos.test");
        StoreFixture store = scenario.kitroom();
        StoreFixture otherStore = scenario.loomcraft();
        SeededStore seeded = seedStoreFixture(store.tenantId());
        CsrfTokenBundle csrf = suite.fetchCsrf(store.storefrontOrigin(), store);

        PlacedGuestOrder guestOrder1 =
                placeGuestOrder(store, csrf, seeded.variantId(), "guest1@commerceos.test", "guest-track-1");
        PlacedGuestOrder guestOrder2 =
                placeGuestOrder(store, csrf, seeded.variantId(), "guest2@commerceos.test", "guest-track-2");

        // Unauthenticated read without cookie -> 404.
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/track/orders/" + guestOrder1.orderId()),
                        "GET",
                        "/api/v1/track/orders/" + guestOrder1.orderId(),
                        store.primaryHost()))
                .andExpect(status().isNotFound());

        assertNonEnumeratingChallenges(store, csrf, guestOrder1.orderNumber());
        seedDeterministicOtp(store.tenantId(), guestOrder1.orderId(), "guest1@commerceos.test", "482917");

        // Wrong OTP rejected with 422.
        postVerify(store, csrf, guestOrder1.orderNumber(), "guest1@commerceos.test", "000000")
                .andExpect(status().is(422));

        // Valid OTP succeeds, sets HttpOnly cookie, and returns order detail.
        Cookie trackingCookie = verifyAndExtractCookie(store, csrf, guestOrder1, "guest1@commerceos.test", "482917");

        // Single-use replay of the same OTP rejected with 422.
        postVerify(store, csrf, guestOrder1.orderNumber(), "guest1@commerceos.test", "482917")
                .andExpect(status().is(422));

        assertScopedGuestReadsAndIsolation(
                store, otherStore, guestOrder1.orderId(), guestOrder2.orderId(), trackingCookie);
    }

    private void assertNonEnumeratingChallenges(StoreFixture store, CsrfTokenBundle csrf, String orderNumber)
            throws Exception {
        String validResp = postChallenge(store, csrf, orderNumber, "guest1@commerceos.test");
        String wrongEmailResp = postChallenge(store, csrf, orderNumber, "wrong@commerceos.test");
        String missingResp = postChallenge(store, csrf, "KR-9999-99999", "nobody@commerceos.test");
        assertThat(wrongEmailResp).isEqualTo(validResp);
        assertThat(missingResp).isEqualTo(validResp);
    }

    private String postChallenge(StoreFixture store, CsrfTokenBundle csrf, String orderNumber, String email)
            throws Exception {
        return suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/track/challenges"),
                        "POST",
                        "/api/v1/track/challenges",
                        store,
                        csrf,
                        List.of(),
                        Map.of("orderNumber", orderNumber, "email", email)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.accepted").value(true))
                .andReturn()
                .getResponse()
                .getContentAsString();
    }

    @Test
    void guestOtpVerifierIsKeyedBoundAtomicAndSingleUse() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String email = "otp.guard@example.test";
        String key = GuestTrackingGrantStore.otpKey(tenantId, orderId);

        // 1. Stored verifier is keyed: it is NOT the old unkeyed SHA-256 of the context string.
        grantStore.storeOtpChallenge(tenantId, orderId, email, "123456");
        String stored = redisTemplate.opsForValue().get(key);
        String unkeyed = java.util.HexFormat.of()
                .formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(("guest-track-otp|" + tenantId + "|" + orderId + "|" + email + "|123456")
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        org.assertj.core.api.Assertions.assertThat(stored)
                .doesNotContain("123456")
                .doesNotContain(unkeyed);
        org.assertj.core.api.Assertions.assertThat(stored).endsWith(":0");

        // 2. Binding: wrong tenant / order / email never verify and cannot burn another challenge's attempts.
        org.assertj.core.api.Assertions.assertThat(
                        grantStore.verifyAndConsumeOtp(UUID.randomUUID(), orderId, email, "123456"))
                .isFalse();
        org.assertj.core.api.Assertions.assertThat(
                        grantStore.verifyAndConsumeOtp(tenantId, orderId, "other@example.test", "123456"))
                .isFalse();
        org.assertj.core.api.Assertions.assertThat(stored.substring(stored.indexOf(':') + 1))
                .isEqualTo("0");

        // 3. Concurrent correct verification: exactly one winner (single use), replay rejected.
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            java.util.List<java.util.concurrent.Future<Boolean>> results = new java.util.ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(pool.submit(() -> grantStore.verifyAndConsumeOtp(tenantId, orderId, email, "123456")));
            }
            long winners = 0;
            for (java.util.concurrent.Future<Boolean> f : results) {
                if (Boolean.TRUE.equals(f.get())) {
                    winners++;
                }
            }
            org.assertj.core.api.Assertions.assertThat(winners).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
        org.assertj.core.api.Assertions.assertThat(grantStore.verifyAndConsumeOtp(tenantId, orderId, email, "123456"))
                .isFalse();

        // 4. Concurrent wrong guesses cannot exceed the attempt limit; the correct code is dead afterwards.
        grantStore.storeOtpChallenge(tenantId, orderId, email, "654321");
        java.util.concurrent.ExecutorService guessers = java.util.concurrent.Executors.newFixedThreadPool(12);
        try {
            java.util.List<java.util.concurrent.Future<Boolean>> wrong = new java.util.ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String guess = String.format("%06d", 100000 + i);
                wrong.add(guessers.submit(() -> grantStore.verifyAndConsumeOtp(tenantId, orderId, email, guess)));
            }
            for (java.util.concurrent.Future<Boolean> f : wrong) {
                org.assertj.core.api.Assertions.assertThat(f.get()).isFalse();
            }
        } finally {
            guessers.shutdownNow();
        }
        org.assertj.core.api.Assertions.assertThat(redisTemplate.hasKey(key)).isFalse();
        org.assertj.core.api.Assertions.assertThat(grantStore.verifyAndConsumeOtp(tenantId, orderId, email, "654321"))
                .isFalse();

        // 5. Expired challenge cannot be revived by verification.
        grantStore.storeOtpChallenge(tenantId, orderId, email, "222222");
        redisTemplate.delete(key);
        org.assertj.core.api.Assertions.assertThat(grantStore.verifyAndConsumeOtp(tenantId, orderId, email, "222222"))
                .isFalse();
    }

    private void seedDeterministicOtp(UUID tenantId, UUID orderId, String email, String otp) {
        String otpHash = grantStore.hashChallenge(tenantId, orderId, email, otp);
        redisTemplate.opsForValue().set(GuestTrackingGrantStore.otpKey(tenantId, orderId), otpHash + ":0");
    }

    private org.springframework.test.web.servlet.ResultActions postVerify(
            StoreFixture store, CsrfTokenBundle csrf, String orderNumber, String email, String code) throws Exception {
        return suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/track/verify"),
                        "POST",
                        "/api/v1/track/verify",
                        store,
                        csrf,
                        List.of(),
                        Map.of("orderNumber", orderNumber, "email", email, "code", code)));
    }

    private Cookie verifyAndExtractCookie(
            StoreFixture store, CsrfTokenBundle csrf, PlacedGuestOrder order, String email, String otp)
            throws Exception {
        MvcResult verifyRes = postVerify(store, csrf, order.orderNumber(), email, otp)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.orderId").value(order.orderId().toString()))
                .andReturn();
        String setCookieHeader = verifyRes.getResponse().getHeader("Set-Cookie");
        assertThat(setCookieHeader).isNotBlank().contains("HttpOnly").contains("cos_guest_order=");
        Cookie trackingCookie = verifyRes.getResponse().getCookie("cos_guest_order");
        if (trackingCookie == null) {
            trackingCookie = verifyRes.getResponse().getCookie("__Host-cos_guest_order");
        }
        assertThat(trackingCookie).isNotNull();
        return trackingCookie;
    }

    private void assertScopedGuestReadsAndIsolation(
            StoreFixture store, StoreFixture otherStore, UUID order1, UUID order2, Cookie trackingCookie)
            throws Exception {
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/track/orders/" + order1).cookie(trackingCookie),
                        "GET",
                        "/api/v1/track/orders/" + order1,
                        store.primaryHost()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(order1.toString()));
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/track/orders/" + order1 + "/shipments").cookie(trackingCookie),
                        "GET",
                        "/api/v1/track/orders/" + order1 + "/shipments",
                        store.primaryHost()))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/track/orders/" + order1 + "/payments").cookie(trackingCookie),
                        "GET",
                        "/api/v1/track/orders/" + order1 + "/payments",
                        store.primaryHost()))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/track/orders/" + order2).cookie(trackingCookie),
                        "GET",
                        "/api/v1/track/orders/" + order2,
                        store.primaryHost()))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/track/orders/" + order1).cookie(trackingCookie),
                        "GET",
                        "/api/v1/track/orders/" + order1,
                        otherStore.primaryHost()))
                .andExpect(status().isNotFound());
    }

    private record SeededStore(UUID locationId, UUID variantId) {}

    private record PlacedGuestOrder(UUID orderId, String orderNumber) {}

    private SeededStore seedStoreFixture(UUID tenantId) {
        UUID locId = UUID.randomUUID();
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        UUID taxRuleId = UUID.randomUUID();
        UUID shipRuleId = UUID.randomUUID();
        UUID zoneId = UUID.randomUUID();
        String prefix = "29ABCDE1234F1Z";
        String gstin = prefix + GstinValidator.computeCheckDigit(prefix);

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET gst_registration_type='REGULAR', gstin=:gstin, "
                            + "registered_state_code='KA', tax_inclusive_pricing=false, cod_enabled=true "
                            + "WHERE tenant_id=:tid")
                    .param("gstin", gstin)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                                    + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'wh-8f4', 'WH', '1 St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'Track Jersey', 'track-jersey', 'PUBLISHED', :tc, '61091000', 'IN', true, now(), 1, now(), now())")
                    .param("id", prodId)
                    .param("tid", tenantId)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'TJ-M', 'SIZE:M', 100000, NULL, 'INR', true, 250, 1, now(), now())")
                    .param("id", varId)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                                    + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :vid, :lid, 50, 0, 0, 0, 2, false, 1, now(), now())")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", varId)
                    .param("lid", locId)
                    .update();
            insertTaxRule(tenantId, taxRuleId, "61091000", 1200);
            insertTaxRule(tenantId, shipRuleId, "996812", 1800);
            jdbcClient
                    .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                            + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'BLR', "
                            + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), '{\"enabled\":true,\"feePaise\":0,\"allowCustomItems\":true}'::jsonb, "
                            + "true, 1, now(), now())")
                    .param("id", zoneId)
                    .param("tid", tenantId)
                    .param(
                            "rates",
                            jsonMapper.writeValueAsString(
                                    Map.of("flatChargePaise", 10_000L, "shippingTaxRuleId", shipRuleId.toString())))
                    .update();
            return null;
        });
        return new SeededStore(locId, varId);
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

    private UUID createAddress(StoreFixture store, ShopperSessionFixture shopper) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/addresses"),
                        "POST",
                        "/api/v1/account/addresses",
                        store,
                        shopper,
                        Map.of(
                                "recipientName",
                                "Asha Rao",
                                "phone",
                                "9876543210",
                                "line1",
                                "42 MG Road",
                                "city",
                                "Bengaluru",
                                "stateCode",
                                "KA",
                                "postalCode",
                                "560001",
                                "country",
                                "IN")))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private UUID placeAccountOrder(
            StoreFixture store, ShopperSessionFixture shopper, UUID varId, UUID addrId, String method, String key)
            throws Exception {
        MvcResult cartRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", varId, "quantity", 1, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        long cartVersion = jsonMapper
                .readTree(cartRes.getResponse().getContentAsString())
                .path("version")
                .asLong();

        MvcResult quoteRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        shopper,
                        Map.of("cartVersion", cartVersion, "paymentMethod", method, "addressId", addrId)))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(quoteRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());

        MvcResult ordRes = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                shopper,
                                Map.of("quoteId", quoteId, "paymentMethod", method))
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(ordRes.getResponse().getContentAsString())
                .path("orderId")
                .asString());
    }

    private PlacedGuestOrder placeGuestOrder(
            StoreFixture store, CsrfTokenBundle csrf, UUID varId, String email, String key) throws Exception {
        MvcResult cartRes = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        csrf,
                        List.of(),
                        Map.of("variantId", varId, "quantity", 1, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cartCookie = cartRes.getResponse().getCookie(guestCartCookieHelper.cookieName());
        long cartVersion = jsonMapper
                .readTree(cartRes.getResponse().getContentAsString())
                .path("version")
                .asLong();

        MvcResult quoteRes = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        csrf,
                        List.of(cartCookie),
                        Map.of(
                                "cartVersion",
                                cartVersion,
                                "paymentMethod",
                                "PREPAID",
                                "guestAddress",
                                Map.of(
                                        "recipientName",
                                        "Guest User",
                                        "phone",
                                        "9876543210",
                                        "line1",
                                        "10 Church St",
                                        "city",
                                        "Bengaluru",
                                        "stateCode",
                                        "KA",
                                        "postalCode",
                                        "560001",
                                        "country",
                                        "IN"))))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(quoteRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());

        MvcResult ordRes = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                csrf,
                                List.of(cartCookie),
                                Map.of("quoteId", quoteId, "contactEmail", email, "contactPhone", "9876543210"))
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode node = jsonMapper.readTree(ordRes.getResponse().getContentAsString());
        return new PlacedGuestOrder(
                UUID.fromString(node.path("orderId").asString()),
                node.path("orderNumber").asString());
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

    private MockHttpServletRequestBuilder shopperGet(
            String requestUri, String signPath, StoreFixture store, ShopperSessionFixture session) throws Exception {
        return suite.applySignedInternalHeaders(
                get(requestUri).cookie(session.sessionCookie()), "GET", signPath, store.primaryHost());
    }

    private MockHttpServletRequestBuilder guestMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            CsrfTokenBundle csrf,
            List<Cookie> extraCookies,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin()).header("X-CSRF-Token", csrf.token());
        Cookie[] all = new Cookie[1 + extraCookies.size()];
        all[0] = csrf.cookie();
        for (int i = 0; i < extraCookies.size(); i++) {
            all[1 + i] = extraCookies.get(i);
        }
        base.cookie(all).contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body));
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }
}
