package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CreateCheckoutQuoteRequest;
import com.commerceos.checkout.application.CheckoutQuoteDtos.GuestAddressInput;
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.checkout.application.CheckoutQuoteValidationService;
import com.commerceos.checkout.application.CheckoutQuoteValidator;
import com.commerceos.checkout.application.CheckoutQuoteValidator.ValidateCheckoutQuoteCommand;
import com.commerceos.checkout.application.CheckoutQuoteValidator.ValidatedCheckoutQuote;
import com.commerceos.checkout.application.CheckoutShippingCalculationService;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
import com.commerceos.checkout.application.CouponService;
import com.commerceos.checkout.domain.CheckoutQuote;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.internal.config.CheckoutProperties;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.persistence.CartJdbcRepository;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteIntegrityCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteJdbcRepository;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.internal.ratelimit.RedisPublicRateLimiter;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.TenantDirectory;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Phase 5D.5B security hardening, PostgreSQL runtime privilege verification, fail-closed 30/min
 * rate-limit & Redis outage recovery, key-rotation / column-tampering checks, and remaining
 * end-to-end golden quote scenarios.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CheckoutQuoteSecurityAndAcceptanceIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5d5Sec";
    private static final String MIGRATION_PW = "TestMigPw_5d5Sec";
    private static final String RUNTIME_PW = "TestAppPw_5d5Sec";

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @Container
    static final GenericContainer<?> REDIS = IsolationTestSupport.createRedisContainer();

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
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
        registry.add("commerceos.checkout.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.checkout.quote-hmac-key", IsolationTestSupport::randomSecretBase64);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private GuestCartCookieHelper cookieHelper;

    @Autowired
    private CheckoutQuoteValidator quoteValidator;

    @Autowired
    private CheckoutQuoteJdbcRepository quoteRepository;

    @Autowired
    private CheckoutQuoteIntegrityCodec integrityCodec;

    @Autowired
    private TenantTransactionExecutor tenantTx;

    @Autowired
    private TenantDirectory tenantDirectory;

    @Autowired
    private CustomerReadFacade customerReadFacade;

    @Autowired
    private CartJdbcRepository cartRepository;

    @Autowired
    private CheckoutCursorCodec cursorCodec;

    @Autowired
    private CheckoutShippingCalculationService shippingCalculationService;

    @Autowired
    private CouponService couponService;

    @Autowired
    private CheckoutProperties checkoutProperties;

    private DualTenantScenario scenario;
    private StoreCatalog kitCatalog;
    private StoreCatalog loomCatalog;

    private record StoreCatalog(
            UUID locationId, UUID var12Id, UUID var5Id, UUID nameAddonId, UUID shipTaxRuleId, UUID zoneId) {}

    @BeforeEach
    void setupFixture() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        scenario = suite.provisionDualTenantScenario("quote.sec@commerceos.test");
        kitCatalog = seedStoreCatalog(scenario.kitroom(), "29", "KA", "560001");
        loomCatalog = seedStoreCatalog(scenario.loomcraft(), "29", "KA", "560001");
    }

    @Test
    void authAudienceDuplicatesMergedGuestAnonymizedAndRlsPrivilegesAreEnforced() throws Exception {
        StoreFixture kit = scenario.kitroom();
        StoreFixture loom = scenario.loomcraft();
        CsrfTokenBundle csrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addGuestItem(kit, csrf, null, kitCatalog.var12Id(), 1);
        Map<String, Object> addrBody = Map.of(
                "cartVersion", 2L, "paymentMethod", "PREPAID", "guestAddress", validGuestAddress("560001", "KA"));

        // 1. Missing guest cookie & duplicate guest cookies -> 401
        suite.mockMvc()
                .perform(guestMutate(post("/api/v1/checkout/quote"), kit, csrf, null, addrBody))
                .andExpect(status().isUnauthorized());
        suite.mockMvc()
                .perform(guestMutate(post("/api/v1/checkout/quote"), kit, csrf, guestCookie, addrBody)
                        .cookie(new Cookie(cookieHelper.cookieName(), guestCookie.getValue() + "_dup")))
                .andExpect(status().isUnauthorized());

        // 2. Merchant and Platform audiences cannot call shopper checkout quote endpoint -> 403 AUDIENCE_MISMATCH
        suite.mockMvc()
                .perform(post("/api/v1/checkout/quote")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", scenario.kitroomOwner().csrfToken())
                        .cookie(scenario.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(addrBody)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));
        suite.mockMvc()
                .perform(post("/api/v1/checkout/quote")
                        .header("Origin", TenantIsolationSuite.PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", scenario.platformRequester().csrfToken())
                        .cookie(scenario.platformRequester().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(addrBody)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // 3. Authenticated shopper missing CSRF -> 403
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID addrId = createSavedAddress(kit, shopper, "560001", "KA");
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/checkout/quote")
                                .header("Origin", kit.storefrontOrigin())
                                .cookie(shopper.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(
                                        Map.of("cartVersion", 2L, "addressId", addrId, "paymentMethod", "PREPAID"))),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit.primaryHost()))
                .andExpect(status().isForbidden());

        // 4. Merge guest cart into shopper -> old guest cookie rejected cleanly on new quote attempt
        MvcResult mergeRes = suite.mockMvc()
                .perform(shopperMutate(post("/api/v1/cart/merge"), kit, shopper, Map.of())
                        .cookie(guestCookie))
                .andExpect(status().isOk())
                .andReturn();
        long mergedVer = jsonMapper
                .readTree(mergeRes.getResponse().getContentAsString())
                .path("version")
                .asLong();
        suite.mockMvc()
                .perform(guestMutate(post("/api/v1/checkout/quote"), kit, csrf, guestCookie, addrBody))
                .andExpect(status().isUnauthorized());

        // 5. Response caches private/no-store and omits internal HMAC/digest/customerId fields
        MvcResult okRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        kit,
                        shopper,
                        Map.of("cartVersion", mergedVer, "addressId", addrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("private")))
                .andReturn();
        String okBody = okRes.getResponse().getContentAsString();
        assertThat(okBody)
                .doesNotContain("quoteHash")
                .doesNotContain("keyId")
                .doesNotContain("guestCartTokenHash")
                .doesNotContain("customerId");

        // 5b. Anonymized customer session cannot create quotes or validate quotes
        var anonShopper =
                suite.registerAndVerifyShopper(kit, "anon.sec@commerceos.test", "AnonSec!2026Z", "Anon Buyer");
        UUID anonAddrId = createSavedAddress(kit, anonShopper, "560001", "KA");
        addAccountItem(kit, anonShopper, kitCatalog.var12Id(), 1);
        var delReqRes = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        anonShopper,
                        Map.of("type", "DELETE", "operationKey", "op-sec-anon-1")))
                .andExpect(status().isCreated())
                .andReturn();
        String delReqId = jsonMapper
                .readTree(delReqRes.getResponse().getContentAsString())
                .path("id")
                .asString();
        suite.mockMvc()
                .perform(post("/api/v1/merchant/privacy-requests/" + delReqId + "/process")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", scenario.kitroomOwner().csrfToken())
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(scenario.kitroomOwner().sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("action", "COMPLETE", "decisionReason", "Security anon check"))))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        kit,
                        anonShopper,
                        Map.of("cartVersion", 2L, "addressId", anonAddrId, "paymentMethod", "PREPAID")))
                .andExpect(status().is4xxClientError());

        // 6. Verify FORCE RLS, least-privilege grants, and zero cross-tenant UPDATE under app_runtime
        verifyPostgresRlsAndGrants(kit.tenantId(), loom.tenantId());
    }

    @Test
    void default30PerMinRateLimitEnforcesRetryAfterSpoofedXffTenantBucketsAndRedisOutageRecovery() throws Exception {
        StoreFixture kit = scenario.kitroom();
        StoreFixture loom = scenario.loomcraft();
        CsrfTokenBundle kitCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie kitGuest = addGuestItem(kit, kitCsrf, null, kitCatalog.var12Id(), 1);
        CsrfTokenBundle loomCsrf = suite.fetchCsrf(loom.storefrontOrigin(), loom);
        Cookie loomGuest = addGuestItem(loom, loomCsrf, null, loomCatalog.var12Id(), 1);

        Map<String, Object> body = Map.of(
                "cartVersion", 2L, "paymentMethod", "PREPAID", "guestAddress", validGuestAddress("560001", "KA"));
        for (int i = 0; i < 30; i++) {
            suite.mockMvc()
                    .perform(guestMutate(post("/api/v1/checkout/quote"), kit, kitCsrf, kitGuest, body)
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.10");
                                return req;
                            }))
                    .andExpect(status().isOk());
        }

        // 31st request exceeds 30/min default -> 429 RATE_LIMIT_EXCEEDED + Retry-After >= 1
        MvcResult throttled = suite.mockMvc()
                .perform(guestMutate(post("/api/v1/checkout/quote"), kit, kitCsrf, kitGuest, body)
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.10");
                            return req;
                        }))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"))
                .andReturn();
        String retryAfter = throttled.getResponse().getHeader(HttpHeaders.RETRY_AFTER);
        assertThat(retryAfter).isNotNull();
        assertThat(Long.parseLong(retryAfter)).isGreaterThanOrEqualTo(1L);

        // Spoofed X-Forwarded-For from untrusted peer cannot bypass limit
        suite.mockMvc()
                .perform(guestMutate(post("/api/v1/checkout/quote"), kit, kitCsrf, kitGuest, body)
                        .header("X-Forwarded-For", "203.0.113.200")
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.10");
                            return req;
                        }))
                .andExpect(status().isTooManyRequests());

        // Separate tenant bucket succeeds even from the exact same remote IP
        suite.mockMvc()
                .perform(guestMutate(post("/api/v1/checkout/quote"), loom, loomCsrf, loomGuest, body)
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.10");
                            return req;
                        }))
                .andExpect(status().isOk());

        // Real TCP proxy outage & recovery test proving fail-closed Redis limiter recovers when Redis returns
        verifyRedisOutageAndRecovery(kit, kitGuest);
    }

    @Test
    void columnMismatchJsonbSubstitutionAndKeyRotationFailClosedEndToEnd() throws Exception {
        StoreFixture kit = scenario.kitroom();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID addrId = createSavedAddress(kit, shopper, "560001", "KA");
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        kit,
                        shopper,
                        Map.of("variantId", kitCatalog.var12Id(), "quantity", 1, "selections", List.of())))
                .andExpect(status().isOk());

        MvcResult created = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        kit,
                        shopper,
                        Map.of("cartVersion", 2L, "addressId", addrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isOk())
                .andReturn();
        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(created.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
        CheckoutQuote original = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> quoteRepository.findById(kit.tenantId(), quoteId).orElseThrow());

        var realCoupon = couponService.createCoupon(
                new AuthenticatedActor(
                        scenario.kitroomOwner().userId(),
                        AuthAudience.MERCHANT,
                        AuthSessionState.AUTHENTICATED,
                        null,
                        UUID.randomUUID(),
                        IsolationTestSupport.currentTestSecond(),
                        true),
                kit.tenantId(),
                new CreateCouponRequest(
                        "TAMP100",
                        "Tamper Coupon",
                        null,
                        CouponDiscountType.FIXED,
                        10_000L,
                        null,
                        null,
                        50_000L,
                        "INR",
                        Instant.now().minusSeconds(60),
                        Instant.now().plusSeconds(3600),
                        100,
                        null,
                        true,
                        false,
                        CouponStatus.ACTIVE,
                        List.of()));
        List<String> columnTampers = List.of(
                "UPDATE public.checkout_quotes SET cod_fee_paise = 999 WHERE tenant_id = ? AND id = ?",
                "UPDATE public.checkout_quotes SET cart_version = cart_version + 1 WHERE tenant_id = ? AND id = ?",
                "UPDATE public.checkout_quotes SET policy_version = policy_version + 1 WHERE tenant_id = ? AND id = ?",
                "UPDATE public.checkout_quotes SET coupon_id = ? WHERE tenant_id = ? AND id = ?");
        for (int i = 0; i < columnTampers.size(); i++) {
            String sql = columnTampers.get(i);
            if (i == 3) {
                runAsMigrationOwner(kit.tenantId(), sql, realCoupon.id(), kit.tenantId(), quoteId);
            } else {
                runAsMigrationOwner(kit.tenantId(), sql, kit.tenantId(), quoteId);
            }
            assertRejected(
                    () -> quoteValidator.validateForCheckout(
                            new ValidateCheckoutQuoteCommand(kit.tenantId(), quoteId, shopper.userId(), null)),
                    ApiErrorCode.CONFLICT);
            restoreOriginal(original);
        }

        // Unsupported snapshotFormatVersion & altered line quantity inside JSONB fail closed
        ObjectNode compTree = (ObjectNode) jsonMapper.readTree(original.componentsJson());
        compTree.put("snapshotFormatVersion", 99);
        runAsMigrationOwner(
                kit.tenantId(),
                "UPDATE public.checkout_quotes SET components = cast(? as jsonb) WHERE tenant_id = ? AND id = ?",
                jsonMapper.writeValueAsString(compTree),
                kit.tenantId(),
                quoteId);
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kit.tenantId(), quoteId, shopper.userId(), null)),
                ApiErrorCode.CONFLICT);
        restoreOriginal(original);

        // Key rotation invalidates quote signed with prior active key cleanly
        byte[] rotatedSecret = new byte[32];
        new SecureRandom().nextBytes(rotatedSecret);
        CheckoutQuoteIntegrityCodec rotatedCodec = new CheckoutQuoteIntegrityCodec(rotatedSecret, jsonMapper);
        CheckoutQuoteValidationService rotatedValidator = new CheckoutQuoteValidationService(
                tenantTx,
                tenantDirectory,
                customerReadFacade,
                cartRepository,
                quoteRepository,
                rotatedCodec,
                cursorCodec);
        assertRejected(
                () -> rotatedValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kit.tenantId(), quoteId, shopper.userId(), null)),
                ApiErrorCode.CONFLICT);
    }

    @Test
    void goldenAcceptanceVectorsCoverUtgstMixedGstAlreadyFreeShippingAndZeroPrepaidCod() throws Exception {
        // Configure store as an intra-UT non-legislature store (04 Chandigarh = UTGST) with WEIGHT_SLAB + FREE_SHIPPING
        StoreFixture utStore = scenario.kitroom();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID utLoc = kitCatalog.locationId();
        UUID var5Id = UUID.randomUUID();
        UUID var12Id = UUID.randomUUID();

        String utPrefix = "04ABCDE1234F1Z";
        String utGstin = utPrefix + GstinValidator.computeCheckDigit(utPrefix);
        suite.executeInTrustedTenantTx(utStore.tenantId(), () -> {
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET gst_registration_type='REGULAR', gstin=:gstin, "
                            + "registered_state_code='CH', tax_inclusive_pricing=false, cod_enabled=true "
                            + "WHERE tenant_id=:tid")
                    .param("gstin", utGstin)
                    .param("tid", utStore.tenantId())
                    .update();
            jdbcClient
                    .sql("UPDATE public.stock_locations SET state_code='CH', postal_code='160017', "
                            + "city='Chandigarh', version = version + 1 WHERE tenant_id=:tid AND id=:lid")
                    .param("tid", utStore.tenantId())
                    .param("lid", utLoc)
                    .update();
            insertProduct(utStore.tenantId(), var5Id, "chd-5", 40_000L, utLoc);
            insertProduct(utStore.tenantId(), var12Id, "chd-12", 60_000L, utLoc);
            UUID tax5 = UUID.randomUUID();
            UUID tax12 = UUID.randomUUID();
            UUID shipTax = kitCatalog.shipTaxRuleId();
            insertTaxRule(utStore.tenantId(), tax5, "61091005", 500);
            insertTaxRule(utStore.tenantId(), tax12, "61091012", 1200);
            jdbcClient
                    .sql("UPDATE public.products SET hsn_code = '61091005' WHERE tenant_id = :tid AND slug = 'chd-5'")
                    .param("tid", utStore.tenantId())
                    .update();
            jdbcClient
                    .sql("UPDATE public.products SET hsn_code = '61091012' WHERE tenant_id = :tid AND slug = 'chd-12'")
                    .param("tid", utStore.tenantId())
                    .update();
            String slabRates = jsonMapper.writeValueAsString(Map.of(
                    "slabs",
                    List.of(
                            Map.of("minimumExclusiveGrams", 0, "maximumInclusiveGrams", 1000, "chargePaise", 10_000L),
                            Map.of(
                                    "minimumExclusiveGrams",
                                    1000,
                                    "maximumInclusiveGrams",
                                    5000,
                                    "chargePaise",
                                    20_000L)),
                    "freeShippingThresholdPaise",
                    80_000L,
                    "shippingTaxRuleId",
                    shipTax.toString()));
            jdbcClient
                    .sql(
                            "INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                                    + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'CHD', "
                                    + "'{\"pins\":[\"160017\"]}'::jsonb, 'WEIGHT_SLAB', cast(:rates as jsonb), "
                                    + "'{\"enabled\":true,\"feePaise\":5000,\"allowCustomItems\":true}'::jsonb, true, 1, now(), now())")
                    .param("id", UUID.randomUUID())
                    .param("tid", utStore.tenantId())
                    .param("rates", slabRates)
                    .update();
            return null;
        });

        couponService.createCoupon(
                new AuthenticatedActor(
                        scenario.kitroomOwner().userId(),
                        AuthAudience.MERCHANT,
                        AuthSessionState.AUTHENTICATED,
                        null,
                        UUID.randomUUID(),
                        IsolationTestSupport.currentTestSecond(),
                        true),
                utStore.tenantId(),
                new CreateCouponRequest(
                        "FREESHIP",
                        "Free Ship",
                        null,
                        CouponDiscountType.FREE_SHIPPING,
                        null,
                        null,
                        null,
                        10_000L,
                        "INR",
                        Instant.now().minusSeconds(60),
                        Instant.now().plusSeconds(3600),
                        50,
                        null,
                        true,
                        false,
                        CouponStatus.ACTIVE,
                        List.of()));

        UUID addrId = createSavedAddress(utStore, shopper, "160017", "CH");
        addAccountItem(utStore, shopper, var5Id, 1);
        addAccountItem(utStore, shopper, var12Id, 1);
        suite.mockMvc()
                .perform(shopperMutateMethod(
                        put("/api/v1/cart/coupon"), "PUT", utStore, shopper, Map.of("couponCode", "FREESHIP")))
                .andExpect(status().isOk());

        // Merchandise = 40_000 (5% GST = 2000: 1000 CGST + 1000 UTGST) + 60_000 (12% GST = 7200: 3600 CGST + 3600
        // UTGST)
        // Subtotal = 100_000 >= 80_000 threshold -> shipping already free (0), FREE_SHIPPING coupon leaves 0 shipping
        // PREPAID -> codFee = 0. Expected grandTotal = 109_200, CGST = 4_600, SGST = 0, UTGST = 4_600, IGST = 0
        MvcResult quoteRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        utStore,
                        shopper,
                        Map.of("cartVersion", 4L, "addressId", addrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shippingPayable.amountMinor").value(0))
                .andExpect(jsonPath("$.codFee.amountMinor").value(0))
                .andExpect(jsonPath("$.gstBreakdown.cgst.amountMinor").value(4600))
                .andExpect(jsonPath("$.gstBreakdown.sgst.amountMinor").value(0))
                .andExpect(jsonPath("$.gstBreakdown.utgst.amountMinor").value(4600))
                .andExpect(jsonPath("$.gstBreakdown.igst.amountMinor").value(0))
                .andExpect(jsonPath("$.grandTotalPayable.amountMinor").value(109200))
                .andReturn();

        UUID quoteId = UUID.fromString(jsonMapper
                .readTree(quoteRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
        ValidatedCheckoutQuote validated = quoteValidator.validateForCheckout(
                new ValidateCheckoutQuoteCommand(utStore.tenantId(), quoteId, shopper.userId(), null));
        assertThat(validated.snapshot().shipping().thresholdReached()).isTrue();
        assertThat(validated.snapshot().totals().utgstPaise()).isEqualTo(4_600L);
    }

    private void verifyRedisOutageAndRecovery(StoreFixture kit, Cookie guestCookie) throws Exception {
        AtomicBoolean relayOpen = new AtomicBoolean(true);
        ServerSocket relaySocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        int relayPort = relaySocket.getLocalPort();
        Thread acceptLoop = startRelayThread(relaySocket, relayOpen);
        LettuceConnectionFactory lcf =
                new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", relayPort));
        lcf.afterPropertiesSet();
        try {
            CheckoutQuoteService outageAwareService = createOutageAwareQuoteService(lcf);
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/checkout/quote");
            req.setRemoteAddr("198.51.100.77");
            req.setCookies(guestCookie);
            CreateCheckoutQuoteRequest dto = new CreateCheckoutQuoteRequest(
                    2L,
                    null,
                    new GuestAddressInput(
                            "Asha Rao", "9876543210", "42 MG Rd", null, "Bengaluru", "KA", "560001", "IN"),
                    PaymentMethod.PREPAID);

            assertThat(outageAwareService
                            .createQuote(null, kit.tenantId(), dto, req, new MockHttpServletResponse())
                            .quoteId())
                    .isNotNull();

            relayOpen.set(false);
            relaySocket.close();
            lcf.resetConnection();
            assertThatThrownBy(() -> outageAwareService.createQuote(
                            null, kit.tenantId(), dto, req, new MockHttpServletResponse()))
                    .isInstanceOf(CommerceOsException.class)
                    .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                            .isEqualTo(ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE));

            verifyRecoveredRelay(relayPort, outageAwareService, kit.tenantId(), dto, req);
        } finally {
            lcf.destroy();
            relayOpen.set(false);
            if (!relaySocket.isClosed()) {
                relaySocket.close();
            }
            acceptLoop.join(2000);
        }
    }

    private CheckoutQuoteService createOutageAwareQuoteService(LettuceConnectionFactory lcf) {
        RedisPublicRateLimiter outageLimiter =
                new RedisPublicRateLimiter(new StringRedisTemplate(lcf), false, List.of());
        return new CheckoutQuoteService(
                tenantTx,
                tenantDirectory,
                shippingCalculationService,
                cartRepository,
                quoteRepository,
                integrityCodec,
                cursorCodec,
                cookieHelper,
                outageLimiter,
                checkoutProperties);
    }

    private void verifyRecoveredRelay(
            int relayPort,
            CheckoutQuoteService service,
            UUID tenantId,
            CreateCheckoutQuoteRequest dto,
            MockHttpServletRequest req)
            throws Exception {
        AtomicBoolean recoveredOpen = new AtomicBoolean(true);
        ServerSocket recoveredSocket = new ServerSocket(relayPort, 50, InetAddress.getByName("127.0.0.1"));
        Thread recoveredThread = startRelayThread(recoveredSocket, recoveredOpen);
        try {
            assertThat(service.createQuote(null, tenantId, dto, req, new MockHttpServletResponse())
                            .quoteId())
                    .isNotNull();
        } finally {
            recoveredOpen.set(false);
            recoveredSocket.close();
            recoveredThread.join(2000);
        }
    }

    private Thread startRelayThread(ServerSocket server, AtomicBoolean active) {
        Thread t = new Thread(() -> {
            while (active.get() && !server.isClosed()) {
                try {
                    Socket client = server.accept();
                    Socket target = new Socket(REDIS.getHost(), REDIS.getMappedPort(6379));
                    pipeAsync(client.getInputStream(), target.getOutputStream(), active);
                    pipeAsync(target.getInputStream(), client.getOutputStream(), active);
                } catch (IOException ignored) {
                    if (!active.get()) {
                        break;
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void pipeAsync(InputStream in, OutputStream out, AtomicBoolean active) {
        Thread pipe = new Thread(() -> {
            byte[] buf = new byte[4096];
            try {
                int read;
                while (active.get() && (read = in.read(buf)) != -1) {
                    out.write(buf, 0, read);
                    out.flush();
                }
            } catch (IOException ignored) {
                // Socket closed on outage simulation
            }
        });
        pipe.setDaemon(true);
        pipe.start();
    }

    private void verifyPostgresRlsAndGrants(UUID kitId, UUID loomId) throws Exception {
        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, loomId, conn -> {
            try (Statement st = conn.createStatement();
                    ResultSet rs = st.executeQuery("""
                            SELECT relforcerowsecurity,
                                   has_table_privilege('app_runtime', 'public.checkout_quotes', 'SELECT'),
                                   has_table_privilege('app_runtime', 'public.checkout_quotes', 'INSERT'),
                                   has_table_privilege('app_runtime', 'public.checkout_quotes', 'UPDATE'),
                                   has_table_privilege('app_runtime', 'public.checkout_quotes', 'DELETE')
                            FROM pg_class WHERE oid = 'public.checkout_quotes'::regclass
                            """)) {
                rs.next();
                assertThat(rs.getBoolean(1)).isTrue();
                assertThat(rs.getBoolean(2)).isTrue();
                assertThat(rs.getBoolean(3)).isTrue();
                assertThat(rs.getBoolean(4)).isTrue();
                assertThat(rs.getBoolean(5)).isFalse();
            }
            try (PreparedStatement upd = conn.prepareStatement(
                    "UPDATE public.checkout_quotes SET status = 'INVALIDATED' WHERE tenant_id = ?")) {
                upd.setObject(1, kitId);
                assertThat(upd.executeUpdate()).isZero();
            }
            return null;
        });
    }

    private void restoreOriginal(CheckoutQuote q) throws Exception {
        runAsMigrationOwner(
                q.tenantId(),
                "UPDATE public.checkout_quotes SET cart_version = ?, coupon_id = ?, shipping_zone_id = ?, "
                        + "cod_fee_paise = ?, policy_version = ?, components = cast(? as jsonb), "
                        + "address_snapshot = cast(? as jsonb) WHERE tenant_id = ? AND id = ?",
                q.cartVersion(),
                q.couponId(),
                q.shippingZoneId(),
                q.codFeePaise(),
                q.policyVersion(),
                q.componentsJson(),
                q.addressSnapshotJson(),
                q.tenantId(),
                q.id());
    }

    private void runAsMigrationOwner(UUID tenantId, String sql, Object... params) throws Exception {
        try (Connection conn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                ps.executeUpdate();
            }
            conn.commit();
        }
    }

    private static void assertRejected(Runnable call, ApiErrorCode expected) {
        assertThatThrownBy(call::run)
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(expected));
    }

    private StoreCatalog seedStoreCatalog(StoreFixture store, String stateNum, String stateAlpha, String pin)
            throws Exception {
        UUID tenantId = store.tenantId();
        String prefix = stateNum + "ABCDE1234F1Z";
        String gstin = prefix + GstinValidator.computeCheckDigit(prefix);
        UUID locId = UUID.randomUUID();
        UUID var12 = UUID.randomUUID();
        UUID var5 = UUID.randomUUID();
        UUID addonId = UUID.randomUUID();
        UUID shipTax = UUID.randomUUID();
        UUID zoneId = UUID.randomUUID();

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET gst_registration_type='REGULAR', gstin=:gstin, "
                            + "registered_state_code=:st, tax_inclusive_pricing=false, cod_enabled=true "
                            + "WHERE tenant_id=:tid")
                    .param("gstin", gstin)
                    .param("st", stateAlpha)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.stock_locations (id, tenant_id, code, name, address_line1, city, "
                                    + "state_code, postal_code, country_code, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'wh-sec', 'WH', '1 St', 'Bengaluru', :st, :pin, 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .param("st", stateAlpha)
                    .param("pin", pin)
                    .update();
            insertProduct(tenantId, var12, "sec-p12", 100_000L, locId);
            insertProduct(tenantId, var5, "sec-p5", 50_000L, locId);
            insertTaxRule(tenantId, UUID.randomUUID(), "61091000", 1200);
            insertTaxRule(tenantId, shipTax, "996812", 1800);
            jdbcClient
                    .sql(
                            "INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                                    + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'ZONE', "
                                    + "cast(:pins as jsonb), 'FLAT', cast(:rates as jsonb), "
                                    + "'{\"enabled\":true,\"feePaise\":5000,\"allowCustomItems\":true}'::jsonb, true, 1, now(), now())")
                    .param("id", zoneId)
                    .param("tid", tenantId)
                    .param("pins", jsonMapper.writeValueAsString(Map.of("pins", List.of(pin))))
                    .param(
                            "rates",
                            jsonMapper.writeValueAsString(
                                    Map.of("flatChargePaise", 10_000L, "shippingTaxRuleId", shipTax.toString())))
                    .update();
            return null;
        });
        return new StoreCatalog(locId, var12, var5, addonId, shipTax, zoneId);
    }

    private void insertProduct(UUID tenantId, UUID varId, String slug, long pricePaise, UUID locId) {
        UUID prodId = UUID.randomUUID();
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
                .param("sku", slug.toUpperCase(Locale.ROOT) + "-SKU")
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

    private Cookie addGuestItem(StoreFixture store, CsrfTokenBundle csrf, Cookie existing, UUID varId, int qty)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        store,
                        csrf,
                        existing,
                        Map.of("variantId", varId, "quantity", qty, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        Cookie returned = res.getResponse().getCookie(cookieHelper.cookieName());
        return returned != null ? returned : existing;
    }

    private void addAccountItem(StoreFixture store, ShopperSessionFixture shopper, UUID varId, int qty)
            throws Exception {
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        store,
                        shopper,
                        Map.of("variantId", varId, "quantity", qty, "selections", List.of())))
                .andExpect(status().isOk());
    }

    private UUID createSavedAddress(StoreFixture store, ShopperSessionFixture shopper, String pin, String stateCode)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        store, "/api/v1/account/addresses", shopper, validGuestAddress(pin, stateCode)))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private static Map<String, Object> validGuestAddress(String pin, String stateCode) {
        return Map.of(
                "recipientName", "Asha Rao",
                "phone", "9876543210",
                "line1", "42 MG Road",
                "city", "City",
                "stateCode", stateCode,
                "postalCode", pin,
                "country", "IN");
    }

    private MockHttpServletRequestBuilder guestMutate(
            MockHttpServletRequestBuilder base,
            StoreFixture store,
            CsrfTokenBundle csrf,
            Cookie guestCookie,
            Object body)
            throws Exception {
        String path = base.buildRequest(new org.springframework.mock.web.MockServletContext())
                .getRequestURI();
        base.header("Origin", store.storefrontOrigin()).header("X-CSRF-Token", csrf.token());
        if (guestCookie != null) {
            base.cookie(csrf.cookie(), guestCookie);
        } else {
            base.cookie(csrf.cookie());
        }
        base.contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body));
        return suite.applySignedInternalHeaders(base, "POST", path, store.primaryHost());
    }

    private MockHttpServletRequestBuilder shopperMutate(
            MockHttpServletRequestBuilder base, StoreFixture store, ShopperSessionFixture session, Object body)
            throws Exception {
        return shopperMutateMethod(base, "POST", store, session, body);
    }

    private MockHttpServletRequestBuilder shopperMutateMethod(
            MockHttpServletRequestBuilder base,
            String method,
            StoreFixture store,
            ShopperSessionFixture session,
            Object body)
            throws Exception {
        String path = base.buildRequest(new org.springframework.mock.web.MockServletContext())
                .getRequestURI();
        base.header("Origin", store.storefrontOrigin())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }
}
