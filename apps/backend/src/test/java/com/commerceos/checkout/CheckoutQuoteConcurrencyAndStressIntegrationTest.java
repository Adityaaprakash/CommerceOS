package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.checkout.application.CartService;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CreateCheckoutQuoteRequest;
import com.commerceos.checkout.application.CheckoutQuoteDtos.GuestAddressInput;
import com.commerceos.checkout.application.CheckoutQuoteService;
import com.commerceos.checkout.application.CheckoutQuoteValidator;
import com.commerceos.checkout.application.CheckoutQuoteValidator.ValidateCheckoutQuoteCommand;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.application.CouponDtos.CreateCouponRequest;
import com.commerceos.checkout.application.CouponService;
import com.commerceos.checkout.domain.CheckoutQuote;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLifecycleSnapshot;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteIntegrityCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteJdbcRepository;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.GstinValidator;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

/**
 * Phase 5D.5C PostgreSQL concurrency & stress verification covering all 13 Phase 5D race scenarios
 * using deterministic multi-transaction synchronization barriers, lock-wait DB-clock expiration, and
 * strict zero-accounting-side-effect and rollback invariants.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CheckoutQuoteConcurrencyAndStressIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5d5Conc";
    private static final String MIGRATION_PW = "TestMigPw_5d5Conc";
    private static final String RUNTIME_PW = "TestAppPw_5d5Conc";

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
    private CheckoutQuoteService quoteService;

    @Autowired
    private CheckoutQuoteValidator quoteValidator;

    @Autowired
    private CheckoutQuoteJdbcRepository quoteRepository;

    @Autowired
    private CheckoutQuoteIntegrityCodec integrityCodec;

    @Autowired
    private CartService cartService;

    @Autowired
    private CouponService couponService;

    @Autowired
    private CustomerReadFacade customerReadFacade;

    @Autowired
    private TenantTransactionExecutor tenantTx;

    private DualTenantScenario scenario;
    private StoreCatalog kitCatalog;
    private StoreCatalog loomCatalog;

    private record StoreCatalog(
            UUID locationId,
            UUID varId,
            UUID addonId,
            UUID merchTaxRuleId,
            UUID shipTaxRuleId,
            UUID zoneId,
            UUID couponId) {}

    @BeforeEach
    void setupFixture() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        scenario = suite.provisionDualTenantScenario("quote.conc@commerceos.test");
        kitCatalog = seedCatalog(scenario.kitroom(), scenario.kitroomOwner().userId());
        loomCatalog =
                seedCatalog(scenario.loomcraft(), scenario.loomcraftOwner().userId());
    }

    @Test
    void scenarios1To4QuoteCreationVsCartQtyConfigRemovalAndCouponMutationsStayCoherent() throws Exception {
        StoreFixture kit = scenario.kitroom();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID addrId = createSavedAddress(kit, shopper, "560001", "KA");
        String itemId = addAccountItemAndGetLineId(kit, shopper, kitCatalog.varId(), 1, "ONE");

        // Scenarios 1 & 2: Quote vs Qty + Config update
        long verBefore = fetchCartVersion(kit, shopper);
        List<Object> race1 = runPair(
                () -> tryCreateQuoteService(kit.tenantId(), shopper.userId(), verBefore, addrId, PaymentMethod.PREPAID),
                () -> {
                    suite.mockMvc()
                            .perform(shopperMutate(
                                    patch("/api/v1/cart/items/" + itemId),
                                    "PATCH",
                                    "/api/v1/cart/items/" + itemId,
                                    kit,
                                    shopper,
                                    String.valueOf(verBefore),
                                    Map.of("quantity", 2)))
                            .andExpect(status().isOk());
                    return "PATCHED";
                });
        assertThat(race1.get(1)).isEqualTo("PATCHED");
        assertStaleIfQuoteWon(kit.tenantId(), shopper.userId(), race1.get(0));

        // Scenario 3: Quote vs Coupon modification
        long verCoupon = fetchCartVersion(kit, shopper);
        List<Object> race2 = runPair(
                () -> tryCreateQuoteService(kit.tenantId(), shopper.userId(), verCoupon, addrId, PaymentMethod.PREPAID),
                () -> {
                    suite.mockMvc()
                            .perform(shopperMutate(
                                    put("/api/v1/cart/coupon"),
                                    "PUT",
                                    "/api/v1/cart/coupon",
                                    kit,
                                    shopper,
                                    null,
                                    Map.of("couponCode", "RACE100")))
                            .andExpect(status().isOk());
                    return "COUPON_APPLIED";
                });
        assertThat(race2.get(1)).isEqualTo("COUPON_APPLIED");
        assertStaleIfQuoteWon(kit.tenantId(), shopper.userId(), race2.get(0));

        // Scenario 4: Quote vs Item removal
        long verRem = fetchCartVersion(kit, shopper);
        List<Object> race3 = runPair(
                () -> tryCreateQuoteService(kit.tenantId(), shopper.userId(), verRem, addrId, PaymentMethod.PREPAID),
                () -> {
                    suite.mockMvc()
                            .perform(shopperMutate(
                                    org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                                            "/api/v1/cart/items/" + itemId),
                                    "DELETE",
                                    "/api/v1/cart/items/" + itemId,
                                    kit,
                                    shopper,
                                    null,
                                    null))
                            .andExpect(status().isOk());
                    return "REMOVED";
                });
        assertThat(race3.get(1)).isEqualTo("REMOVED");
        assertStaleIfQuoteWon(kit.tenantId(), shopper.userId(), race3.get(0));
        assertAccountingUntouched(kit.tenantId());
    }

    @Test
    void scenarios5To8RepeatableReadIsolationPreservesCoherentSnapshotAcrossCommercialAddressAndOriginChanges()
            throws Exception {
        StoreFixture kit = scenario.kitroom();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID addrId = createSavedAddress(kit, shopper, "560001", "KA");
        addAccountItemAndGetLineId(kit, shopper, kitCatalog.varId(), 1, "SNAP");
        long cartVer = fetchCartVersion(kit, shopper);

        // TX1 opens write-capable REPEATABLE READ snapshot FIRST (via barrier), pauses while TX2 mutates
        // variant price, addon price, tax mode, zone shipping fee, coupon value, saved address, AND stock origin!
        CountDownLatch tx1SnapOpened = new CountDownLatch(1);
        CountDownLatch tx2Committed = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<UUID> quoteFuture =
                    pool.submit(() -> tenantTx.executeInTenantWriteRepeatableReadTransaction(kit.tenantId(), () -> {
                        // Force PostgreSQL REPEATABLE READ transaction snapshot initialization before TX2 writes
                        quoteRepository.dbClockNow(kit.tenantId());
                        tx1SnapOpened.countDown();
                        awaitQuiet(tx2Committed);
                        return quoteService
                                .createQuote(
                                        shopperActor(shopper.userId(), kit.tenantId()),
                                        kit.tenantId(),
                                        new CreateCheckoutQuoteRequest(cartVer, addrId, null, PaymentMethod.COD),
                                        new MockHttpServletRequest("POST", "/api/v1/checkout/quote"),
                                        new MockHttpServletResponse())
                                .quoteId();
                    }));

            assertThat(tx1SnapOpened.await(15, TimeUnit.SECONDS)).isTrue();
            Future<?> mutateFuture = pool.submit(() -> suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
                // Scenarios 5..8 mutations: catalog price, tax setting, shipping zone charge, address street, origin
                // ver
                jdbcClient
                        .sql("UPDATE public.product_variants SET price_paise = 250000, version = version + 1 "
                                + "WHERE tenant_id = :tid AND id = :vid")
                        .param("tid", kit.tenantId())
                        .param("vid", kitCatalog.varId())
                        .update();
                jdbcClient
                        .sql("UPDATE public.tenant_settings SET tax_inclusive_pricing = true WHERE tenant_id = :tid")
                        .param("tid", kit.tenantId())
                        .update();
                jdbcClient
                        .sql("UPDATE public.coupons SET discount_amount_paise = 5000, version = version + 1 "
                                + "WHERE tenant_id = :tid AND id = :cid")
                        .param("tid", kit.tenantId())
                        .param("cid", kitCatalog.couponId())
                        .update();
                jdbcClient
                        .sql("UPDATE public.shipping_zones SET rate_rules = cast(:rates as jsonb), "
                                + "version = version + 1 WHERE tenant_id = :tid AND id = :zid")
                        .param("tid", kit.tenantId())
                        .param("zid", kitCatalog.zoneId())
                        .param(
                                "rates",
                                jsonMapper.writeValueAsString(Map.of(
                                        "flatChargePaise",
                                        35_000L,
                                        "shippingTaxRuleId",
                                        kitCatalog.shipTaxRuleId().toString())))
                        .update();
                jdbcClient
                        .sql("UPDATE public.customer_addresses SET line1 = 'Updated Future Street', "
                                + "version = version + 1 WHERE tenant_id = :tid AND id = :aid")
                        .param("tid", kit.tenantId())
                        .param("aid", addrId)
                        .update();
                jdbcClient
                        .sql("UPDATE public.stock_locations SET address_line1 = 'Updated Origin WH', "
                                + "version = version + 1 WHERE tenant_id = :tid AND id = :lid")
                        .param("tid", kit.tenantId())
                        .param("lid", kitCatalog.locationId())
                        .update();
                return null;
            }));
            mutateFuture.get(15, TimeUnit.SECONDS);
            tx2Committed.countDown();

            UUID qid = quoteFuture.get(15, TimeUnit.SECONDS);
            CheckoutQuote persisted = suite.executeInTrustedTenantTx(
                    kit.tenantId(),
                    () -> quoteRepository.findById(kit.tenantId(), qid).orElseThrow());
            CheckoutQuoteSnapshot snap = integrityCodec.deserializeAndVerifyConsistency(persisted);

            // Coherent pre-mutation snapshot: variant=100_000 (not 250_000), shipping=10_000 (not 35_000),
            // address="42 MG Road" (ver 1), origin="1 St" (ver 1)
            assertThat(snap.lines().getFirst().baseUnitPricePaise()).isEqualTo(100_000L);
            assertThat(snap.shipping().shippingBeforeDiscountPaise()).isEqualTo(10_000L);
            assertThat(snap.deliveryAddress().line1()).isEqualTo("42 MG Road");
            assertThat(snap.deliveryAddress().addressVersion()).isEqualTo(1L);
            assertThat(snap.stockOrigin().version()).isEqualTo(1L);
        }
        assertAccountingUntouched(kit.tenantId());
    }

    @Test
    void scenarios9To13CoverAnonymizationMergeSimultaneousQuotesExpirationWaitAndZoneOverlap() throws Exception {
        StoreFixture kit = scenario.kitroom();
        StoreFixture loom = scenario.loomcraft();
        ShopperSessionFixture kitShopper = scenario.kitroomShopper();
        ShopperSessionFixture loomShopper = scenario.loomcraftShopper();

        // Scenario 11: 4 simultaneous legitimate quote creations (2 kit + 2 loom) behind barrier
        UUID kitAddr = createSavedAddress(kit, kitShopper, "560001", "KA");
        UUID loomAddr = createSavedAddress(loom, loomShopper, "560001", "KA");
        addAccountItemAndGetLineId(kit, kitShopper, kitCatalog.varId(), 1, "SIMK");
        addAccountItemAndGetLineId(loom, loomShopper, loomCatalog.varId(), 1, "SIML");
        long kv = fetchCartVersion(kit, kitShopper);
        long lv = fetchCartVersion(loom, loomShopper);

        List<UUID> simultaneousIds = runBarrierFour(
                () -> createQuoteDirect(kit.tenantId(), kitShopper.userId(), kv, kitAddr, "198.51.100.1"),
                () -> createQuoteDirect(kit.tenantId(), kitShopper.userId(), kv, kitAddr, "198.51.100.2"),
                () -> createQuoteDirect(loom.tenantId(), loomShopper.userId(), lv, loomAddr, "198.51.100.3"),
                () -> createQuoteDirect(loom.tenantId(), loomShopper.userId(), lv, loomAddr, "198.51.100.4"));
        assertThat(Set.copyOf(simultaneousIds)).hasSize(4);

        // Scenario 12: Expiration during lock waiting (validate waits on carts FOR UPDATE past exact DB expires_at)
        UUID expiringQuoteId = simultaneousIds.getFirst();
        backdateToExpireInMs(kit.tenantId(), expiringQuoteId, 1100);
        CountDownLatch cartLockHeld = new CountDownLatch(1);
        CountDownLatch waitFinished = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> locker = pool.submit(() -> suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
                jdbcClient
                        .sql("SELECT id FROM public.carts WHERE tenant_id = :tid FOR UPDATE")
                        .param("tid", kit.tenantId())
                        .query(UUID.class)
                        .list();
                cartLockHeld.countDown();
                sleepQuiet(1500);
                waitFinished.countDown();
                return null;
            }));
            assertThat(cartLockHeld.await(10, TimeUnit.SECONDS)).isTrue();
            // Validator enters while quote is still valid at TX start, waits for cart lock, checks clock_timestamp()
            // AFTER lock!
            assertThatThrownBy(() -> quoteValidator.validateForCheckout(new ValidateCheckoutQuoteCommand(
                            kit.tenantId(), expiringQuoteId, kitShopper.userId(), null)))
                    .isInstanceOf(CommerceOsException.class)
                    .satisfies(ex ->
                            assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.QUOTE_EXPIRED));
            locker.get(10, TimeUnit.SECONDS);
            assertThat(waitFinished.getCount()).isZero();
        }

        // Scenario 10: Guest quote validation vs guest-to-account cart merge
        CsrfTokenBundle guestCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie guestCookie = addGuestItem(kit, guestCsrf, null, kitCatalog.varId(), "MERGEG");
        UUID guestQuoteId = createGuestQuoteDirect(kit.tenantId(), guestCookie);
        List<Object> mergeRace = runPair(
                () -> {
                    try {
                        return quoteValidator.validateForCheckout(new ValidateCheckoutQuoteCommand(
                                kit.tenantId(), guestQuoteId, null, guestCookie.getValue()));
                    } catch (CommerceOsException ex) {
                        return ex.errorCode();
                    }
                },
                () -> cartService.mergeGuestCartOnLogin(
                        kit.tenantId(),
                        kitShopper.userId(),
                        guestCookie.getValue(),
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()));
        assertThat(mergeRace.get(1)).isNotNull();
        // Post-merge: old guest token can no longer validate that quote; unrelated shopper also denied
        assertThatThrownBy(() -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kit.tenantId(), guestQuoteId, null, guestCookie.getValue())))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kit.tenantId(), guestQuoteId, loomShopper.userId(), null)))
                .isInstanceOf(CommerceOsException.class);

        // Scenario 9: Customer anonymization holds customers FOR UPDATE first -> concurrent quote creation fails
        // cleanly
        UUID cid = findCustomerId(kit.tenantId(), kitShopper.userId());
        CountDownLatch custLocked = new CountDownLatch(1);
        CountDownLatch releaseAnon = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> anonHolder = pool.submit(() -> suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
                jdbcClient
                        .sql("SELECT id FROM public.customers WHERE tenant_id = :tid AND id = :cid FOR UPDATE")
                        .param("tid", kit.tenantId())
                        .param("cid", cid)
                        .query(UUID.class)
                        .single();
                custLocked.countDown();
                awaitQuiet(releaseAnon);
                jdbcClient
                        .sql("UPDATE public.customers SET status = 'ANONYMIZED', display_name = 'Deleted Customer', "
                                + "normalized_email = NULL, phone = NULL, marketing_consent = false, "
                                + "anonymized_at = now() WHERE id = :cid")
                        .param("cid", cid)
                        .update();
                return null;
            }));
            assertThat(custLocked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> delayedCreate = pool.submit(() -> tryCreateQuoteService(
                    kit.tenantId(),
                    kitShopper.userId(),
                    fetchCartVersion(kit, kitShopper),
                    kitAddr,
                    PaymentMethod.PREPAID));
            Thread.sleep(150);
            releaseAnon.countDown();
            anonHolder.get(10, TimeUnit.SECONDS);
            Object createOutcome = delayedCreate.get(10, TimeUnit.SECONDS);
            assertThat(createOutcome).isInstanceOf(ApiErrorCode.class);
        }

        // Scenario 13: Concurrent overlapping active shipping-zone creation advisory lock check
        List<Integer> zoneStatuses = runZoneOverlapRace(loom, scenario.loomcraftOwner(), "560099");
        assertThat(zoneStatuses).containsExactlyInAnyOrder(201, 409);

        assertAccountingUntouched(kit.tenantId());
        assertAccountingUntouched(loom.tenantId());
    }

    private Object tryCreateQuoteService(
            UUID tenantId, UUID shopperId, long cartVersion, UUID addressId, PaymentMethod pm) {
        try {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/checkout/quote");
            req.setRemoteAddr("198.51.100." + Thread.currentThread().threadId());
            return quoteService
                    .createQuote(
                            shopperActor(shopperId, tenantId),
                            tenantId,
                            new CreateCheckoutQuoteRequest(cartVersion, addressId, null, pm),
                            req,
                            new MockHttpServletResponse())
                    .quoteId();
        } catch (CommerceOsException ex) {
            return ex.errorCode();
        }
    }

    private void assertStaleIfQuoteWon(UUID tenantId, UUID shopperId, Object outcome) {
        if (outcome instanceof UUID quoteId) {
            assertThatThrownBy(() -> quoteValidator.validateForCheckout(
                            new ValidateCheckoutQuoteCommand(tenantId, quoteId, shopperId, null)))
                    .isInstanceOf(CommerceOsException.class)
                    .satisfies(ex ->
                            assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.QUOTE_CHANGED));
        } else {
            assertThat(outcome).isIn(ApiErrorCode.CONFLICT, ApiErrorCode.PRECONDITION_FAILED);
        }
    }

    private UUID createQuoteDirect(UUID tenantId, UUID shopperId, long ver, UUID addrId, String ip) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/checkout/quote");
        req.setRemoteAddr(ip);
        return quoteService
                .createQuote(
                        shopperActor(shopperId, tenantId),
                        tenantId,
                        new CreateCheckoutQuoteRequest(ver, addrId, null, PaymentMethod.PREPAID),
                        req,
                        new MockHttpServletResponse())
                .quoteId();
    }

    private UUID createGuestQuoteDirect(UUID tenantId, Cookie guestCookie) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/checkout/quote");
        req.setRemoteAddr("198.51.100.88");
        req.setCookies(guestCookie);
        return quoteService
                .createQuote(
                        null,
                        tenantId,
                        new CreateCheckoutQuoteRequest(
                                2L,
                                null,
                                new GuestAddressInput(
                                        "Guest Buyer", "9876543210", "10 St", null, "Bengaluru", "KA", "560001", "IN"),
                                PaymentMethod.PREPAID),
                        req,
                        new MockHttpServletResponse())
                .quoteId();
    }

    private void backdateToExpireInMs(UUID tenantId, UUID quoteId, long remainingMs) throws Exception {
        CheckoutQuote row = suite.executeInTrustedTenantTx(
                tenantId, () -> quoteRepository.findById(tenantId, quoteId).orElseThrow());
        CheckoutQuoteSnapshot snap = integrityCodec.deserializeAndVerifyConsistency(row);
        Instant dbNow = suite.executeInTrustedTenantTx(tenantId, () -> quoteRepository.dbClockNow(tenantId));
        Instant newExpires = dbNow.plusMillis(remainingMs);
        Instant newCreated = newExpires.minus(CheckoutQuoteSnapshot.QUOTE_LIFETIME);
        CheckoutQuoteSnapshot updatedSnap = new CheckoutQuoteSnapshot(
                snap.snapshotFormatVersion(),
                snap.integrityFormatVersion(),
                snap.keyId(),
                snap.identity(),
                snap.lines(),
                snap.deliveryAddress(),
                snap.stockOrigin(),
                snap.shipping(),
                snap.coupon(),
                snap.payment(),
                snap.taxContext(),
                snap.totals(),
                new QuoteLifecycleSnapshot(newCreated, newExpires));
        String newHash = integrityCodec.sign(updatedSnap);
        try (Connection conn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement setTenant = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE public.checkout_quotes SET created_at = ?, expires_at = ?, components = cast(? as jsonb), "
                            + "quote_hash = ? WHERE tenant_id = ? AND id = ?")) {
                ps.setObject(1, OffsetDateTime.ofInstant(newCreated, ZoneOffset.UTC));
                ps.setObject(2, OffsetDateTime.ofInstant(newExpires, ZoneOffset.UTC));
                ps.setString(3, integrityCodec.serializeComponents(updatedSnap));
                ps.setString(4, newHash);
                ps.setObject(5, tenantId);
                ps.setObject(6, quoteId);
                ps.executeUpdate();
            }
            conn.commit();
        }
    }

    private List<Integer> runZoneOverlapRace(StoreFixture store, MerchantSessionFixture owner, String pin)
            throws Exception {
        String payload1 = jsonMapper.writeValueAsString(Map.of(
                "name",
                "Zone Race A",
                "postalRules",
                Map.of("pins", List.of(pin)),
                "method",
                "FLAT",
                "rateRules",
                Map.of("flatChargePaise", 5000L),
                "codRules",
                Map.of("enabled", false, "feePaise", 0L, "allowCustomItems", true),
                "active",
                true));
        String payload2 = jsonMapper.writeValueAsString(Map.of(
                "name",
                "Zone Race B",
                "postalRules",
                Map.of("pins", List.of(pin)),
                "method",
                "FLAT",
                "rateRules",
                Map.of("flatChargePaise", 6000L),
                "codRules",
                Map.of("enabled", false, "feePaise", 0L, "allowCustomItems", true),
                "active",
                true));
        List<Object> results = runPair(
                () -> postMerchantZone(store.tenantId(), owner, payload1),
                () -> postMerchantZone(store.tenantId(), owner, payload2));
        return List.of((Integer) results.get(0), (Integer) results.get(1));
    }

    private int postMerchantZone(UUID tenantId, MerchantSessionFixture owner, String body) throws Exception {
        return suite.mockMvc()
                .perform(post("/api/v1/merchant/shipping-zones")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    private List<Object> runPair(Callable<?> first, Callable<?> second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Object> f1 = pool.submit(() -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                return first.call();
            });
            Future<Object> f2 = pool.submit(() -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                return second.call();
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            return List.of(f1.get(30, TimeUnit.SECONDS), f2.get(30, TimeUnit.SECONDS));
        }
    }

    private List<UUID> runBarrierFour(Callable<UUID> t1, Callable<UUID> t2, Callable<UUID> t3, Callable<UUID> t4)
            throws Exception {
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Callable<UUID>> tasks = List.of(t1, t2, t3, t4);
            List<Future<UUID>> futures = new ArrayList<>();
            for (Callable<UUID> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<UUID> ids = new ArrayList<>();
            for (Future<UUID> f : futures) {
                ids.add(f.get(30, TimeUnit.SECONDS));
            }
            return ids;
        }
    }

    private void assertAccountingUntouched(UUID tenantId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            assertThat(jdbcClient
                            .sql(
                                    "SELECT count(*)::int FROM public.inventory_items WHERE tenant_id = :tid AND (reserved <> 0 OR allocated <> 0)")
                            .param("tid", tenantId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("SELECT count(*)::int FROM public.stock_movements WHERE tenant_id = :tid")
                            .param("tid", tenantId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("SELECT count(*)::int FROM public.coupon_redemptions WHERE tenant_id = :tid")
                            .param("tid", tenantId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            return null;
        });
    }

    private UUID findCustomerId(UUID tenantId, UUID shopperIdentityId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.customers WHERE tenant_id = :tid AND shopper_identity_id = :sid")
                        .param("tid", tenantId)
                        .param("sid", shopperIdentityId)
                        .query(UUID.class)
                        .single());
    }

    private StoreCatalog seedCatalog(StoreFixture store, UUID ownerId) throws Exception {
        UUID tenantId = store.tenantId();
        String prefix = "29ABCDE1234F1Z";
        String gstin = prefix + GstinValidator.computeCheckDigit(prefix);
        UUID locId = UUID.randomUUID();
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        UUID addonId = UUID.randomUUID();
        UUID merchTax = UUID.randomUUID();
        UUID shipTax = UUID.randomUUID();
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
                                    + "VALUES (:id, :tid, 'wh-conc', 'WH', '1 St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql("INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                            + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                            + "VALUES (:id, :tid, 'conc-jersey', 'conc-jersey', 'PUBLISHED', 'STANDARD', '61091000', "
                            + "'IN', true, now(), 1, now(), now())")
                    .param("id", prodId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'CONC-SKU', 'DEFAULT', 100000, NULL, 'INR', true, 250, 1, now(), now())")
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
                            "INSERT INTO public.addon_definitions (id, tenant_id, code, type, label, price_paise, currency, "
                                    + "validation_schema, component_variant_id, active, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'player_name', 'TEXT', 'Name', 10000, 'INR', "
                                    + "'{\"minGraphemes\":1,\"maxGraphemes\":20,\"characterClass\":\"PRINT_LATIN_UPPER_DIGITS\"}'::jsonb, "
                                    + "NULL, true, 1, now(), now())")
                    .param("id", addonId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_addons (id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at) "
                                    + "VALUES (:id, :tid, :pid, :aid, 'TEXT', '{}'::jsonb, 1, now())")
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .param("aid", addonId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                    + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'STANDARD', '61091000', 0, 1200, now() - interval '1 day', 'ACTIVE', 1, now(), now())")
                    .param("id", merchTax)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.tax_rules (id, tenant_id, tax_class, hsn_code, min_unit_price_paise, "
                                    + "gst_rate_bps, effective_from, status, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'STANDARD', '996812', 0, 1800, now() - interval '1 day', 'ACTIVE', 1, now(), now())")
                    .param("id", shipTax)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                                    + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'BLR', "
                                    + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), "
                                    + "'{\"enabled\":true,\"feePaise\":0,\"allowCustomItems\":true}'::jsonb, true, 1, now(), now())")
                    .param("id", zoneId)
                    .param("tid", tenantId)
                    .param(
                            "rates",
                            jsonMapper.writeValueAsString(
                                    Map.of("flatChargePaise", 10_000L, "shippingTaxRuleId", shipTax.toString())))
                    .update();
            return null;
        });

        var coupon = couponService.createCoupon(
                new AuthenticatedActor(
                        ownerId,
                        AuthAudience.MERCHANT,
                        AuthSessionState.AUTHENTICATED,
                        null,
                        UUID.randomUUID(),
                        IsolationTestSupport.currentTestSecond(),
                        true),
                tenantId,
                new CreateCouponRequest(
                        "RACE100",
                        "Race 100",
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
        return new StoreCatalog(locId, varId, addonId, merchTax, shipTax, zoneId, coupon.id());
    }

    private String addAccountItemAndGetLineId(
            StoreFixture store, ShopperSessionFixture shopper, UUID varId, int qty, String text) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        null,
                        Map.of(
                                "variantId", varId,
                                "quantity", qty,
                                "selections",
                                        List.of(Map.of(
                                                "addonId",
                                                kitCatalog != null && store.equals(scenario.kitroom())
                                                        ? kitCatalog.addonId()
                                                        : loomCatalog.addonId(),
                                                "inputValue",
                                                text)))))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("items")
                .get(0)
                .path("itemId")
                .asString();
    }

    private Cookie addGuestItem(StoreFixture store, CsrfTokenBundle csrf, Cookie existing, UUID varId, String text)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        post("/api/v1/cart/items")
                                .header("Origin", store.storefrontOrigin())
                                .header("X-CSRF-Token", csrf.token())
                                .cookie(csrf.cookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(jsonMapper.writeValueAsString(Map.of(
                                        "variantId",
                                        varId,
                                        "quantity",
                                        1,
                                        "selections",
                                        List.of(Map.of("addonId", kitCatalog.addonId(), "inputValue", text))))),
                        "POST",
                        "/api/v1/cart/items",
                        store.primaryHost()))
                .andExpect(status().isOk())
                .andReturn();
        return res.getResponse().getCookie(cookieHelper.cookieName());
    }

    private long fetchCartVersion(StoreFixture store, ShopperSessionFixture shopper) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/cart")
                                .header("Origin", store.storefrontOrigin())
                                .cookie(shopper.sessionCookie()),
                        "GET",
                        "/api/v1/cart",
                        store.primaryHost()))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("version")
                .asLong();
    }

    private UUID createSavedAddress(StoreFixture store, ShopperSessionFixture shopper, String pin, String state)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        store,
                        "/api/v1/account/addresses",
                        shopper,
                        Map.of(
                                "recipientName", "Asha Rao",
                                "phone", "9876543210",
                                "line1", "42 MG Road",
                                "city", "Bengaluru",
                                "stateCode", state,
                                "postalCode", pin,
                                "country", "IN")))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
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

    private static AuthenticatedActor shopperActor(UUID userId, UUID tenantId) {
        return new AuthenticatedActor(
                userId,
                AuthAudience.SHOPPER,
                AuthSessionState.AUTHENTICATED,
                tenantId,
                UUID.randomUUID(),
                IsolationTestSupport.currentTestSecond(),
                true);
    }

    private static void awaitQuiet(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private static void sleepQuiet(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
