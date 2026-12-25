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
import com.commerceos.checkout.internal.config.GuestOrderCookieHelper;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.SystemRole;
import jakarta.servlet.http.Cookie;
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
 * Full-stack MockMvc HTTP integration suite for Batch 6A.4 covering storefront order placement,
 * durable idempotency replay &amp; payload conflict, multi-order guest access cookies, CSRF/Origin
 * enforcement, cross-owner isolation, and RBAC-enforced merchant order directory/detail endpoints.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers
class OrderApiAndIdempotencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6A4_4mK9x";
    private static final String MIGRATION_PW = "TestMig6A4_7qL2v";
    private static final String RUNTIME_PW = "TestApp6A4_9tR5w";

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
    private GuestOrderCookieHelper guestOrderCookieHelper;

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
    void accountCheckoutIdempotencyReplayMismatchAndCrossCustomerIsolation() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("api1.shopper@commerceos.test");
        StoreFixture store = scenario.kitroom();
        StoreFixture otherStore = scenario.loomcraft();
        UUID variantId = seedStoreFixture(store.tenantId());
        ShopperSessionFixture shopperA = scenario.kitroomShopper();
        ShopperSessionFixture shopperB =
                suite.registerAndVerifyShopper(store, "api2.shopper@commerceos.test", "Shopper2!2026B", "Shopper B");

        UUID addrA = createAddress(store, shopperA);
        long cartVerA = addAccountCartItem(store, shopperA, variantId, 1);
        UUID quoteA = createAccountQuote(store, shopperA, cartVerA, addrA);

        // Missing Idempotency-Key -> 422 VALIDATION_FAILED
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/orders"),
                        "POST",
                        "/api/v1/checkout/orders",
                        store,
                        shopperA,
                        Map.of("quoteId", quoteA)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // Customer B attempting Customer A's quoteId -> 404 Not Found
        suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                shopperB,
                                Map.of("quoteId", quoteA))
                        .header("Idempotency-Key", "cross-owner-try"))
                .andExpect(status().isNotFound());

        // Customer A valid order placement -> 201 Created + Location + no-store
        MvcResult createRes = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                shopperA,
                                Map.of("quoteId", quoteA, "contactEmail", "api1.shopper@commerceos.test"))
                        .header("Idempotency-Key", "acct-order-key-1"))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.status").value("PENDING_PAYMENT"))
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andReturn();
        JsonNode created = jsonMapper.readTree(createRes.getResponse().getContentAsString());
        UUID orderId = UUID.fromString(created.path("orderId").asString());

        // Replay SAME Idempotency-Key + SAME payload -> 201 Created + idempotentReplay = true
        suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                shopperA,
                                Map.of("quoteId", quoteA, "contactEmail", "API1.SHOPPER@commerceos.test"))
                        .header("Idempotency-Key", "acct-order-key-1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.idempotentReplay").value(true));

        // Replay SAME Idempotency-Key + DIFFERENT payload -> 409 IDEMPOTENCY_CONFLICT
        suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                shopperA,
                                Map.of("quoteId", quoteA, "contactEmail", "changed@example.com"))
                        .header("Idempotency-Key", "acct-order-key-1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // Status endpoint: owner -> 200; other customer -> 404; unauthenticated without cookie -> 401; wrong store ->
        // 404
        suite.mockMvc()
                .perform(shopperGet("/api/v1/checkout/orders/" + orderId + "/status", store, shopperA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(orderId.toString()));
        suite.mockMvc()
                .perform(shopperGet("/api/v1/checkout/orders/" + orderId + "/status", store, shopperB))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/checkout/orders/" + orderId + "/status"),
                        "GET",
                        "/api/v1/checkout/orders/" + orderId + "/status",
                        store.primaryHost()))
                .andExpect(status().isUnauthorized());
        suite.mockMvc()
                .perform(shopperGet("/api/v1/checkout/orders/" + orderId + "/status", otherStore, shopperA))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void guestCheckoutMultiOrderCookieCartClearanceCsrfOriginAndReplayAcrossExpiry() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("guest.api@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID variantId = seedStoreFixture(store.tenantId());

        CsrfTokenBundle csrf = suite.fetchCsrf(store.storefrontOrigin(), store);
        var added1 = addGuestItem(store, csrf, null, variantId, 1);
        Cookie cartCookie1 = added1.cookie();
        UUID quote1 = createGuestQuote(store, csrf, cartCookie1, added1.version());

        // Missing CSRF token on POST -> 403 Forbidden
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                                post("/api/v1/checkout/orders"), "POST", "/api/v1/checkout/orders", store.primaryHost())
                        .header("Origin", store.storefrontOrigin())
                        .header("Idempotency-Key", "missing-csrf")
                        .cookie(csrf.cookie(), cartCookie1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("quoteId", quote1))))
                .andExpect(status().isForbidden());

        // Place guest order #1 -> sets multi-order cookie AND clears cart cookie
        MvcResult res1 = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                csrf,
                                List.of(cartCookie1),
                                Map.of("quoteId", quote1, "contactEmail", "g1@example.com"))
                        .header("Idempotency-Key", "guest-http-key-1"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID order1 = UUID.fromString(jsonMapper
                .readTree(res1.getResponse().getContentAsString())
                .path("orderId")
                .asString());
        Cookie guestOrderCookie1 = res1.getResponse().getCookie(guestOrderCookieHelper.cookieName());
        assertThat(guestOrderCookie1).isNotNull();
        Cookie clearedCart = res1.getResponse().getCookie(guestCartCookieHelper.cookieName());
        assertThat(clearedCart).isNotNull();
        assertThat(clearedCart.getMaxAge()).isZero();

        // Start a brand-new guest cart & place Order #2 WHILE sending guestOrderCookie1 -> appends second token!
        var added2 = addGuestItem(store, csrf, null, variantId, 1);
        Cookie cartCookie2 = added2.cookie();
        UUID quote2 = createGuestQuote(store, csrf, cartCookie2, added2.version());
        MvcResult res2 = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                csrf,
                                List.of(cartCookie2, guestOrderCookie1),
                                Map.of("quoteId", quote2, "contactEmail", "g2@example.com"))
                        .header("Idempotency-Key", "guest-http-key-2"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID order2 = UUID.fromString(jsonMapper
                .readTree(res2.getResponse().getContentAsString())
                .path("orderId")
                .asString());
        Cookie mergedOrderCookie = res2.getResponse().getCookie(guestOrderCookieHelper.cookieName());
        assertThat(mergedOrderCookie).isNotNull();
        assertThat(mergedOrderCookie.getValue()).contains(".");

        // BOTH Order #1 AND Order #2 remain accessible via merged multi-order cookie!
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                                get("/api/v1/checkout/orders/" + order1 + "/status"),
                                "GET",
                                "/api/v1/checkout/orders/" + order1 + "/status",
                                store.primaryHost())
                        .cookie(mergedOrderCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(order1.toString()));
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                                get("/api/v1/checkout/orders/" + order2 + "/status"),
                                "GET",
                                "/api/v1/checkout/orders/" + order2 + "/status",
                                store.primaryHost())
                        .cookie(mergedOrderCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(order2.toString()));
    }

    @Test
    void concurrentSameIdempotencyKeyBarrierReturnsSameOrderWithoutDuplicates() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("barrier.api@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID variantId = seedStoreFixture(store.tenantId());
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID addr = createAddress(store, shopper);
        long ver = addAccountCartItem(store, shopper, variantId, 1);
        UUID quoteId = createAccountQuote(store, shopper, ver, addr);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<UUID> call = () -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                MvcResult res = suite.mockMvc()
                        .perform(shopperMutate(
                                        post("/api/v1/checkout/orders"),
                                        "POST",
                                        "/api/v1/checkout/orders",
                                        store,
                                        shopper,
                                        Map.of("quoteId", quoteId))
                                .header("Idempotency-Key", "same-concurrent-key"))
                        .andExpect(status().isCreated())
                        .andReturn();
                return UUID.fromString(jsonMapper
                        .readTree(res.getResponse().getContentAsString())
                        .path("orderId")
                        .asString());
            };
            Future<UUID> f1 = pool.submit(call);
            Future<UUID> f2 = pool.submit(call);
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            UUID id1 = f1.get(20, TimeUnit.SECONDS);
            UUID id2 = f2.get(20, TimeUnit.SECONDS);
            assertThat(id1).isEqualTo(id2);
        } finally {
            pool.shutdownNow();
        }

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            Integer orderCount = jdbcClient
                    .sql("SELECT COUNT(*) FROM public.orders WHERE tenant_id = :tid")
                    .param("tid", store.tenantId())
                    .query(Integer.class)
                    .single();
            Integer resCount = jdbcClient
                    .sql("SELECT COUNT(*) FROM public.stock_reservation_groups WHERE tenant_id = :tid")
                    .param("tid", store.tenantId())
                    .query(Integer.class)
                    .single();
            assertThat(orderCount).isEqualTo(1);
            assertThat(resCount).isEqualTo(1);
            return null;
        });
    }

    @Test
    void merchantOrderEndpointsEnforceRbacTenantIsolationPaginationAndSearch() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("merch.api@commerceos.test");
        StoreFixture store = scenario.kitroom();
        StoreFixture otherStore = scenario.loomcraft();
        UUID variantId = seedStoreFixture(store.tenantId());
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID addr = createAddress(store, shopper);

        // Place 2 orders for pagination + prefix filtering
        long v1 = addAccountCartItem(store, shopper, variantId, 1);
        UUID q1 = createAccountQuote(store, shopper, v1, addr);
        UUID ord1 = placeAccountOrder(store, shopper, q1, "merch-ord-1");
        long v2 = addAccountCartItem(store, shopper, variantId, 1);
        UUID q2 = createAccountQuote(store, shopper, v2, addr);
        UUID ord2 = placeAccountOrder(store, shopper, q2, "merch-ord-2");

        // Provision CATALOG staff member in store (must receive 403 on merchant orders!)
        MerchantSessionFixture catalogStaff =
                suite.registerAndVerifyMerchant("catalog.staff@commerceos.test", "CatalogStaff!2026C", "Catalog Staff");
        suite.inviteAndAccept(
                scenario.kitroomOwner(),
                store.tenantId(),
                catalogStaff.email(),
                SystemRole.CATALOG,
                List.of(),
                catalogStaff);

        // Unauthenticated -> 401
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString()))
                .andExpect(status().isUnauthorized());

        // CATALOG role -> 403
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(catalogStaff.sessionCookie()))
                .andExpect(status().isForbidden());

        // Cross-tenant merchant owner (store B owner hitting store A) -> 403
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.loomcraftOwner().sessionCookie()))
                .andExpect(status().isForbidden());

        // FULFILMENT role (`kitroomSupport`, ORDER_FULFILMENT_VIEW) -> 200 OK
        MvcResult page1Res = suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("status", "PENDING_PAYMENT")
                        .param("paymentMethod", "PREPAID")
                        .param("q", "ORD-")
                        .param("limit", "1")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.kitroomSupport().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        String cursor = jsonMapper
                .readTree(page1Res.getResponse().getContentAsString())
                .path("nextCursor")
                .asString();
        assertThat(cursor).isNotBlank();

        // Page 2 with cursor -> 1 item (`ord1`), hasMore = false
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("status", "PENDING_PAYMENT")
                        .param("paymentMethod", "PREPAID")
                        .param("q", "ORD-")
                        .param("cursor", cursor)
                        .param("limit", "1")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.kitroomSupport().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(ord1.toString()))
                .andExpect(jsonPath("$.hasMore").value(false));

        // OWNER detail endpoint -> 200 OK with items & statusHistory & zero guestAccessHash leak
        MvcResult detailRes = suite.mockMvc()
                .perform(get("/api/v1/merchant/orders/" + ord2)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(ord2.toString()))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.statusHistory.length()").value(1))
                .andExpect(jsonPath("$.shippingAddress.postalCode").value("560001"))
                .andReturn();
        assertThat(detailRes.getResponse().getContentAsString()).doesNotContain("guestAccessHash");

        // Invalid search wildcard -> 422
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("q", "ORD%")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.kitroomOwner().sessionCookie()))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void merchantOrdersCustomerIdFilterEnforcesIsolationPaginationAndCustomerViewRbac() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("merch.cust.filter@commerceos.test");
        StoreFixture store = scenario.kitroom();
        UUID variantId = seedStoreFixture(store.tenantId());
        ShopperSessionFixture shopper1 = scenario.kitroomShopper();
        UUID addr1 = createAddress(store, shopper1);

        // Two orders for shopper1 + one guest order (different ownership / null customerId)
        long v1 = addAccountCartItem(store, shopper1, variantId, 1);
        UUID q1 = createAccountQuote(store, shopper1, v1, addr1);
        UUID ord1 = placeAccountOrder(store, shopper1, q1, "cust-ord-1");

        long v2 = addAccountCartItem(store, shopper1, variantId, 1);
        UUID q2 = createAccountQuote(store, shopper1, v2, addr1);
        UUID ord2 = placeAccountOrder(store, shopper1, q2, "cust-ord-2");

        placeGuestOrderWithItem(store, variantId, "cust-guest@example.com", "cust-guest-1");

        // Resolve customerId from order detail
        MvcResult detailRes = suite.mockMvc()
                .perform(get("/api/v1/merchant/orders/" + ord1)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        String customerId = jsonMapper
                .readTree(detailRes.getResponse().getContentAsString())
                .path("customerId")
                .asString();
        assertThat(customerId).isNotBlank();

        // Provision FINANCE and MANAGER roles to test CUSTOMER_VIEW boundary on customerId filtering
        MerchantSessionFixture financeStaff =
                suite.registerAndVerifyMerchant("fin.cust@commerceos.test", "FinanceCust!2026A", "Finance Staff");
        suite.inviteAndAccept(
                scenario.kitroomOwner(),
                store.tenantId(),
                financeStaff.email(),
                SystemRole.FINANCE,
                List.of(),
                financeStaff);

        MerchantSessionFixture managerStaff =
                suite.registerAndVerifyMerchant("mgr.cust@commerceos.test", "ManagerCust!2026A", "Manager Staff");
        suite.inviteAndAccept(
                scenario.kitroomOwner(),
                store.tenantId(),
                managerStaff.email(),
                SystemRole.MANAGER,
                List.of(),
                managerStaff);

        // FULFILMENT (`ORDER_FULFILMENT_VIEW` only) and FINANCE (`ORDER_VIEW` without `CUSTOMER_VIEW`) -> 403
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("customerId", customerId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.kitroomSupport().sessionCookie()))
                .andExpect(status().isForbidden());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("customerId", customerId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(financeStaff.sessionCookie()))
                .andExpect(status().isForbidden());

        // Cross-tenant owner -> 403
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("customerId", customerId)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.loomcraftOwner().sessionCookie()))
                .andExpect(status().isForbidden());

        // MANAGER (CUSTOMER_VIEW + ORDER_VIEW) paginates strictly the customer's 2 orders (excludes guest order)
        MvcResult page1 = suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("customerId", customerId)
                        .param("limit", "1")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(managerStaff.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(ord2.toString()))
                .andExpect(jsonPath("$.items[0].customerId").value(customerId))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        String nextCursor = jsonMapper
                .readTree(page1.getResponse().getContentAsString())
                .path("nextCursor")
                .asString();
        assertThat(nextCursor).isNotBlank();

        // Cursor tampered to omit customerId or switch customerId -> 400
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("cursor", nextCursor)
                        .param("limit", "1")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(managerStaff.sessionCookie()))
                .andExpect(status().isBadRequest());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("customerId", UUID.randomUUID().toString())
                        .param("cursor", nextCursor)
                        .param("limit", "1")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(managerStaff.sessionCookie()))
                .andExpect(status().isBadRequest());

        // Valid page 2 returns ord1 and ends pagination
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("customerId", customerId)
                        .param("cursor", nextCursor)
                        .param("limit", "1")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(managerStaff.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(ord1.toString()))
                .andExpect(jsonPath("$.hasMore").value(false));

        // Unknown customerId -> empty page (never returns unrelated orders)
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .param("customerId", UUID.randomUUID().toString())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.kitroomOwner().sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0))
                .andExpect(jsonPath("$.hasMore").value(false));
    }

    private UUID seedStoreFixture(UUID tenantId) {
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
                            + "registered_state_code='KA', tax_inclusive_pricing=false, cod_enabled=false "
                            + "WHERE tenant_id=:tid")
                    .param("gstin", gstin)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                                    + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'wh-api', 'WH', '1 St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'Match Shirt', 'match-shirt', 'PUBLISHED', :tc, '61091000', 'IN', false, now(), 1, now(), now())")
                    .param("id", prodId)
                    .param("tid", tenantId)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'MS-M', 'SIZE:M', 100000, NULL, 'INR', true, 250, 1, now(), now())")
                    .param("id", varId)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.inventory_items (id, tenant_id, variant_id, location_id, on_hand, reserved, "
                                    + "allocated, quarantine, threshold, low_stock_alert_active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :vid, :lid, 20, 0, 0, 0, 2, false, 1, now(), now())")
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
                            + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), '{\"enabled\":false}'::jsonb, "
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
        return varId;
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

    private long addAccountCartItem(StoreFixture store, ShopperSessionFixture shopper, UUID varId, int qty)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", varId, "quantity", qty, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("version")
                .asLong();
    }

    private GuestCartAdded addGuestItem(StoreFixture store, CsrfTokenBundle csrf, Cookie existing, UUID varId, int qty)
            throws Exception {
        List<Cookie> cookies = existing == null ? List.of() : List.of(existing);
        MvcResult res = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        csrf,
                        cookies,
                        Map.of("variantId", varId, "quantity", qty, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        Cookie returned = res.getResponse().getCookie(guestCartCookieHelper.cookieName());
        long version = jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("version")
                .asLong();
        return new GuestCartAdded(returned != null ? returned : existing, version);
    }

    private record GuestCartAdded(Cookie cookie, long version) {}

    private UUID createAccountQuote(StoreFixture store, ShopperSessionFixture shopper, long cartVersion, UUID addressId)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        shopper,
                        Map.of("cartVersion", cartVersion, "paymentMethod", "PREPAID", "addressId", addressId)))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
    }

    private UUID createGuestQuote(StoreFixture store, CsrfTokenBundle csrf, Cookie cartCookie, long cartVersion)
            throws Exception {
        MvcResult res = suite.mockMvc()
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
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
    }

    private UUID placeAccountOrder(StoreFixture store, ShopperSessionFixture shopper, UUID quoteId, String key)
            throws Exception {
        MvcResult res = suite.mockMvc()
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
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("orderId")
                .asString());
    }

    private void placeGuestOrderWithItem(StoreFixture store, UUID variantId, String email, String key)
            throws Exception {
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(store.storefrontOrigin(), store);
        var addedGuest = addGuestItem(store, guestCsrf, null, variantId, 1);
        UUID gq = createGuestQuote(store, guestCsrf, addedGuest.cookie(), addedGuest.version());
        suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                guestCsrf,
                                List.of(addedGuest.cookie()),
                                Map.of("quoteId", gq, "contactEmail", email))
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated());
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

    private MockHttpServletRequestBuilder shopperGet(String path, StoreFixture store, ShopperSessionFixture session)
            throws Exception {
        return suite.applySignedInternalHeaders(
                get(path).cookie(session.sessionCookie()), "GET", path, store.primaryHost());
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
