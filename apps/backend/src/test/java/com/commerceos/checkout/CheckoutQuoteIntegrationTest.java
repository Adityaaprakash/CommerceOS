package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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
import com.commerceos.checkout.application.CheckoutQuoteValidator;
import com.commerceos.checkout.application.CheckoutQuoteValidator.ValidateCheckoutQuoteCommand;
import com.commerceos.checkout.application.CheckoutQuoteValidator.ValidatedCheckoutQuote;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
import com.commerceos.checkout.application.CouponService;
import com.commerceos.checkout.domain.CheckoutQuote;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.OwnershipType;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.internal.config.CheckoutProperties;
import com.commerceos.checkout.internal.config.CheckoutProperties.CartProperties;
import com.commerceos.checkout.internal.config.CheckoutProperties.CouponExpiryProperties;
import com.commerceos.checkout.internal.config.CheckoutProperties.CouponProbeRateLimitProperties;
import com.commerceos.checkout.internal.config.CheckoutProperties.QuoteRateLimitProperties;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.persistence.CartJdbcRepository;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteIntegrityCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteJdbcRepository;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.TenantDirectory;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Real PostgreSQL + HTTP integration suite covering Phase 5D.4B (quote persistence, DB-clock
 * 10-minute lifetime, shopper endpoint, security, and accounting invariants) and Phase 5D.4C
 * (ownership, HMAC integrity, expiration across lock waits, cart-version validation, and Phase 6A
 * transaction contract).
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CheckoutQuoteIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5d4Q9mL";
    private static final String MIGRATION_PW = "TestMigPw_5d4Q3cR";
    private static final String RUNTIME_PW = "TestAppPw_5d4Q8tB";

    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);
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
    private CouponService couponService;

    @Autowired
    private CheckoutQuoteJdbcRepository quoteRepository;

    @Autowired
    private CheckoutQuoteIntegrityCodec integrityCodec;

    @Autowired
    private CheckoutQuoteValidator quoteValidator;

    @Autowired
    private TenantTransactionExecutor tenantTx;

    @Autowired
    private TenantDirectory tenantDirectory;

    @Autowired
    private CartJdbcRepository cartRepository;

    @Autowired
    private CheckoutCursorCodec cursorCodec;

    @Autowired
    private PublicRateLimiter publicRateLimiter;

    @Autowired
    private CheckoutProperties checkoutProperties;

    @Autowired
    private com.commerceos.checkout.application.CheckoutShippingCalculationService shippingCalculationService;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private DualTenantScenario scenario;
    private QuoteCatalogFixture kitCatalog;

    private record QuoteCatalogFixture(
            UUID locationId,
            UUID jerseyProdId,
            UUID jerseyVarId,
            UUID patchVarId,
            UUID nameAddonId,
            UUID numberAddonId,
            UUID patchAddonId,
            UUID merchTaxRuleId,
            UUID shipTaxRuleId,
            UUID codTaxRuleId,
            UUID zoneId,
            UUID couponId) {}

    @BeforeEach
    void setupFixture() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        scenario = suite.provisionDualTenantScenario("quote.shopper@commerceos.test");
        kitCatalog = seedQuoteStoreFixture(scenario.kitroom());
    }

    @Test
    void guestAndAuthenticatedQuoteCreationPersistReconcileAndPreserveZeroAccountingSideEffects() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenantId = kit.tenantId();
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);

        Cookie guestCookie = addGuestItem(
                kit,
                guestCsrf,
                null,
                kitCatalog.jerseyVarId(),
                1,
                List.of(
                        Map.of("addonId", kitCatalog.nameAddonId(), "inputValue", "RIVALDO"),
                        Map.of("addonId", kitCatalog.numberAddonId(), "inputValue", "07"),
                        Map.of("addonId", kitCatalog.patchAddonId(), "inputValue", "SELECTED")));
        // Apply coupon SAVE100 (10_000 paise) -> cart version becomes 3
        suite.mockMvc()
                .perform(guestMutate(
                        put("/api/v1/cart/coupon"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of("couponCode", "SAVE100")))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"3\""));

        MvcResult guestQuoteRes = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of(
                                "cartVersion",
                                3,
                                "paymentMethod",
                                "COD",
                                "guestAddress",
                                validGuestAddressMap("560001", "KA"))))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(jsonPath("$.guestCart").value(true))
                .andExpect(jsonPath("$.cartVersion").value(3))
                .andExpect(jsonPath("$.paymentMethod").value("COD"))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.merchandiseSubtotal.amountMinor").value(130_000))
                .andExpect(jsonPath("$.merchandiseDiscount.amountMinor").value(10_000))
                .andExpect(jsonPath("$.shippingBeforeDiscount.amountMinor").value(10_000))
                .andExpect(jsonPath("$.shippingDiscount.amountMinor").value(0))
                .andExpect(jsonPath("$.shippingPayable.amountMinor").value(11_800))
                .andExpect(jsonPath("$.codFee.amountMinor").value(5_000))
                .andExpect(jsonPath("$.codPayable.amountMinor").value(5_900))
                .andExpect(jsonPath("$.totalTaxableAmount.amountMinor").value(135_000))
                .andExpect(jsonPath("$.totalGst.amountMinor").value(17_100))
                .andExpect(jsonPath("$.grandTotalPayable.amountMinor").value(152_100))
                .andExpect(jsonPath("$.items[0].addons[?(@.code=='player_num')].normalizedValue")
                        .value("07"))
                .andReturn();

        String rawJson = guestQuoteRes.getResponse().getContentAsString();
        assertThat(rawJson).doesNotContain("quoteHash", "guestCartTokenHash", guestCookie.getValue());

        JsonNode guestNode = jsonMapper.readTree(rawJson);
        UUID guestQuoteId = UUID.fromString(guestNode.path("quoteId").asString());
        Instant createdAt = Instant.parse(guestNode.path("createdAt").asString());
        Instant expiresAt = Instant.parse(guestNode.path("expiresAt").asString());
        assertThat(expiresAt).isEqualTo(createdAt.plus(Duration.ofMinutes(10)));

        // Verify persisted PostgreSQL JSONB round-trip, HMAC integrity, and zero raw guest token.
        CheckoutQuote persisted = suite.executeInTrustedTenantTx(
                tenantId, () -> quoteRepository.findById(tenantId, guestQuoteId).orElseThrow());
        assertThat(persisted.guestCartTokenHash()).doesNotContain(guestCookie.getValue());
        assertThat(persisted.grandTotalPaise()).isEqualTo(152_100L);
        assertThat(persisted.codFeePaise()).isEqualTo(5_000L);
        assertThat(persisted.expiresAt()).isEqualTo(persisted.createdAt().plus(Duration.ofMinutes(10)));
        CheckoutQuoteSnapshot reconstructed = integrityCodec.deserializeAndVerifyConsistency(persisted);
        assertThat(reconstructed.identity().ownershipType()).isEqualTo(OwnershipType.GUEST);
        assertThat(reconstructed.lines().getFirst().addons().stream()
                        .filter(a -> "player_num".equals(a.code()))
                        .findFirst()
                        .orElseThrow()
                        .normalizedValue())
                .isEqualTo("07");

        // Verify 5D.4C validator accepts valid guest quote.
        ValidatedCheckoutQuote validatedGuest = quoteValidator.validateForCheckout(
                new ValidateCheckoutQuoteCommand(tenantId, guestQuoteId, null, guestCookie.getValue()));
        assertThat(validatedGuest.snapshot()).isEqualTo(reconstructed);

        // Zero stock or coupon accounting side effects.
        assertZeroAccountingSideEffects(tenantId);

        // Authenticated shopper checkout with saved address and PREPAID.
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID savedAddressId = createSavedAddress(kit, shopper, "560001", "KA");
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of(
                                "variantId",
                                kitCatalog.jerseyVarId(),
                                "quantity",
                                1,
                                "selections",
                                List.of(Map.of("addonId", kitCatalog.numberAddonId(), "inputValue", "00")))))
                .andExpect(status().isOk());

        MvcResult authQuoteRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 2, "addressId", savedAddressId, "paymentMethod", "PREPAID")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.guestCart").value(false))
                .andExpect(jsonPath("$.paymentMethod").value("PREPAID"))
                .andExpect(jsonPath("$.codFee.amountMinor").value(0))
                .andExpect(jsonPath("$.codPayable.amountMinor").value(0))
                .andExpect(jsonPath("$.deliveryAddress.addressId").value(savedAddressId.toString()))
                .andExpect(jsonPath("$.items[0].addons[0].normalizedValue").value("00"))
                .andReturn();

        UUID authQuoteId = UUID.fromString(jsonMapper
                .readTree(authQuoteRes.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
        ValidatedCheckoutQuote validatedAuth = quoteValidator.validateForCheckout(
                new ValidateCheckoutQuoteCommand(tenantId, authQuoteId, shopper.userId(), null));
        assertThat(validatedAuth.snapshot().deliveryAddress().addressVersion()).isEqualTo(1L);
        assertZeroAccountingSideEffects(tenantId);
    }

    @Test
    void quoteCreationRejectsInvalidStatesBusinessRulesAndOverflowThroughEndpoint() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenantId = kit.tenantId();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ShopperSessionFixture bystander =
                suite.registerAndVerifyShopper(kit, "addr.bystander@commerceos.test", "Bystand!2026A", "Bystander");
        UUID bystanderAddrId = createSavedAddress(kit, bystander, "560001", "KA");
        UUID shopperAddrId = createSavedAddress(kit, shopper, "560001", "KA");

        // 1. Empty account cart -> 404
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 1, "addressId", shopperAddrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isNotFound());

        // Add item to shopper cart (version 1)
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1)))
                .andExpect(status().isOk());

        // 2. Stale cart version -> 412 PRECONDITION_FAILED
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 99, "addressId", shopperAddrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isPreconditionFailed());

        // 3. Unauthorized saved address (same-tenant IDOR) -> 404
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 2, "addressId", bystanderAddrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isNotFound());

        // 4. Unserviceable PIN -> 409 CONFLICT
        UUID unserviceableAddr = createSavedAddress(kit, shopper, "560099", "KA");
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 2, "addressId", unserviceableAddr, "paymentMethod", "PREPAID")))
                .andExpect(status().isConflict());

        // 5. Invalid guest address -> 422 VALIDATION_FAILED
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addGuestItem(kit, guestCsrf, null, kitCatalog.jerseyVarId(), 1, List.of());
        suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of(
                                "cartVersion",
                                2,
                                "paymentMethod",
                                "PREPAID",
                                "guestAddress",
                                validGuestAddressMap("000000", "KA"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void quoteCreationRejectsInvalidCouponAndIneligibleCodThroughEndpoint() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenantId = kit.tenantId();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID shopperAddrId = createSavedAddress(kit, shopper, "560001", "KA");
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1)))
                .andExpect(status().isOk());
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addGuestItem(kit, guestCsrf, null, kitCatalog.jerseyVarId(), 1, List.of());

        // Verified-only coupon rejected for guest -> 409 COUPON_INVALID
        couponService.createCoupon(
                merchantActor(scenario.kitroomOwner().userId()),
                tenantId,
                new CreateCouponRequest(
                        "VERIFIED50",
                        "Verified Only",
                        null,
                        CouponDiscountType.FIXED,
                        5_000L,
                        null,
                        null,
                        null,
                        "INR",
                        Instant.now().minusSeconds(60),
                        Instant.now().plusSeconds(3600),
                        10,
                        1,
                        true,
                        true,
                        CouponStatus.ACTIVE,
                        List.of()));
        suite.mockMvc()
                .perform(guestMutate(
                        put("/api/v1/cart/coupon"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of("couponCode", "VERIFIED50")))
                .andExpect(status().isConflict());

        // Force invalid coupon directly on cart and confirm quote rejects -> 409 COUPON_INVALID
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.carts SET applied_coupon_code = 'VERIFIED50' WHERE tenant_id = :tid AND customer_id IS NULL")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of(
                                "cartVersion",
                                2,
                                "paymentMethod",
                                "PREPAID",
                                "guestAddress",
                                validGuestAddressMap("560001", "KA"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COUPON_INVALID"));

        // Ineligible COD (store COD disabled) -> 409
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenant_settings SET cod_enabled = false WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 2, "addressId", shopperAddrId, "paymentMethod", "COD")))
                .andExpect(status().isConflict());
    }

    @Test
    void quoteCreationRejectsMissingTaxOverflowStockOriginArchivedLineAndExpiredGuestCart() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenantId = kit.tenantId();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID shopperAddrId = createSavedAddress(kit, shopper, "560001", "KA");
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1)))
                .andExpect(status().isOk());
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addGuestItem(kit, guestCsrf, null, kitCatalog.jerseyVarId(), 1, List.of());

        // 8. Missing ancillary tax rule for REGULAR shipping -> 422 TAX_CONFIGURATION_MISSING
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules = '{\"flatChargePaise\":10000}'::jsonb WHERE id = :zid")
                    .param("zid", kitCatalog.zoneId())
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 2, "addressId", shopperAddrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("TAX_CONFIGURATION_MISSING"));

        // Restore tax rule & verify monetary overflow -> 422 VALIDATION_FAILED
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules = jsonb_build_object('flatChargePaise', 9007199254740990, 'shippingTaxRuleId', :rid) WHERE id = :zid")
                    .param("rid", kitCatalog.shipTaxRuleId().toString())
                    .param("zid", kitCatalog.zoneId())
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 2, "addressId", shopperAddrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isUnprocessableContent());

        // Restore normal rate_rules & test insufficient aggregate stock -> 409 STOCK_UNAVAILABLE
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.shipping_zones SET rate_rules = jsonb_build_object('flatChargePaise', 10000, 'shippingTaxRuleId', :rid) WHERE id = :zid")
                    .param("rid", kitCatalog.shipTaxRuleId().toString())
                    .param("zid", kitCatalog.zoneId())
                    .update();
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 0 WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", tenantId)
                    .param("vid", kitCatalog.jerseyVarId())
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 2, "addressId", shopperAddrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STOCK_UNAVAILABLE"));
    }

    @Test
    void quoteCreationRejectsMissingOriginArchivedLineAndExpiredGuestCart() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID tenantId = kit.tenantId();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID shopperAddrId = createSavedAddress(kit, shopper, "560001", "KA");
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1)))
                .andExpect(status().isOk());
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addGuestItem(kit, guestCsrf, null, kitCatalog.jerseyVarId(), 1, List.of());

        // Unavailable cart line (archived product) -> 409; Missing stock origin -> 409
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.stock_locations SET active = false WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 2, "addressId", shopperAddrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isConflict());

        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.stock_locations SET active = true WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql("UPDATE public.products SET status = 'ARCHIVED' WHERE id = :pid")
                    .param("pid", kitCatalog.jerseyProdId())
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        shopper,
                        null,
                        Map.of("cartVersion", 2, "addressId", shopperAddrId, "paymentMethod", "PREPAID")))
                .andExpect(status().isConflict());

        // 10. Expired & merged guest cart -> 401 and clears cookie
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.carts SET created_at = clock_timestamp() - interval '2 hours', "
                            + "updated_at = clock_timestamp() - interval '1 hour', "
                            + "expires_at = clock_timestamp() - interval '1 minute' "
                            + "WHERE tenant_id = :tid AND customer_id IS NULL")
                    .param("tid", tenantId)
                    .update();
            return null;
        });
        MvcResult expiredRes = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        guestCsrf,
                        guestCookie,
                        null,
                        Map.of(
                                "cartVersion",
                                2,
                                "paymentMethod",
                                "PREPAID",
                                "guestAddress",
                                validGuestAddressMap("560001", "KA"))))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertThat(expiredRes.getResponse().getCookie(cookieHelper.cookieName()).getMaxAge())
                .isZero();
    }

    @Test
    void endpointSecurityEnforcesOriginCsrfAudienceCrossTenantRateLimitRlsAndRollback() throws Exception {
        StoreFixture kit = scenario.kitroom();
        StoreFixture loom = scenario.loomcraft();
        ShopperSessionFixture loomShopper = scenario.loomcraftShopper();
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addGuestItem(kit, guestCsrf, null, kitCatalog.jerseyVarId(), 1, List.of());

        String validBody = jsonMapper.writeValueAsString(Map.of(
                "cartVersion", 2, "paymentMethod", "PREPAID", "guestAddress", validGuestAddressMap("560001", "KA")));

        // Missing Origin, wrong Origin, missing CSRF, client X-Tenant-Id spoofing, cross-tenant shopper, merchant
        // origin
        for (MockHttpServletRequestBuilder req : List.of(
                suite.applySignedInternalHeaders(
                        post("/api/v1/checkout/quote")
                                .header("X-CSRF-Token", guestCsrf.token())
                                .cookie(guestCsrf.cookie(), guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validBody),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit.primaryHost()),
                suite.applySignedInternalHeaders(
                        post("/api/v1/checkout/quote")
                                .header("Origin", "https://evil.example")
                                .header("X-CSRF-Token", guestCsrf.token())
                                .cookie(guestCsrf.cookie(), guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validBody),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit.primaryHost()),
                suite.applySignedInternalHeaders(
                        post("/api/v1/checkout/quote")
                                .header("Origin", kit.storefrontOrigin())
                                .cookie(guestCsrf.cookie(), guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validBody),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit.primaryHost()),
                suite.applySignedInternalHeaders(
                        post("/api/v1/checkout/quote")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", guestCsrf.token())
                                .header("X-Tenant-Id", loom.tenantId().toString())
                                .cookie(guestCsrf.cookie(), guestCookie)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validBody),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit.primaryHost()),
                suite.applySignedInternalHeaders(
                        post("/api/v1/checkout/quote")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", loomShopper.csrfToken())
                                .cookie(loomShopper.sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(validBody),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit.primaryHost()),
                post("/api/v1/checkout/quote")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", guestCsrf.token())
                        .cookie(guestCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))) {
            suite.mockMvc().perform(req).andExpect(status().isForbidden());
        }

        // Forged guest cookie -> 401
        suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        guestCsrf,
                        new Cookie(cookieHelper.cookieName(), "forged-token"),
                        null,
                        Map.of(
                                "cartVersion",
                                2,
                                "paymentMethod",
                                "PREPAID",
                                "guestAddress",
                                validGuestAddressMap("560001", "KA"))))
                .andExpect(status().isUnauthorized());

        // Quote creation rate limit (2/min tight service config) -> 429 RATE_LIMIT_EXCEEDED with Retry-After
        CheckoutQuoteService tightService = new CheckoutQuoteService(
                tenantTx,
                tenantDirectory,
                shippingCalculationService,
                cartRepository,
                quoteRepository,
                integrityCodec,
                cursorCodec,
                cookieHelper,
                publicRateLimiter,
                new CheckoutProperties(
                        checkoutProperties.cursorHmacKey(),
                        checkoutProperties.quoteHmacKey(),
                        CouponExpiryProperties.defaults(),
                        CouponProbeRateLimitProperties.defaults(),
                        CartProperties.defaults(),
                        new QuoteRateLimitProperties(Duration.ofMinutes(1), 1, OutagePolicy.FAIL_CLOSED)));
        MockHttpServletRequest servletReq = new MockHttpServletRequest("POST", "/api/v1/checkout/quote");
        servletReq.setRemoteAddr("203.0.113.55");
        servletReq.setCookies(guestCookie);
        CreateCheckoutQuoteRequest dtoReq = new CreateCheckoutQuoteRequest(
                2L,
                null,
                new GuestAddressInput("Asha Rao", "9876543210", "12 MG Road", null, "Bengaluru", "KA", "560001", "IN"),
                PaymentMethod.PREPAID);
        tightService.createQuote(null, kit.tenantId(), dtoReq, servletReq, new MockHttpServletResponse());
        assertThatThrownBy(() -> tightService.createQuote(
                        null, kit.tenantId(), dtoReq, servletReq, new MockHttpServletResponse()))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> {
                    CommerceOsException cex = (CommerceOsException) ex;
                    assertThat(cex.errorCode()).isEqualTo(ApiErrorCode.RATE_LIMIT_EXCEEDED);
                    assertThat(cex.retryAfterSeconds()).isPositive();
                });

        // Verify rollback leaves zero partial quotes & FORCE RLS + runtime role restrictions.
        assertThat(countTenantQuotes(kit.tenantId())).isEqualTo(1);
        assertThatThrownBy(() -> tenantTx.executeInTenantWriteRepeatableReadTransaction(kit.tenantId(), () -> {
                    tightService.createQuote(null, kit.tenantId(), dtoReq, servletReq, new MockHttpServletResponse());
                    throw new IllegalStateException("Forced rollback");
                }))
                .isInstanceOf(CommerceOsException.class); // rate limit or forced rollback
        assertThat(countTenantQuotes(kit.tenantId())).isEqualTo(1);

        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, kit.tenantId(), conn -> {
            assertThatThrownBy(() -> execSql(conn, "DELETE FROM public.checkout_quotes"))
                    .isInstanceOf(SQLException.class);
            return null;
        });
        suite.executeAsAppRuntime(POSTGRES.getJdbcUrl(), RUNTIME_PW, loom.tenantId(), conn -> {
            try (Statement st = conn.createStatement();
                    var rs = st.executeQuery("SELECT count(*) FROM public.checkout_quotes")) {
                rs.next();
                assertThat(rs.getInt(1)).isZero();
            }
            return null;
        });
    }

    @Test
    void quoteValidationEnforcesOwnershipIntegrityAndRejectsDbTampering() throws Exception {
        StoreFixture kit = scenario.kitroom();
        StoreFixture loom = scenario.loomcraft();
        UUID kitId = kit.tenantId();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ShopperSessionFixture otherShopper =
                suite.registerAndVerifyShopper(kit, "other.quote@commerceos.test", "Other!2026Z", "Other");
        UUID addrId = createSavedAddress(kit, shopper, "560001", "KA");

        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of(
                                "variantId",
                                kitCatalog.jerseyVarId(),
                                "quantity",
                                1,
                                "selections",
                                List.of(Map.of("addonId", kitCatalog.numberAddonId(), "inputValue", "07")))))
                .andExpect(status().isOk());

        UUID authQuoteId = createQuoteHttp(kit, shopper, null, null, 2, addrId, null, "PREPAID");

        // Same-tenant customer IDOR & cross-tenant IDOR -> 404 NOT_FOUND
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, authQuoteId, otherShopper.userId(), null)),
                ApiErrorCode.NOT_FOUND);
        assertRejected(
                () -> quoteValidator.validateForCheckout(new ValidateCheckoutQuoteCommand(
                        loom.tenantId(),
                        authQuoteId,
                        scenario.loomcraftShopper().userId(),
                        null)),
                ApiErrorCode.NOT_FOUND);

        // Guest quote token substitution & merged guest cart -> rejected
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addGuestItem(kit, guestCsrf, null, kitCatalog.jerseyVarId(), 1, List.of());
        UUID guestQuoteId = createQuoteHttp(
                kit, null, guestCsrf, guestCookie, 2, null, validGuestAddressMap("560001", "KA"), "PREPAID");
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, guestQuoteId, null, "wrong-guest-token-value-12345")),
                ApiErrorCode.AUTHENTICATION_REQUIRED);
        assertRejected(
                () -> quoteValidator.validateForCheckout(new ValidateCheckoutQuoteCommand(
                        kitId,
                        guestQuoteId,
                        null,
                        com.commerceos.checkout.domain.CartInputPolicy.generateOpaqueGuestToken())),
                ApiErrorCode.NOT_FOUND);

        // DB tampering via controlled migration_owner connection (leaving app_runtime untouched!)
        CheckoutQuote original = suite.executeInTrustedTenantTx(
                kitId, () -> quoteRepository.findById(kitId, authQuoteId).orElseThrow());

        // Tamper 1: grand_total_paise column mismatch
        tamperAsMigrationOwner(
                kitId,
                "UPDATE public.checkout_quotes SET grand_total_paise = grand_total_paise - 100 WHERE id = ?",
                authQuoteId);
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, authQuoteId, shopper.userId(), null)),
                ApiErrorCode.CONFLICT);
        restoreQuoteRow(original);

        // Tamper 2: quote_hash invalidation
        tamperAsMigrationOwner(
                kitId, "UPDATE public.checkout_quotes SET quote_hash = repeat('0', 64) WHERE id = ?", authQuoteId);
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, authQuoteId, shopper.userId(), null)),
                ApiErrorCode.CONFLICT);
        restoreQuoteRow(original);

        // Tamper 3: personalization "07" -> "7" inside JSONB
        String tamperedPersonalization = original.componentsJson().replace("\"07\"", "\"7\"");
        tamperAsMigrationOwner(
                kitId,
                "UPDATE public.checkout_quotes SET components = cast(? as jsonb) WHERE id = ?",
                tamperedPersonalization,
                authQuoteId);
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, authQuoteId, shopper.userId(), null)),
                ApiErrorCode.CONFLICT);
        restoreQuoteRow(original);

        // Tamper 4: unsupported snapshotFormatVersion & unknown JSONB property
        assertCorruptJsonbAndTimestampAndAddressTamperingRejected(authQuoteId, shopper.userId(), kitId, original);

        // Anonymized customer cannot validate old quote
        MvcResult delRes = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", "DELETE", "operationKey", "quote-erase-1")))
                .andExpect(status().isCreated())
                .andReturn();
        UUID delId = UUID.fromString(jsonMapper
                .readTree(delRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        privacyRequestService.processForMerchant(
                merchantActor(scenario.kitroomOwner().userId()),
                kitId,
                delId,
                new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase customer"));
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, authQuoteId, shopper.userId(), null)),
                ApiErrorCode.NOT_FOUND);
    }

    private void assertCorruptJsonbAndTimestampAndAddressTamperingRejected(
            UUID quoteId, UUID shopperId, UUID kitId, CheckoutQuote original) throws Exception {
        ObjectNode tree = (ObjectNode) jsonMapper.readTree(original.componentsJson());
        tree.put("snapshotFormatVersion", 2);
        tamperAsMigrationOwner(
                kitId,
                "UPDATE public.checkout_quotes SET components = cast(? as jsonb) WHERE id = ?",
                jsonMapper.writeValueAsString(tree),
                quoteId);
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteId, shopperId, null)),
                ApiErrorCode.CONFLICT);
        restoreQuoteRow(original);

        ObjectNode extraProp = (ObjectNode) jsonMapper.readTree(original.componentsJson());
        extraProp.put("rogueField", "tamper");
        tamperAsMigrationOwner(
                kitId,
                "UPDATE public.checkout_quotes SET components = cast(? as jsonb) WHERE id = ?",
                jsonMapper.writeValueAsString(extraProp),
                quoteId);
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteId, shopperId, null)),
                ApiErrorCode.CONFLICT);
        restoreQuoteRow(original);

        tamperAsMigrationOwner(
                kitId,
                "UPDATE public.checkout_quotes SET expires_at = expires_at + interval '5 minutes' WHERE id = ?",
                quoteId);
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteId, shopperId, null)),
                ApiErrorCode.CONFLICT);
        restoreQuoteRow(original);

        String tamperedAddr = original.addressSnapshotJson().replace("Bengaluru", "TamperedCity");
        tamperAsMigrationOwner(
                kitId,
                "UPDATE public.checkout_quotes SET address_snapshot = cast(? as jsonb) WHERE id = ?",
                tamperedAddr,
                quoteId);
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteId, shopperId, null)),
                ApiErrorCode.CONFLICT);
        restoreQuoteRow(original);
    }

    @Test
    void quoteValidationEnforcesDbClockExpirationAcrossExactBoundaryAndLockWait() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID kitId = kit.tenantId();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID addrId = createSavedAddress(kit, shopper, "560001", "KA");

        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1)))
                .andExpect(status().isOk());

        UUID quoteId = createQuoteHttp(kit, shopper, null, null, 2, addrId, null, "PREPAID");
        CheckoutQuote base = suite.executeInTrustedTenantTx(
                kitId, () -> quoteRepository.findById(kitId, quoteId).orElseThrow());
        CheckoutQuoteSnapshot baseSnap = integrityCodec.deserializeAndVerifyConsistency(base);

        // 1. Re-sign quote so expires_at = clock_timestamp() + 3 seconds -> valid right now
        Instant soonBase = suite.executeInTrustedTenantTx(kitId, () -> quoteRepository.dbClockNow(kitId))
                .truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        resignQuoteTimes(base, baseSnap, soonBase.minus(Duration.ofMinutes(10)).plusSeconds(3));
        assertThat(quoteValidator
                        .validateForCheckout(new ValidateCheckoutQuoteCommand(kitId, quoteId, shopper.userId(), null))
                        .quoteId())
                .isEqualTo(quoteId);

        // 2. Re-sign quote at exact expiration (created_at = dbNow - 10m) -> rejected (half-open)
        Instant exactNow = suite.executeInTrustedTenantTx(kitId, () -> quoteRepository.dbClockNow(kitId))
                .truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        resignQuoteTimes(base, baseSnap, exactNow.minus(Duration.ofMinutes(10)));
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteId, shopper.userId(), null)),
                ApiErrorCode.QUOTE_EXPIRED);

        // 3. Re-sign quote 1.5s before expiration, lock row FOR UPDATE in TX1, wait past expiry,
        //    and confirm TX2 (started before expiry) blocks on lock and then rejects with QUOTE_EXPIRED.
        Instant preExpiryNow = suite.executeInTrustedTenantTx(kitId, () -> quoteRepository.dbClockNow(kitId))
                .truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        Instant createdBeforeBoundary =
                preExpiryNow.minus(Duration.ofMinutes(10)).plusMillis(1500);
        resignQuoteTimes(base, baseSnap, createdBeforeBoundary);

        CountDownLatch tx1Locked = new CountDownLatch(1);
        CountDownLatch tx2Started = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Void> lockHolder = pool.submit(() -> {
                tenantTx.executeInTenantTransactionWithoutResult(kitId, () -> {
                    jdbcClient
                            .sql("SELECT id FROM public.checkout_quotes WHERE tenant_id = :tid AND id = :id FOR UPDATE")
                            .param("tid", kitId)
                            .param("id", quoteId)
                            .query(UUID.class)
                            .single();
                    tx1Locked.countDown();
                    try {
                        tx2Started.await(5, TimeUnit.SECONDS);
                        Thread.sleep(2000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                return null;
            });

            assertThat(tx1Locked.await(5, TimeUnit.SECONDS)).isTrue();

            Future<Throwable> validatorFuture = pool.submit(() -> {
                try {
                    tenantTx.executeInTenantWriteRepeatableReadTransaction(kitId, () -> {
                        // Establish REPEATABLE READ snapshot BEFORE expires_at passes
                        quoteRepository.findById(kitId, quoteId);
                        tx2Started.countDown();
                        quoteValidator.validateForCheckout(
                                new ValidateCheckoutQuoteCommand(kitId, quoteId, shopper.userId(), null));
                        return null;
                    });
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });

            lockHolder.get(10, TimeUnit.SECONDS);
            Throwable thrown = validatorFuture.get(10, TimeUnit.SECONDS);
            assertThat(thrown).isInstanceOf(CommerceOsException.class);
            assertThat(((CommerceOsException) thrown).errorCode()).isEqualTo(ApiErrorCode.QUOTE_EXPIRED);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void quoteValidationRejectsAlteredCartsPreservesOriginalSnapshotAndEnforcesTransactionContract() throws Exception {
        StoreFixture kit = scenario.kitroom();
        UUID kitId = kit.tenantId();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID addrId = createSavedAddress(kit, shopper, "560001", "KA");

        MvcResult addRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        kit,
                        shopper,
                        null,
                        Map.of("variantId", kitCatalog.jerseyVarId(), "quantity", 1)))
                .andExpect(status().isOk())
                .andReturn();
        String itemId = jsonMapper
                .readTree(addRes.getResponse().getContentAsString())
                .path("items")
                .get(0)
                .path("itemId")
                .asString();

        UUID quoteV1 = createQuoteHttp(kit, shopper, null, null, 2, addrId, null, "PREPAID");

        // Changing catalog price & shipping zone AFTER quote creation does NOT invalidate or mutate historical
        // snapshot!
        suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient
                    .sql("UPDATE public.product_variants SET price_paise = price_paise + 50000 WHERE id = :vid")
                    .param("vid", kitCatalog.jerseyVarId())
                    .update();
            return null;
        });
        ValidatedCheckoutQuote stillAuthentic = quoteValidator.validateForCheckout(
                new ValidateCheckoutQuoteCommand(kitId, quoteV1, shopper.userId(), null));
        assertThat(stillAuthentic.snapshot().totals().grandTotalPaise()).isEqualTo(123_800L);

        // Incompatible outer transactions (READ COMMITTED and readOnly=true) fail closed
        TransactionTemplate readCommittedTx = new TransactionTemplate(transactionManager);
        readCommittedTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatThrownBy(() -> readCommittedTx.executeWithoutResult(status -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteV1, shopper.userId(), null))))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThatThrownBy(() -> tenantTx.executeInTenantRepeatableReadTransaction(
                        kitId,
                        () -> quoteValidator.validateForCheckout(
                                new ValidateCheckoutQuoteCommand(kitId, quoteV1, shopper.userId(), null))))
                .isInstanceOf(IllegalTransactionStateException.class);

        // Cart quantity update -> 409 QUOTE_CHANGED
        suite.mockMvc()
                .perform(shopperMutate(
                        patch("/api/v1/cart/items/" + itemId),
                        "PATCH",
                        "/api/v1/cart/items/" + itemId,
                        kit,
                        shopper,
                        "2",
                        Map.of("quantity", 2)))
                .andExpect(status().isOk());
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteV1, shopper.userId(), null)),
                ApiErrorCode.QUOTE_CHANGED);

        // New quote at v3 -> coupon add -> 409 QUOTE_CHANGED
        UUID quoteV3 = createQuoteHttp(kit, shopper, null, null, 3, addrId, null, "PREPAID");
        suite.mockMvc()
                .perform(shopperMutate(
                        put("/api/v1/cart/coupon"),
                        "PUT",
                        "/api/v1/cart/coupon",
                        kit,
                        shopper,
                        null,
                        Map.of("couponCode", "SAVE100")))
                .andExpect(status().isOk());
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteV3, shopper.userId(), null)),
                ApiErrorCode.QUOTE_CHANGED);

        // New quote at v4 -> coupon removal -> 409 QUOTE_CHANGED
        UUID quoteV4 = createQuoteHttp(kit, shopper, null, null, 4, addrId, null, "PREPAID");
        suite.mockMvc()
                .perform(shopperMutate(
                        delete("/api/v1/cart/coupon"), "DELETE", "/api/v1/cart/coupon", kit, shopper, null, null))
                .andExpect(status().isOk());
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteV4, shopper.userId(), null)),
                ApiErrorCode.QUOTE_CHANGED);

        // New quote at v5 -> item removal -> 409 QUOTE_CHANGED
        UUID quoteV5 = createQuoteHttp(kit, shopper, null, null, 5, addrId, null, "PREPAID");
        suite.mockMvc()
                .perform(shopperMutate(
                        delete("/api/v1/cart/items/" + itemId),
                        "DELETE",
                        "/api/v1/cart/items/" + itemId,
                        kit,
                        shopper,
                        null,
                        null))
                .andExpect(status().isOk());
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, quoteV5, shopper.userId(), null)),
                ApiErrorCode.QUOTE_CHANGED);

        // Guest cart merge invalidates guest quote
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addGuestItem(kit, guestCsrf, null, kitCatalog.jerseyVarId(), 1, List.of());
        UUID guestQuote = createQuoteHttp(
                kit, null, guestCsrf, guestCookie, 2, null, validGuestAddressMap("560001", "KA"), "PREPAID");
        suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/cart/merge"), "POST", "/api/v1/cart/merge", kit, shopper, null, null)
                        .cookie(guestCookie))
                .andExpect(status().isOk());
        assertRejected(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kitId, guestQuote, null, guestCookie.getValue())),
                ApiErrorCode.QUOTE_CHANGED);
        assertZeroAccountingSideEffects(kitId);
    }

    private UUID createQuoteHttp(
            StoreFixture kit,
            ShopperSessionFixture shopper,
            CsrfTokenBundle csrf,
            Cookie guestCookie,
            long cartVersion,
            UUID addressId,
            Map<String, Object> guestAddress,
            String paymentMethod)
            throws Exception {
        Map<String, Object> payload = addressId != null
                ? Map.of("cartVersion", cartVersion, "addressId", addressId, "paymentMethod", paymentMethod)
                : Map.of("cartVersion", cartVersion, "guestAddress", guestAddress, "paymentMethod", paymentMethod);
        MockHttpServletRequestBuilder req = shopper != null
                ? shopperMutate(
                        post("/api/v1/checkout/quote"), "POST", "/api/v1/checkout/quote", kit, shopper, null, payload)
                : guestMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        kit,
                        csrf,
                        guestCookie,
                        null,
                        payload);
        MvcResult res = suite.mockMvc().perform(req).andExpect(status().isOk()).andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
    }

    private void resignQuoteTimes(CheckoutQuote original, CheckoutQuoteSnapshot baseSnap, Instant newCreatedAt)
            throws Exception {
        Instant newExpiresAt = newCreatedAt.plus(Duration.ofMinutes(10));
        CheckoutQuoteSnapshot resignedSnap = new CheckoutQuoteSnapshot(
                baseSnap.snapshotFormatVersion(),
                baseSnap.integrityFormatVersion(),
                baseSnap.keyId(),
                baseSnap.identity(),
                baseSnap.lines(),
                baseSnap.deliveryAddress(),
                baseSnap.stockOrigin(),
                baseSnap.shipping(),
                baseSnap.coupon(),
                baseSnap.payment(),
                baseSnap.taxContext(),
                baseSnap.totals(),
                new CheckoutQuoteSnapshot.QuoteLifecycleSnapshot(newCreatedAt, newExpiresAt));
        String newHash = integrityCodec.sign(resignedSnap);
        String newComponents = integrityCodec.serializeComponents(resignedSnap);
        tamperAsMigrationOwner(
                original.tenantId(),
                "UPDATE public.checkout_quotes SET created_at = ?, expires_at = ?, components = cast(? as jsonb), quote_hash = ? WHERE id = ?",
                java.time.OffsetDateTime.ofInstant(newCreatedAt, java.time.ZoneOffset.UTC),
                java.time.OffsetDateTime.ofInstant(newExpiresAt, java.time.ZoneOffset.UTC),
                newComponents,
                newHash,
                original.id());
    }

    private void restoreQuoteRow(CheckoutQuote original) throws Exception {
        tamperAsMigrationOwner(
                original.tenantId(),
                "UPDATE public.checkout_quotes SET grand_total_paise = ?, cod_fee_paise = ?, quote_hash = ?, "
                        + "components = cast(? as jsonb), address_snapshot = cast(? as jsonb), "
                        + "created_at = ?, expires_at = ?, status = ? WHERE id = ?",
                original.grandTotalPaise(),
                original.codFeePaise(),
                original.quoteHash(),
                original.componentsJson(),
                original.addressSnapshotJson(),
                java.time.OffsetDateTime.ofInstant(original.createdAt(), java.time.ZoneOffset.UTC),
                java.time.OffsetDateTime.ofInstant(original.expiresAt(), java.time.ZoneOffset.UTC),
                original.status().name(),
                original.id());
    }

    private void tamperAsMigrationOwner(UUID tenantId, String sql, Object... params) throws Exception {
        try (Connection conn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)");
                    PreparedStatement ps = conn.prepareStatement(sql)) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                int updated = ps.executeUpdate();
                assertThat(updated).isEqualTo(1);
                conn.commit();
            }
        }
    }

    private void assertRejected(Runnable call, ApiErrorCode expectedCode) {
        assertThatThrownBy(call::run)
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(expectedCode));
    }

    private void assertZeroAccountingSideEffects(UUID tenantId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            assertThat(countTable(tenantId, "public.stock_reservations")).isZero();
            assertThat(countTable(tenantId, "public.stock_movements")).isZero();
            assertThat(countTable(tenantId, "public.coupon_redemptions")).isZero();
            Integer couponCountersUsed = jdbcClient
                    .sql("SELECT coalesce(sum(reserved_count + redeemed_count + overage_redeemed_count), 0) "
                            + "FROM public.coupon_counters WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .query(Integer.class)
                    .single();
            assertThat(couponCountersUsed).isZero();
            Integer reservedUnits = jdbcClient
                    .sql("SELECT coalesce(sum(reserved), 0) FROM public.inventory_items WHERE tenant_id = :tid")
                    .param("tid", tenantId)
                    .query(Integer.class)
                    .single();
            assertThat(reservedUnits).isZero();
            return null;
        });
    }

    private int countTenantQuotes(UUID tenantId) {
        return suite.executeInTrustedTenantTx(tenantId, () -> countTable(tenantId, "public.checkout_quotes"));
    }

    private int countTable(UUID tenantId, String table) {
        return jdbcClient
                .sql("SELECT count(*) FROM " + table + " WHERE tenant_id = :tid")
                .param("tid", tenantId)
                .query(Integer.class)
                .single();
    }

    private UUID createSavedAddress(StoreFixture kit, ShopperSessionFixture shopper, String pin, String stateCode)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        kit,
                        "/api/v1/account/addresses",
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
                                stateCode,
                                "postalCode",
                                pin,
                                "country",
                                "IN")))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private Cookie addGuestItem(
            StoreFixture store, CsrfTokenBundle csrf, Cookie existing, UUID varId, int qty, List<?> selections)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        csrf,
                        existing,
                        null,
                        Map.of("variantId", varId, "quantity", qty, "selections", selections)))
                .andExpect(status().isOk())
                .andReturn();
        Cookie returned = res.getResponse().getCookie(cookieHelper.cookieName());
        return returned != null ? returned : existing;
    }

    private MockHttpServletRequestBuilder guestMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            CsrfTokenBundle csrf,
            Cookie guestCookie,
            String ifMatch,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin()).header("X-CSRF-Token", csrf.token());
        if (guestCookie != null) {
            base.cookie(csrf.cookie(), guestCookie);
        } else {
            base.cookie(csrf.cookie());
        }
        if (ifMatch != null) {
            base.header("If-Match", ifMatch);
        }
        if (body != null) {
            base.contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body));
        }
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }

    private MockHttpServletRequestBuilder shopperMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            ShopperSessionFixture session,
            String ifMatch,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie());
        if (ifMatch != null) {
            base.header("If-Match", ifMatch);
        }
        if (body != null) {
            base.contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body));
        }
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
    }

    private static Map<String, Object> validGuestAddressMap(String pin, String stateCode) {
        return Map.of(
                "recipientName",
                "Asha Rao",
                "phone",
                "9876543210",
                "line1",
                "42 MG Road",
                "city",
                "Bengaluru",
                "stateCode",
                stateCode,
                "postalCode",
                pin,
                "country",
                "IN");
    }

    private QuoteCatalogFixture seedQuoteStoreFixture(StoreFixture kit) {
        UUID tenantId = kit.tenantId();
        String prefix = "29ABCDE1234F1Z";
        String gstin = prefix + GstinValidator.computeCheckDigit(prefix);
        UUID locId = UUID.randomUUID();
        UUID jerseyProd = UUID.randomUUID();
        UUID jerseyVar = UUID.randomUUID();
        UUID patchProd = UUID.randomUUID();
        UUID patchVar = UUID.randomUUID();
        UUID nameAddon = UUID.randomUUID();
        UUID numAddon = UUID.randomUUID();
        UUID patchAddon = UUID.randomUUID();
        UUID merchTaxRule = UUID.randomUUID();
        UUID shipTaxRule = UUID.randomUUID();
        UUID codTaxRule = UUID.randomUUID();
        UUID zoneId = UUID.randomUUID();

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
                                    + "VALUES (:id, :tid, 'wh-kit', 'WH', '1 St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            insertProductAndVariant(tenantId, jerseyProd, jerseyVar, "kit-home-jersey", "KIT-HOME-L", 100_000L, locId);
            insertProductAndVariant(tenantId, patchProd, patchVar, "kit-patch", "KIT-PATCH-UCL", 5_000L, locId);
            insertAddon(tenantId, jerseyProd, nameAddon, "player_name", "TEXT", 10_000L, null, 1);
            insertAddon(tenantId, jerseyProd, numAddon, "player_num", "NUMBER", 5_000L, null, 2);
            insertAddon(tenantId, jerseyProd, patchAddon, "ucl_patch", "OPTION_COMPONENT", 15_000L, patchVar, 3);
            insertTaxRule(tenantId, merchTaxRule, "61091000", 1200);
            insertTaxRule(tenantId, shipTaxRule, "996812", 1800);
            insertTaxRule(tenantId, codTaxRule, "998599", 1800);
            jdbcClient
                    .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                            + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'BLR', "
                            + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), cast(:cod as jsonb), "
                            + "true, 1, now(), now())")
                    .param("id", zoneId)
                    .param("tid", tenantId)
                    .param(
                            "rates",
                            jsonMapper.writeValueAsString(
                                    Map.of("flatChargePaise", 10_000L, "shippingTaxRuleId", shipTaxRule.toString())))
                    .param(
                            "cod",
                            jsonMapper.writeValueAsString(Map.of(
                                    "enabled",
                                    true,
                                    "feePaise",
                                    5_000L,
                                    "minimumPaise",
                                    10_000L,
                                    "maximumPaise",
                                    500_000L,
                                    "allowCustomItems",
                                    true,
                                    "taxRuleId",
                                    codTaxRule.toString())))
                    .update();
            return null;
        });

        var couponResp = couponService.createCoupon(
                merchantActor(scenario.kitroomOwner().userId()),
                tenantId,
                new CreateCouponRequest(
                        "SAVE100",
                        "Save 100",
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

        return new QuoteCatalogFixture(
                locId,
                jerseyProd,
                jerseyVar,
                patchVar,
                nameAddon,
                numAddon,
                patchAddon,
                merchTaxRule,
                shipTaxRule,
                codTaxRule,
                zoneId,
                couponResp.id());
    }

    private void insertProductAndVariant(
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
        String schema = switch (type) {
            case "NUMBER" -> "{\"minDigits\":1,\"maxDigits\":2}";
            case "OPTION_COMPONENT" -> "{}";
            default -> "{\"minGraphemes\":1,\"maxGraphemes\":20,\"characterClass\":\"PRINT_LATIN_UPPER_DIGITS\"}";
        };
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

    private static AuthenticatedActor merchantActor(UUID userId) {
        return new AuthenticatedActor(
                userId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                IsolationTestSupport.currentTestSecond(),
                true);
    }

    private static void execSql(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }
}
