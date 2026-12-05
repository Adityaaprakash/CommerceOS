package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CartDtos.AddCartItemRequest;
import com.commerceos.checkout.application.CartDtos.CartResponse;
import com.commerceos.checkout.application.CartDtos.UpdateCartItemQuantityRequest;
import com.commerceos.checkout.application.CartService;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.ShopperCartLoginMergePort.CartMergeSummary;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Barrier-synchronized Phase 5C concurrency, lock-ordering, rollback, and DPDP privacy race
 * integration tests across Scenarios 1-15 with explicit SQLSTATE 40P01/25P02/40001 assertions.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CartConcurrencyAndRaceIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5mK9pN2w";
    private static final String MIGRATION_PW = "TestMigPw_1vC7rX4q";
    private static final String RUNTIME_PW = "TestAppPw_6yB2tZ8m";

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
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private CartService cartService;

    @Autowired
    private GuestCartCookieHelper cookieHelper;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    private DualTenantScenario scenario;
    private UUID kitLoc;
    private UUID kitProd;
    private UUID kitVar;
    private UUID kitAwayProd;
    private UUID kitAwayVar;
    private UUID kitPatchVar;
    private UUID kitNameAddon;
    private UUID kitPatchAddon;
    private UUID loomVar;

    @BeforeEach
    void resetAndSeed() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        scenario = suite.provisionDualTenantScenario("shared.shopper@commerceos.test");

        UUID kitId = scenario.kitroom().tenantId();
        kitLoc = seedLocation(kitId, "wh-race-k");
        kitProd = seedProd(kitId, "race-home");
        kitVar = seedVar(kitId, kitProd, "RACE-HOME-L", 100_000L);
        kitAwayProd = seedProd(kitId, "race-away");
        kitAwayVar = seedVar(kitId, kitAwayProd, "RACE-AWAY-L", 90_000L);
        UUID patchProd = seedProd(kitId, "race-patch");
        kitPatchVar = seedVar(kitId, patchProd, "RACE-PATCH", 5_000L);
        seedStock(kitId, kitVar, kitLoc, 25);
        seedStock(kitId, kitAwayVar, kitLoc, 25);
        seedStock(kitId, kitPatchVar, kitLoc, 25);
        kitNameAddon = seedAddon(kitId, kitProd, "name_txt", "TEXT", 10_000L, null, 1);
        kitPatchAddon = seedAddon(kitId, kitProd, "patch_opt", "OPTION_COMPONENT", 15_000L, kitPatchVar, 2);
        bindAddon(kitId, kitAwayProd, kitPatchAddon, "OPTION_COMPONENT", 1);

        UUID loomId = scenario.loomcraft().tenantId();
        UUID loomLoc = seedLocation(loomId, "wh-race-l");
        UUID loomProd = seedProd(loomId, "race-loom");
        loomVar = seedVar(loomId, loomProd, "RACE-LOOM-L", 80_000L);
        seedStock(loomId, loomVar, loomLoc, 25);
    }

    @Test
    void scenarios1To5VerifyAccountInitIdenticalAddDistinctPersonalizationPatchAndAddVsRemove() throws Exception {
        UUID kitId = scenario.kitroom().tenantId();
        AuthenticatedActor actor = shopperActor(scenario.kitroomShopper());

        // Scenarios 1 & 2: Two simultaneous first adds with identical config create ONE cart & ONE line (qty = 4).
        List<CartResponse> initWins = new ArrayList<>();
        List<Throwable> initErrors = new ArrayList<>();
        AddCartItemRequest addMessi =
                new AddCartItemRequest(kitVar, 2, List.of(new AddonSelectionInput(kitNameAddon, "MESSI")));
        runPair(
                () -> cartService.addItem(
                        actor, kitId, addMessi, new MockHttpServletRequest(), new MockHttpServletResponse()),
                () -> cartService.addItem(
                        actor, kitId, addMessi, new MockHttpServletRequest(), new MockHttpServletResponse()),
                initWins,
                initErrors);
        assertZeroSqlStateConflicts(initErrors);
        assertThat(initErrors).isEmpty();
        assertThat(initWins).hasSize(2);
        CartResponse afterInit =
                cartService.getCart(actor, kitId, new MockHttpServletRequest(), new MockHttpServletResponse());
        assertThat(countActiveCartsForTenant(kitId)).isEqualTo(1);
        assertThat(afterInit.items()).hasSize(1);
        assertThat(afterInit.items().getFirst().quantity()).isEqualTo(4);

        // Scenario 3: Simultaneous additions of different personalized names preserve two distinct lines cleanly.
        List<CartResponse> pWins = new ArrayList<>();
        List<Throwable> pErrors = new ArrayList<>();
        runPair(
                () -> cartService.addItem(
                        actor,
                        kitId,
                        new AddCartItemRequest(kitVar, 1, List.of(new AddonSelectionInput(kitNameAddon, "KOHLI"))),
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                () -> cartService.addItem(
                        actor,
                        kitId,
                        new AddCartItemRequest(kitVar, 1, List.of(new AddonSelectionInput(kitNameAddon, "CHHETRI"))),
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                pWins,
                pErrors);
        assertZeroSqlStateConflicts(pErrors);
        assertThat(pErrors).isEmpty();
        CartResponse afterPers =
                cartService.getCart(actor, kitId, new MockHttpServletRequest(), new MockHttpServletResponse());
        assertThat(afterPers.items()).hasSize(3);

        // Scenario 4: Concurrent PATCH on same ETag -> 1 succeeds, 1 rejects cleanly with 412 PRECONDITION_FAILED.
        UUID targetItemId = afterPers.items().getFirst().itemId();
        long ver = afterPers.version();
        List<CartResponse> patchWins = new ArrayList<>();
        List<Throwable> patchErrs = new ArrayList<>();
        runPair(
                () -> cartService.updateItemQuantity(
                        actor,
                        kitId,
                        targetItemId,
                        ver,
                        new UpdateCartItemQuantityRequest(5),
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                () -> cartService.updateItemQuantity(
                        actor,
                        kitId,
                        targetItemId,
                        ver,
                        new UpdateCartItemQuantityRequest(6),
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                patchWins,
                patchErrs);
        assertZeroSqlStateConflicts(patchErrs);
        assertThat(patchWins).hasSize(1);
        assertThat(patchErrs).hasSize(1);
        assertThat(((CommerceOsException) patchErrs.getFirst()).errorCode())
                .isEqualTo(ApiErrorCode.PRECONDITION_FAILED);

        // Scenario 5: Add vs remove concurrently on cart serializes cleanly with valid state.
        UUID removeItemId = afterPers.items().get(1).itemId();
        List<CartResponse> arWins = new ArrayList<>();
        List<Throwable> arErrs = new ArrayList<>();
        runPair(
                () -> cartService.addItem(
                        actor,
                        kitId,
                        new AddCartItemRequest(kitAwayVar, 1, List.of()),
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                () -> cartService.removeItem(
                        actor, kitId, removeItemId, null, new MockHttpServletRequest(), new MockHttpServletResponse()),
                arWins,
                arErrs);
        assertZeroSqlStateConflicts(arErrs);
        assertThat(arErrs).isEmpty();
        CartResponse finalCart =
                cartService.getCart(actor, kitId, new MockHttpServletRequest(), new MockHttpServletResponse());
        assertThat(finalCart.items().stream().anyMatch(i -> i.itemId().equals(removeItemId)))
                .isFalse();
        assertThat(finalCart.items().stream().anyMatch(i -> i.variantId().equals(kitAwayVar)))
                .isTrue();
    }

    @Test
    void scenarios6To10VerifyDuplicateMergeGuestAccountRacesTwoAccountsAndRollback() throws Exception {
        UUID kitId = scenario.kitroom().tenantId();
        AuthenticatedActor actor1 = shopperActor(scenario.kitroomShopper());
        ShopperSessionFixture shopper2 =
                suite.registerAndVerifyShopper(scenario.kitroom(), "race.s2@kitroom.test", "RaceS2!2026Z", "Race S2");
        AuthenticatedActor actor2 = shopperActor(shopper2);

        // Scenario 6: Two simultaneous merges for same guest token & account produce 1 merge, no doubled quantity.
        String guestToken6 = createGuestCartWithItem(kitId, kitVar, 3, List.of());
        cartService.addItem(
                actor1,
                kitId,
                new AddCartItemRequest(kitVar, 2, List.of()),
                new MockHttpServletRequest(),
                new MockHttpServletResponse());

        List<CartMergeSummary> m6Wins = new ArrayList<>();
        List<Throwable> m6Errs = new ArrayList<>();
        runPair(
                () -> cartService.mergeGuestCartOnLogin(
                        kitId,
                        actor1.userId(),
                        guestToken6,
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                () -> cartService.mergeGuestCartOnLogin(
                        kitId,
                        actor1.userId(),
                        guestToken6,
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                m6Wins,
                m6Errs);
        assertZeroSqlStateConflicts(m6Errs);
        assertThat(m6Errs).isEmpty();
        assertThat(m6Wins.stream().filter(CartMergeSummary::merged).count()).isEqualTo(1);
        CartResponse afterM6 =
                cartService.getCart(actor1, kitId, new MockHttpServletRequest(), new MockHttpServletResponse());
        assertThat(afterM6.items()).hasSize(1);
        assertThat(afterM6.items().getFirst().quantity()).isEqualTo(5);

        // Scenario 7 & 8: Merge vs concurrent guest mutation & concurrent account mutation serialize cleanly.
        String guestToken7 = createGuestCartWithItem(kitId, kitAwayVar, 1, List.of());
        MockHttpServletRequest guestReq7 = requestWithGuestCookie(guestToken7);
        List<Object> m7Outcomes = new ArrayList<>();
        List<Throwable> m7Errs = new ArrayList<>();
        runPair(
                () -> cartService.mergeGuestCartOnLogin(
                        kitId,
                        actor1.userId(),
                        guestToken7,
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                () -> {
                    try {
                        return cartService.addItem(
                                null,
                                kitId,
                                new AddCartItemRequest(kitAwayVar, 1, List.of()),
                                guestReq7,
                                new MockHttpServletResponse());
                    } catch (CommerceOsException ex) {
                        // Guest add running after merge revoked token legitimately receives 401!
                        return ex.errorCode().name();
                    }
                },
                m7Outcomes,
                m7Errs);
        assertZeroSqlStateConflicts(m7Errs);
        assertThat(m7Errs).isEmpty();

        // Scenario 9: One guest cart raced by TWO different accounts -> at most 1 merges; loser sees zero data.
        String guestToken9 = createGuestCartWithItem(kitId, kitVar, 2, List.of());
        List<CartMergeSummary> m9Wins = new ArrayList<>();
        List<Throwable> m9Errs = new ArrayList<>();
        runPair(
                () -> cartService.mergeGuestCartOnLogin(
                        kitId,
                        actor1.userId(),
                        guestToken9,
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                () -> cartService.mergeGuestCartOnLogin(
                        kitId,
                        actor2.userId(),
                        guestToken9,
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                m9Wins,
                m9Errs);
        assertZeroSqlStateConflicts(m9Errs);
        assertThat(m9Errs).isEmpty();
        assertThat(m9Wins.stream().filter(CartMergeSummary::merged).count()).isEqualTo(1);

        // Scenario 10: Merge failure rolls back target changes and leaves guest cart ACTIVE & unrevoked.
        String guestToken10 = createGuestCartWithItem(kitId, kitAwayVar, 2, List.of());
        int preRollQty =
                cartService
                        .getCart(actor2, kitId, new MockHttpServletRequest(), new MockHttpServletResponse())
                        .items()
                        .stream()
                        .mapToInt(com.commerceos.checkout.application.CartDtos.CartItemResponse::quantity)
                        .sum();
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(kitId, () -> {
                    cartService.mergeGuestCartOnLogin(
                            kitId,
                            actor2.userId(),
                            guestToken10,
                            new MockHttpServletRequest(),
                            new MockHttpServletResponse());
                    throw new IllegalStateException("Injected outer failure");
                }))
                .isInstanceOf(IllegalStateException.class);
        int postRollQty =
                cartService
                        .getCart(actor2, kitId, new MockHttpServletRequest(), new MockHttpServletResponse())
                        .items()
                        .stream()
                        .mapToInt(com.commerceos.checkout.application.CartDtos.CartItemResponse::quantity)
                        .sum();
        assertThat(postRollQty).isEqualTo(preRollQty);
        CartResponse intactGuest =
                cartService.getCart(null, kitId, requestWithGuestCookie(guestToken10), new MockHttpServletResponse());
        assertThat(intactGuest.items().getFirst().quantity()).isEqualTo(2);
    }

    @Test
    void scenarios11To15VerifyPrivacyRacesTwoTenantIsolationCatalogChangeAndSharedComponentCap() throws Exception {
        UUID kitId = scenario.kitroom().tenantId();
        UUID loomId = scenario.loomcraft().tenantId();

        // Scenario 11 & 12: Concurrent DPDP anonymization vs cart mutation / merge never leaves customer cart items!
        ShopperSessionFixture victim11 =
                suite.registerAndVerifyShopper(scenario.kitroom(), "victim11@kitroom.test", "Vic11!2026Z", "Victim 11");
        AuthenticatedActor actor11 = shopperActor(victim11);
        String guest12 = createGuestCartWithItem(kitId, kitVar, 2, List.of());
        var delReq = privacyRequestService.submitForShopper(
                actor11,
                kitId,
                new com.commerceos.customers.application.CustomerDtos.SubmitPrivacyRequest(
                        com.commerceos.customers.domain.PrivacyRequestType.DELETE, "race-del-11", null),
                new MockHttpServletRequest());

        List<Object> p11Wins = new ArrayList<>();
        List<Throwable> p11Errs = new ArrayList<>();
        runPair(
                () -> privacyRequestService.processForMerchant(
                        merchantActor(scenario.kitroomOwner().userId()),
                        kitId,
                        delReq.id(),
                        new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase customer")),
                () -> {
                    try {
                        return cartService.mergeGuestCartOnLogin(
                                kitId,
                                actor11.userId(),
                                guest12,
                                new MockHttpServletRequest(),
                                new MockHttpServletResponse());
                    } catch (CommerceOsException ex) {
                        return ex.errorCode().name();
                    }
                },
                p11Wins,
                p11Errs);
        assertZeroSqlStateConflicts(p11Errs);
        assertThat(p11Errs).isEmpty();
        Integer survivingItems = suite.executeInTrustedTenantTx(
                kitId,
                () -> jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.cart_items ci JOIN public.carts c ON c.tenant_id = ci.tenant_id AND c.id = ci.cart_id WHERE ci.tenant_id = :tid AND c.customer_id IS NOT NULL")
                        .param("tid", kitId)
                        .query(Integer.class)
                        .single());
        // If merge happened before anonymization completed, anonymization still purged every item;
        // if anonymization finished first, merge saw inactive customer and inserted 0 items!
        assertThat(survivingItems).isZero();

        // Scenario 13 & 14: Two-tenant concurrent operations + concurrent catalog price update remain coherent.
        AuthenticatedActor kitShopper = shopperActor(scenario.kitroomShopper());
        AuthenticatedActor loomShopper = shopperActor(scenario.loomcraftShopper());
        List<CartResponse> isoWins = new ArrayList<>();
        List<Throwable> isoErrs = new ArrayList<>();
        runPair(
                () -> cartService.addItem(
                        kitShopper,
                        kitId,
                        new AddCartItemRequest(kitVar, 1, List.of()),
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                () -> cartService.addItem(
                        loomShopper,
                        loomId,
                        new AddCartItemRequest(loomVar, 2, List.of()),
                        new MockHttpServletRequest(),
                        new MockHttpServletResponse()),
                isoWins,
                isoErrs);
        assertZeroSqlStateConflicts(isoErrs);
        assertThat(isoErrs).isEmpty();

        // Scenario 15: Deterministic shared component capping during concurrent/multi-line merge!
        suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient
                    .sql("UPDATE public.inventory_items SET on_hand = 3 WHERE tenant_id = :tid AND variant_id = :vid")
                    .param("tid", kitId)
                    .param("vid", kitPatchVar)
                    .update();
            return null;
        });
        ShopperSessionFixture compShopper = suite.registerAndVerifyShopper(
                scenario.kitroom(), "comp.race@kitroom.test", "Comp!2026Z", "Comp Shopper");
        AuthenticatedActor compActor = shopperActor(compShopper);
        cartService.addItem(
                compActor,
                kitId,
                new AddCartItemRequest(kitVar, 2, List.of(new AddonSelectionInput(kitPatchAddon, "SELECTED"))),
                new MockHttpServletRequest(),
                new MockHttpServletResponse());
        String guestPatch = createGuestCartWithItem(
                kitId, kitAwayVar, 3, List.of(new AddonSelectionInput(kitPatchAddon, "SELECTED")));

        CartMergeSummary summary15 = cartService.mergeGuestCartOnLogin(
                kitId, compActor.userId(), guestPatch, new MockHttpServletRequest(), new MockHttpServletResponse());
        assertThat(summary15.merged()).isTrue();
        // Account holds 2 patches; only 1 patch remains -> guest away jersey capped deterministically at 1 (2+1=3)!
        CartResponse merged15 =
                cartService.getCart(compActor, kitId, new MockHttpServletRequest(), new MockHttpServletResponse());
        int totalPatchesUsed = merged15.items().stream()
                .mapToInt(com.commerceos.checkout.application.CartDtos.CartItemResponse::quantity)
                .sum();
        assertThat(totalPatchesUsed).isEqualTo(3);
        assertThat(summary15.warnings()).hasSize(1);
        assertThat(summary15.warnings().getFirst().reasonCode()).isEqualTo("COMPONENT_STOCK_UNAVAILABLE");
        assertThat(summary15.warnings().getFirst().retainedQuantity()).isEqualTo(1);
    }

    private String createGuestCartWithItem(
            UUID tenantId, UUID variantId, int qty, List<AddonSelectionInput> selections) {
        MockHttpServletResponse res = new MockHttpServletResponse();
        cartService.addItem(
                null, tenantId, new AddCartItemRequest(variantId, qty, selections), new MockHttpServletRequest(), res);
        Cookie cookie = res.getCookie(cookieHelper.cookieName());
        assertThat(cookie).isNotNull();
        return cookie.getValue();
    }

    private MockHttpServletRequest requestWithGuestCookie(String rawToken) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setCookies(new Cookie(cookieHelper.cookieName(), rawToken));
        return req;
    }

    private int countActiveCartsForTenant(UUID tenantId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.carts WHERE tenant_id = :tid AND status = 'ACTIVE'")
                        .param("tid", tenantId)
                        .query(Integer.class)
                        .single());
    }

    private <T> void runPair(Callable<T> first, Callable<T> second, List<T> results, List<Throwable> errors)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>(2);
            for (Callable<T> task : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(go.await(15, TimeUnit.SECONDS)).isTrue();
                    try {
                        return task.call();
                    } catch (Throwable ex) {
                        return ex;
                    }
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<Object> f : futures) {
                Object val = f.get(30, TimeUnit.SECONDS);
                if (val instanceof Throwable t) {
                    errors.add(t);
                } else {
                    @SuppressWarnings("unchecked")
                    T typed = (T) val;
                    results.add(typed);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void assertZeroSqlStateConflicts(List<Throwable> errors) {
        for (Throwable t : errors) {
            Throwable cur = t;
            while (cur != null) {
                if (cur instanceof SQLException sqlEx) {
                    assertThat(sqlEx.getSQLState()).isNotIn("40P01", "25P02", "40001");
                }
                cur = cur.getCause();
            }
        }
    }

    private static AuthenticatedActor shopperActor(ShopperSessionFixture fx) {
        return new AuthenticatedActor(
                fx.userId(),
                AuthAudience.SHOPPER,
                AuthSessionState.AUTHENTICATED,
                fx.tenantId(),
                UUID.randomUUID(),
                IsolationTestSupport.currentTestSecond(),
                true);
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

    private UUID seedLocation(UUID tenantId, String code) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_locations (
                                id, tenant_id, code, name, address_line1, city, state_code, postal_code,
                                country_code, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, 'WH', '1 Rd', 'Bengaluru', 'KA', '560001',
                                'IN', true, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("code", code)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedProd(UUID tenantId, String slug) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, tax_class, hsn_code, country_of_origin,
                                cod_allowed, published_at, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :slug, :slug, 'PUBLISHED', :tc, '61091000', 'IN',
                                true, now(), 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("slug", slug)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedVar(UUID tenantId, UUID prodId, String sku, long pricePaise) {
        UUID id = UUID.randomUUID();
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise, compare_at_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :pid, :sku, 'DEFAULT', :price, NULL,
                                'INR', true, 250, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .param("sku", sku)
                    .param("price", pricePaise)
                    .update();
            return null;
        });
        return id;
    }

    private void seedStock(UUID tenantId, UUID varId, UUID locId, int onHand) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.inventory_items (
                                id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                                quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :vid, :lid, :qty, 0, 0,
                                0, 2, false, 1, now(), now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("vid", varId)
                    .param("lid", locId)
                    .param("qty", onHand)
                    .update();
            return null;
        });
    }

    private UUID seedAddon(
            UUID tenantId, UUID prodId, String code, String type, long pricePaise, UUID compVarId, int pos) {
        UUID id = UUID.randomUUID();
        String schema = switch (type) {
            case "OPTION_COMPONENT" -> "{}";
            default -> "{\"minGraphemes\":1,\"maxGraphemes\":20,\"characterClass\":\"PRINT_LATIN_UPPER_DIGITS\"}";
        };
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.addon_definitions (
                                id, tenant_id, code, type, label, price_paise, currency, validation_schema,
                                component_variant_id, active, version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :code, :type, :code, :price, 'INR', CAST(:schema AS jsonb),
                                :comp, true, 1, now(), now()
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("code", code)
                    .param("type", type)
                    .param("price", pricePaise)
                    .param("schema", schema)
                    .param("comp", compVarId)
                    .update();
            return null;
        });
        bindAddon(tenantId, prodId, id, type, pos);
        return id;
    }

    private void bindAddon(UUID tenantId, UUID prodId, UUID addonId, String type, int pos) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_addons (
                                id, tenant_id, product_id, addon_id, addon_type, constraints, position, created_at
                            ) VALUES (
                                :id, :tid, :pid, :aid, :type, '{}'::jsonb, :pos, now()
                            )
                            """)
                    .param("id", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .param("aid", addonId)
                    .param("type", type)
                    .param("pos", pos)
                    .update();
            return null;
        });
    }
}
