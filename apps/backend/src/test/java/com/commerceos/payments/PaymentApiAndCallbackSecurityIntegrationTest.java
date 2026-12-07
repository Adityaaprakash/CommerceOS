package com.commerceos.payments;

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
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.config.GuestOrderCookieHelper;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.payments.application.PaymentProviderPort.ProviderPaymentSummary;
import com.commerceos.payments.internal.gateway.FakePaymentProviderAdapter;
import com.commerceos.tenancy.application.GstinValidator;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
 * Full-stack MockMvc HTTP and security integration tests for Batch 6B.4 covering merchant
 * credential configuration/RBAC/step-up/ETag/redaction, checkout payment initiation and
 * verification HTTP endpoints, CSRF/Origin checks, ownership isolation, authorized-vs-captured
 * gateway semantics without premature order confirmation, rate limiting, and open-redirect-safe
 * {@code 303 See Other} callbacks.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class PaymentApiAndCallbackSecurityIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6B4_4mK9x";
    private static final String MIGRATION_PW = "TestMig6B4_7qL2v";
    private static final String RUNTIME_PW = "TestApp6B4_9tR5w";
    private static final String TEST_KEY_ID = "rzp_test_ApiKey1234";
    private static final String LIVE_KEY_ID = "rzp_live_ApiKey1234";
    private static final String TEST_KEY_SECRET = "synthetic-test-key-" + UUID.randomUUID();
    private static final String TEST_WEBHOOK_SECRET = "synthetic-whsec-" + UUID.randomUUID();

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
        registry.add("commerceos.payments.fake-adapter-enabled", () -> "true");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private IsolationTestSupport.MutableIsolationClock clock;

    @Autowired
    private GuestCartCookieHelper guestCartCookieHelper;

    @Autowired
    private GuestOrderCookieHelper guestOrderCookieHelper;

    @Autowired
    private FakePaymentProviderAdapter fakeAdapter;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @BeforeEach
    void resetDb() throws Exception {
        fakeAdapter.reset();
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void merchantPaymentEndpointsRbacStepUpETagAndSecretRedaction() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("payapi1.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        MerchantSessionFixture owner = s.kitroomOwner();

        // Unauthenticated -> 401
        suite.mockMvc()
                .perform(get("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString()))
                .andExpect(status().isUnauthorized());

        // Shopper session hitting merchant endpoint -> 403 AUDIENCE_MISMATCH
        suite.mockMvc()
                .perform(get("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(s.kitroomShopper().sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // Non-owner / cross-tenant owner -> 403
        suite.mockMvc()
                .perform(put("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .header("X-CSRF-Token", s.kitroomSupport().csrfToken())
                        .cookie(s.kitroomSupport().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(connectionPayload(TEST_KEY_ID, TEST_KEY_SECRET))))
                .andExpect(status().isForbidden());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(s.loomcraftOwner().sessionCookie()))
                .andExpect(status().isForbidden());

        // Owner whose recent step-up MFA aged past window -> 403 MFA_STEP_UP_REQUIRED, then stepUp -> 200 OK
        clock.advance(Duration.ofMinutes(20));
        suite.mockMvc()
                .perform(put("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(connectionPayload(TEST_KEY_ID, TEST_KEY_SECRET))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        owner = suite.stepUpMerchant(owner);

        // Owner creates TEST connection -> 200 OK, ETag "1", Cache-Control: no-store, secrets never returned
        MvcResult createRes = suite.mockMvc()
                .perform(put("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(connectionPayload(TEST_KEY_ID, TEST_KEY_SECRET))))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.mode").value("TEST"))
                .andExpect(jsonPath("$.keyIdMasked").value("rzp_test_****1234"))
                .andExpect(jsonPath("$.webhookSecretConfigured").value(true))
                .andExpect(jsonPath("$.credentialVersion").value(1))
                .andReturn();
        String createBody = createRes.getResponse().getContentAsString();
        assertThat(createBody).doesNotContain(TEST_KEY_SECRET);
        assertThat(createBody).doesNotContain(TEST_WEBHOOK_SECRET);
        UUID connectionId =
                UUID.fromString(jsonMapper.readTree(createBody).path("id").asString());

        // List + get by id never leak key secrets
        MvcResult listRes = suite.mockMvc()
                .perform(get("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connections.length()").value(1))
                .andReturn();
        assertThat(listRes.getResponse().getContentAsString()).doesNotContain(TEST_KEY_SECRET);

        // Test connection -> VERIFIED, bumps version from 1 -> 2
        MvcResult testRes = suite.mockMvc()
                .perform(post("/api/v1/merchant/integrations/payments/test")
                        .param("mode", "TEST")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.validationStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.version").value(2))
                .andReturn();
        assertThat(testRes.getResponse().getContentAsString()).doesNotContain(TEST_KEY_SECRET);

        // Rotation without If-Match -> 412 PRECONDITION_FAILED
        String rotatedSecret = "synthetic-rotated-" + UUID.randomUUID();
        suite.mockMvc()
                .perform(put("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                connectionPayload("rzp_test_Rotated5678", rotatedSecret))))
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"));

        // Rotation with If-Match: "2" -> 200 OK, credentialVersion=2, version=3
        suite.mockMvc()
                .perform(put("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("If-Match", "\"2\"")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                connectionPayload("rzp_test_Rotated5678", rotatedSecret))))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"3\""))
                .andExpect(jsonPath("$.credentialVersion").value(2))
                .andExpect(jsonPath("$.keyIdMasked").value("rzp_test_****5678"));

        // Disable connection with If-Match: "3" -> 200 OK, DISABLED
        suite.mockMvc()
                .perform(post("/api/v1/merchant/integrations/payments/" + connectionId + "/disable")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("If-Match", "\"3\"")
                        .cookie(owner.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"4\""))
                .andExpect(jsonPath("$.status").value("DISABLED"));
    }

    @Test
    void checkoutInitiateAndVerifyHttpCsrfOwnershipRateLimitAndGatewayObservations() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("payapi2.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        ShopperSessionFixture shopperA = s.kitroomShopper();
        ShopperSessionFixture shopperB =
                suite.registerAndVerifyShopper(store, "payapi2b.shopper@commerceos.test", "Shopper2!2026B", "Other");
        UUID variantId = seedStoreFixture(store.tenantId());
        // Only TEST connection configured at first -> live order initiation must fail closed (409)
        configureMerchantConnection(store, s.kitroomOwner(), "TEST", TEST_KEY_ID, TEST_KEY_SECRET);

        // Account order A
        UUID addrA = createAddress(store, shopperA);
        long cartVerA = addAccountCartItem(store, shopperA, variantId, 1);
        UUID quoteA = createAccountQuote(store, shopperA, cartVerA, addrA);
        UUID orderA = placeAccountOrder(store, shopperA, quoteA, "pay-http-ord-a");

        suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders/" + orderA + "/payment-attempts"),
                                "POST",
                                "/api/v1/checkout/orders/" + orderA + "/payment-attempts",
                                store,
                                shopperA,
                                Map.of())
                        .header("Idempotency-Key", "pay-init-only-test"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_CONNECTION_UNAVAILABLE"));

        // Configure LIVE connection for live storefront orders
        configureMerchantConnection(store, s.kitroomOwner(), "LIVE", LIVE_KEY_ID, TEST_KEY_SECRET);

        // Missing CSRF -> 403 CSRF_INVALID
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/checkout/orders/" + orderA + "/payment-attempts")
                                .header("Origin", store.storefrontOrigin())
                                .header("Idempotency-Key", "pay-init-nocsrf")
                                .cookie(shopperA.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"),
                        "POST",
                        "/api/v1/checkout/orders/" + orderA + "/payment-attempts",
                        store.primaryHost()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_INVALID"));

        // Customer B trying Customer A's order -> 404 NOT_FOUND
        suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders/" + orderA + "/payment-attempts"),
                                "POST",
                                "/api/v1/checkout/orders/" + orderA + "/payment-attempts",
                                store,
                                shopperB,
                                Map.of())
                        .header("Idempotency-Key", "pay-init-cross"))
                .andExpect(status().isNotFound());

        // Customer A valid initiation -> 201 Created, no-store, secret absent
        MvcResult initRes = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders/" + orderA + "/payment-attempts"),
                                "POST",
                                "/api/v1/checkout/orders/" + orderA + "/payment-attempts",
                                store,
                                shopperA,
                                Map.of())
                        .header("Idempotency-Key", "pay-init-a1"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.state").value("PENDING"))
                .andExpect(jsonPath("$.publicKeyId").value(LIVE_KEY_ID))
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andReturn();
        String initJson = initRes.getResponse().getContentAsString();
        assertThat(initJson).doesNotContain(TEST_KEY_SECRET);
        JsonNode initNode = jsonMapper.readTree(initJson);
        UUID attemptIdA = UUID.fromString(initNode.path("attemptId").asString());
        String rzpOrderA = initNode.path("providerOrderId").asString();
        long amountA = initNode.path("expectedAmountPaise").asLong();

        // Idempotent replay same key -> 200 OK + idempotentReplay = true
        suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders/" + orderA + "/payment-attempts"),
                                "POST",
                                "/api/v1/checkout/orders/" + orderA + "/payment-attempts",
                                store,
                                shopperA,
                                Map.of())
                        .header("Idempotency-Key", "pay-init-a1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attemptId").value(attemptIdA.toString()))
                .andExpect(jsonPath("$.idempotentReplay").value(true));

        // Seed gateway payment as AUTHORIZED (not captured)
        fakeAdapter.seedProviderPayment(
                new ProviderPaymentSummary("pay_auth_a1", rzpOrderA, amountA, "INR", "authorized", false, null, null));
        String validSigA = signRazorpay(TEST_KEY_SECRET, rzpOrderA, "pay_auth_a1");

        // Shopper B cannot verify Shopper A's attempt -> 404
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/payments/verify"),
                        "POST",
                        "/api/v1/payments/verify",
                        store,
                        shopperB,
                        verifyPayload(attemptIdA, rzpOrderA, "pay_auth_a1", validSigA)))
                .andExpect(status().isNotFound());

        // Tampered signature -> 422 PAYMENT_VERIFICATION_FAILED
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/payments/verify"),
                        "POST",
                        "/api/v1/payments/verify",
                        store,
                        shopperA,
                        verifyPayload(attemptIdA, rzpOrderA, "pay_auth_a1", "0".repeat(64))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("PAYMENT_VERIFICATION_FAILED"));

        // Valid verify for AUTHORIZED -> 200 OK, state=AUTHORIZED, paymentCaptured=false,
        // orderConfirmedByVerification=false
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/payments/verify"),
                        "POST",
                        "/api/v1/payments/verify",
                        store,
                        shopperA,
                        verifyPayload(attemptIdA, rzpOrderA, "pay_auth_a1", validSigA)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.state").value("AUTHORIZED"))
                .andExpect(jsonPath("$.signatureVerified").value(true))
                .andExpect(jsonPath("$.paymentCaptured").value(false))
                .andExpect(jsonPath("$.orderConfirmedByVerification").value(false));

        assertThat(fetchOrderStatus(store.tenantId(), orderA)).isEqualTo("PENDING_PAYMENT");
    }

    @Test
    void guestInitiateAndVerifyCapturedDuplicateAndRateLimit() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("payapi2g.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        UUID variantId = seedStoreFixture(store.tenantId());
        configureMerchantConnection(store, s.kitroomOwner(), "LIVE", LIVE_KEY_ID, TEST_KEY_SECRET);

        // Guest order B -> initiate & verify CAPTURED -> order status stays PENDING_PAYMENT (6C confirms!)
        CsrfTokenBundle csrfGuest = issueGuestCsrf(store);
        GuestCartAdded guestCart = addGuestCartItem(store, csrfGuest, variantId, 1);
        UUID guestQuote = createGuestQuote(store, csrfGuest, guestCart.cookie(), guestCart.version());
        MvcResult guestPlaceRes = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                csrfGuest,
                                List.of(guestCart.cookie()),
                                Map.of("quoteId", guestQuote))
                        .header("Idempotency-Key", "pay-guest-ord-b"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID guestOrderId = UUID.fromString(jsonMapper
                .readTree(guestPlaceRes.getResponse().getContentAsString())
                .path("orderId")
                .asString());
        Cookie guestOrderCookie = findGuestOrderCookie(guestPlaceRes);
        assertThat(guestOrderCookie).isNotNull();

        MvcResult guestInitRes = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders/" + guestOrderId + "/payment-attempts"),
                                "POST",
                                "/api/v1/checkout/orders/" + guestOrderId + "/payment-attempts",
                                store,
                                csrfGuest,
                                List.of(guestOrderCookie),
                                Map.of())
                        .header("Idempotency-Key", "pay-guest-init-b"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode guestInitNode = jsonMapper.readTree(guestInitRes.getResponse().getContentAsString());
        UUID guestAttemptId = UUID.fromString(guestInitNode.path("attemptId").asString());
        String guestRzpOrderId = guestInitNode.path("providerOrderId").asString();
        long guestAmount = guestInitNode.path("expectedAmountPaise").asLong();

        fakeAdapter.seedProviderPayment(new ProviderPaymentSummary(
                "pay_cap_b1", guestRzpOrderId, guestAmount, "INR", "captured", true, null, null));
        String guestSig = signRazorpay(TEST_KEY_SECRET, guestRzpOrderId, "pay_cap_b1");

        suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/payments/verify"),
                        "POST",
                        "/api/v1/payments/verify",
                        store,
                        csrfGuest,
                        List.of(guestOrderCookie),
                        Map.of(
                                "attemptId",
                                guestAttemptId,
                                "razorpayOrderId",
                                guestRzpOrderId,
                                "razorpayPaymentId",
                                "pay_cap_b1",
                                "razorpaySignature",
                                guestSig)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CAPTURED"))
                .andExpect(jsonPath("$.paymentCaptured").value(true))
                .andExpect(jsonPath("$.orderConfirmedByVerification").value(false));

        assertThat(fetchOrderStatus(store.tenantId(), guestOrderId)).isEqualTo("PENDING_PAYMENT");

        // Different payment id on already-verified attempt -> 409 CONFLICT
        suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/payments/verify"),
                        "POST",
                        "/api/v1/payments/verify",
                        store,
                        csrfGuest,
                        List.of(guestOrderCookie),
                        Map.of(
                                "attemptId",
                                guestAttemptId,
                                "razorpayOrderId",
                                guestRzpOrderId,
                                "razorpayPaymentId",
                                "pay_cap_b2",
                                "razorpaySignature",
                                signRazorpay(TEST_KEY_SECRET, guestRzpOrderId, "pay_cap_b2"))))
                .andExpect(status().isConflict());

        // Burst verification calls -> 429 RATE_LIMIT_EXCEEDED
        boolean hit429 = false;
        for (int i = 0; i < 35; i++) {
            MvcResult r = suite.mockMvc()
                    .perform(guestMutate(
                            post("/api/v1/payments/verify"),
                            "POST",
                            "/api/v1/payments/verify",
                            store,
                            csrfGuest,
                            List.of(guestOrderCookie),
                            Map.of(
                                    "attemptId",
                                    guestAttemptId,
                                    "razorpayOrderId",
                                    guestRzpOrderId,
                                    "razorpayPaymentId",
                                    "pay_cap_b1",
                                    "razorpaySignature",
                                    guestSig)))
                    .andReturn();
            if (r.getResponse().getStatus() == 429) {
                hit429 = true;
                break;
            }
        }
        assertThat(hit429).isTrue();
    }

    @Test
    void razorpayCallbackFormPostCsrfExemptionOpenRedirectProtectionAndTamperRejection() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("payapi3.shopper@commerceos.test");
        StoreFixture store = s.kitroom();
        StoreFixture otherStore = s.loomcraft();
        ShopperSessionFixture shopper = s.kitroomShopper();
        UUID variantId = seedStoreFixture(store.tenantId());
        configureMerchantConnection(store, s.kitroomOwner(), "LIVE", LIVE_KEY_ID, TEST_KEY_SECRET);

        UUID addr = createAddress(store, shopper);
        long cartVer1 = addAccountCartItem(store, shopper, variantId, 1);
        UUID quote1 = createAccountQuote(store, shopper, cartVer1, addr);
        UUID order1 = placeAccountOrder(store, shopper, quote1, "pay-cb-ord-1");

        MvcResult init1 = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders/" + order1 + "/payment-attempts"),
                                "POST",
                                "/api/v1/checkout/orders/" + order1 + "/payment-attempts",
                                store,
                                shopper,
                                Map.of())
                        .header("Idempotency-Key", "pay-cb-init-1"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode node1 = jsonMapper.readTree(init1.getResponse().getContentAsString());
        UUID attempt1 = UUID.fromString(node1.path("attemptId").asString());
        String rzpOrder1 = node1.path("providerOrderId").asString();
        long amount1 = node1.path("expectedAmountPaise").asLong();

        fakeAdapter.seedProviderPayment(
                new ProviderPaymentSummary("pay_cb_cap1", rzpOrder1, amount1, "INR", "captured", true, null, null));
        String validSig1 = signRazorpay(TEST_KEY_SECRET, rzpOrder1, "pay_cb_cap1");

        // Spoofed client X-Tenant-Id on callback -> rejected (403 TENANCY_NOT_RESOLVED)
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/payments/callback/" + attempt1)
                                .header("X-Tenant-Id", store.tenantId().toString())
                                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                                .param("razorpay_order_id", rzpOrder1)
                                .param("razorpay_payment_id", "pay_cb_cap1")
                                .param("razorpay_signature", validSig1),
                        "POST",
                        "/api/v1/payments/callback/" + attempt1,
                        store.primaryHost()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));

        // Wrong tenant storefront host targeting storeA attempt -> 404 NOT_FOUND
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/payments/callback/" + attempt1)
                                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                                .param("razorpay_order_id", rzpOrder1)
                                .param("razorpay_payment_id", "pay_cb_cap1")
                                .param("razorpay_signature", validSig1),
                        "POST",
                        "/api/v1/payments/callback/" + attempt1,
                        otherStore.primaryHost()))
                .andExpect(status().isNotFound());

        // Tampered signature on callback -> 422 PAYMENT_VERIFICATION_FAILED, never 303 redirect
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/payments/callback/" + attempt1)
                                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                                .param("razorpay_order_id", rzpOrder1)
                                .param("razorpay_payment_id", "pay_cb_cap1")
                                .param("razorpay_signature", "f".repeat(64)),
                        "POST",
                        "/api/v1/payments/callback/" + attempt1,
                        store.primaryHost()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("PAYMENT_VERIFICATION_FAILED"));

        // Valid form-POST callback (NO Origin, NO CSRF cookie, + spoofed Host/returnUrl attack params)
        // -> 303 See Other strictly to verified store canonicalOrigin, zero attacker URL/secret in Location
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/payments/callback/" + attempt1)
                                .header("X-Forwarded-Host", "evil.attacker.example")
                                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                                .param("razorpay_order_id", rzpOrder1)
                                .param("razorpay_payment_id", "pay_cb_cap1")
                                .param("razorpay_signature", validSig1)
                                .param("returnUrl", "https://evil.attacker.example/steal")
                                .param("redirect_to", "https://evil.attacker.example/phish"),
                        "POST",
                        "/api/v1/payments/callback/" + attempt1,
                        store.primaryHost()))
                .andExpect(status().isSeeOther())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string(
                                "Location",
                                store.storefrontOrigin()
                                        + "/checkout/confirmation?orderId="
                                        + order1
                                        + "&attemptId="
                                        + attempt1
                                        + "&paymentStatus=captured"));

        // Failure callback flow on second order -> verified failure & safe 303 redirect with paymentStatus=failed
        long cartVer2 = addAccountCartItem(store, shopper, variantId, 1);
        UUID quote2 = createAccountQuote(store, shopper, cartVer2, addr);
        UUID order2 = placeAccountOrder(store, shopper, quote2, "pay-cb-ord-2");
        MvcResult init2 = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders/" + order2 + "/payment-attempts"),
                                "POST",
                                "/api/v1/checkout/orders/" + order2 + "/payment-attempts",
                                store,
                                shopper,
                                Map.of())
                        .header("Idempotency-Key", "pay-cb-init-2"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode node2 = jsonMapper.readTree(init2.getResponse().getContentAsString());
        UUID attempt2 = UUID.fromString(node2.path("attemptId").asString());
        String rzpOrder2 = node2.path("providerOrderId").asString();
        long amount2 = node2.path("expectedAmountPaise").asLong();

        fakeAdapter.seedProviderPayment(new ProviderPaymentSummary(
                "pay_cb_fail2", rzpOrder2, amount2, "INR", "failed", false, "BAD_REQUEST_ERROR", "Card declined"));

        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/payments/callback/" + attempt2)
                                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                                .param("error[code]", "BAD_REQUEST_ERROR")
                                .param("error[description]", "Payment failed")
                                .param("error[metadata][order_id]", rzpOrder2)
                                .param("error[metadata][payment_id]", "pay_cb_fail2"),
                        "POST",
                        "/api/v1/payments/callback/" + attempt2,
                        store.primaryHost()))
                .andExpect(status().isSeeOther())
                .andExpect(header().string(
                                "Location",
                                store.storefrontOrigin()
                                        + "/checkout/confirmation?orderId="
                                        + order2
                                        + "&attemptId="
                                        + attempt2
                                        + "&paymentStatus=failed"));
    }

    private static Map<String, Object> verifyPayload(
            UUID attemptId, String rzpOrderId, String rzpPaymentId, String sig) {
        return Map.of(
                "attemptId", attemptId,
                "razorpayOrderId", rzpOrderId,
                "razorpayPaymentId", rzpPaymentId,
                "razorpaySignature", sig);
    }

    private void configureMerchantConnection(
            StoreFixture store, MerchantSessionFixture owner, String mode, String keyId, String keySecret)
            throws Exception {
        suite.mockMvc()
                .perform(put("/api/v1/merchant/integrations/payments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(connectionPayload(mode, keyId, keySecret))))
                .andExpect(status().isOk());
    }

    private Map<String, Object> connectionPayload(String keyId, String keySecret) {
        return connectionPayload("TEST", keyId, keySecret);
    }

    private Map<String, Object> connectionPayload(String mode, String keyId, String keySecret) {
        return Map.of(
                "provider",
                "RAZORPAY",
                "mode",
                mode,
                "externalAccountId",
                "acc_test_commerceos",
                "keyId",
                keyId,
                "keySecret",
                keySecret,
                "webhookSecret",
                TEST_WEBHOOK_SECRET);
    }

    private String fetchOrderStatus(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT status FROM public.orders WHERE tenant_id = :tid AND id = :oid")
                        .param("tid", tenantId)
                        .param("oid", orderId)
                        .query(String.class)
                        .single());
    }

    private static String signRazorpay(String secret, String orderId, String paymentId) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((orderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }

    private Cookie findGuestOrderCookie(MvcResult res) {
        return res.getResponse().getCookie(guestOrderCookieHelper.cookieName());
    }

    private CsrfTokenBundle issueGuestCsrf(StoreFixture store) throws Exception {
        return suite.fetchCsrf(store.storefrontOrigin(), store);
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
                                "Pay Shopper",
                                "phone",
                                "9876543210",
                                "line1",
                                "10 MG Road",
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

    private long addAccountCartItem(StoreFixture store, ShopperSessionFixture shopper, UUID variantId, int qty)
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

    private GuestCartAdded addGuestCartItem(StoreFixture store, CsrfTokenBundle csrf, UUID variantId, int qty)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        csrf,
                        List.of(),
                        Map.of("variantId", variantId, "quantity", qty, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        long version = jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("version")
                .asLong();
        Cookie cartCookie = res.getResponse().getCookie(guestCartCookieHelper.cookieName());
        assertThat(cartCookie).isNotNull();
        return new GuestCartAdded(cartCookie, version);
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
                                        "Guest Payer",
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
                                    + "VALUES (:id, :tid, 'wh-pay', 'WH', '1 St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'Match Ball', 'match-ball', 'PUBLISHED', :tc, '61091000', 'IN', false, now(), 1, now(), now())")
                    .param("id", prodId)
                    .param("tid", tenantId)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'MB-01', 'SIZE:L', 100000, NULL, 'INR', true, 250, 1, now(), now())")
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
            jdbcClient
                    .sql(
                            "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                    + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'STANDARD', '61091000', 0, 1200, now() - interval '1 day', 'ACTIVE', 1, now(), now())")
                    .param("id", taxRuleId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                    + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'STANDARD', '996812', 0, 1800, now() - interval '1 day', 'ACTIVE', 1, now(), now())")
                    .param("id", shipRuleId)
                    .param("tid", tenantId)
                    .update();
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
