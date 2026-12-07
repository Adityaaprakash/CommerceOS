package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CheckoutQuoteValidator;
import com.commerceos.checkout.application.CheckoutQuoteValidator.ValidateCheckoutQuoteCommand;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.privacy.QuoteCustomerPrivacyParticipant;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.GstinValidator;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
 * Phase 5D.5A integration verification for {@link QuoteCustomerPrivacyParticipant}: DPDP quote
 * export across active/expired/invalidated/merged-guest lifecycles, data minimization, V036
 * UPDATE-only PII erasure, mandatory invalidation without re-signing, transaction rollback, and
 * privacy vs quote creation/validation races.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CheckoutQuotePrivacyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_5d5Pr1v";
    private static final String MIGRATION_PW = "TestMigPw_5d5Pr1v";
    private static final String RUNTIME_PW = "TestAppPw_5d5Pr1v";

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
    private QuoteCustomerPrivacyParticipant quotePrivacyParticipant;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private TenantTransactionExecutor tenantTx;

    private DualTenantScenario scenario;
    private StoreCatalog kitCatalog;
    private StoreCatalog loomCatalog;

    private record StoreCatalog(
            UUID locationId,
            UUID jerseyVarId,
            UUID nameAddonId,
            UUID numberAddonId,
            UUID patchAddonId,
            UUID addressId) {}

    @BeforeEach
    void setupFixture() throws Exception {
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
        scenario = suite.provisionDualTenantScenario("quote.privacy@commerceos.test");
        kitCatalog =
                seedStoreFixture(scenario.kitroom(), scenario.kitroomShopper(), "9811122334", "99 Secret Residency");
        loomCatalog =
                seedStoreFixture(scenario.loomcraft(), scenario.loomcraftShopper(), "9899988877", "77 Loom Street");
    }

    @Test
    void customerQuoteExportIncludesLifecycleAndMergedGuestQuotesWithDataMinimization() throws Exception {
        StoreFixture kit = scenario.kitroom();
        StoreFixture loom = scenario.loomcraft();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ShopperSessionFixture otherShopper =
                suite.registerAndVerifyShopper(kit, "second.privacy@commerceos.test", "Other!2026Z", "Other Buyer");
        UUID otherAddressId = createSavedAddress(kit, otherShopper, "Other Buyer", "9822233445", "11 Other Ave");

        // 1. Guest-origin quote before login merge ("RAHUL", "07"), then merged into shopper's account cart.
        CsrfTokenBundle mergedCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie mergedGuestCookie = addGuestJersey(kit, mergedCsrf, null, kitCatalog, "RAHUL", "07");
        UUID mergedGuestQuoteId = createGuestQuote(kit, mergedCsrf, mergedGuestCookie, "Rahul Guest", "9811122334");
        suite.mockMvc()
                .perform(shopperMutate(post("/api/v1/cart/merge"), "POST", "/api/v1/cart/merge", kit, shopper, Map.of())
                        .cookie(mergedGuestCookie))
                .andExpect(status().isOk());

        // 2. Account active, expired, and non-erased invalidated quotes for primary shopper ("PRIYA", "00").
        addAccountJersey(kit, shopper, kitCatalog, "PRIYA", "00");
        UUID activeQuoteId = createAccountQuote(kit, shopper, kitCatalog.addressId(), "PREPAID");
        UUID expiredQuoteId = createAccountQuote(kit, shopper, kitCatalog.addressId(), "COD");
        UUID invalidatedQuoteId = createAccountQuote(kit, shopper, kitCatalog.addressId(), "PREPAID");
        backdateExpiredQuote(kit.tenantId(), expiredQuoteId);
        markNonErasedInvalidated(kit.tenantId(), invalidatedQuoteId);

        // 3. Same-tenant unrelated customer, unmerged guest (sharing phone 9811122334!), and cross-tenant quotes.
        addAccountJersey(kit, otherShopper, kitCatalog, "OTHERNAME", "88");
        UUID otherCustomerQuoteId = createAccountQuote(kit, otherShopper, otherAddressId, "PREPAID");

        CsrfTokenBundle unmergedCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie unmergedGuestCookie = addGuestJersey(kit, unmergedCsrf, null, kitCatalog, "UNMERGED", "55");
        UUID unmergedGuestQuoteId =
                createGuestQuote(kit, unmergedCsrf, unmergedGuestCookie, "Ghost SamePhone", "9811122334");

        addAccountJersey(loom, scenario.loomcraftShopper(), loomCatalog, "LOOMNAME", "11");
        UUID crossTenantQuoteId =
                createAccountQuote(loom, scenario.loomcraftShopper(), loomCatalog.addressId(), "PREPAID");

        // 4. Request & retrieve DPDP export.
        String exportReqId = submitPrivacyRequest(kit, shopper, "EXPORT", "op-q-export-1");
        MvcResult res = suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/privacy-requests/" + exportReqId + "/export", shopper))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.coveredModules[6]").value("checkout_quotes"))
                .andExpect(jsonPath("$.coveredModules[7]").value("orders"))
                .andExpect(jsonPath("$.deferredFutureModules[0]").value("payments"))
                .andReturn();

        String rawJson = res.getResponse().getContentAsString();
        JsonNode root = jsonMapper.readTree(rawJson);
        JsonNode exportedQuotes = root.path("additionalModuleData").path("checkout_quotes");
        assertThat(exportedQuotes.isArray()).isTrue();
        assertThat(exportedQuotes).hasSize(4);

        Map<String, JsonNode> byId = new java.util.HashMap<>();
        for (JsonNode q : exportedQuotes) {
            byId.put(q.path("quoteId").asString(), q);
        }
        assertThat(byId.keySet())
                .containsExactlyInAnyOrder(
                        mergedGuestQuoteId.toString(),
                        activeQuoteId.toString(),
                        expiredQuoteId.toString(),
                        invalidatedQuoteId.toString())
                .doesNotContain(
                        otherCustomerQuoteId.toString(),
                        unmergedGuestQuoteId.toString(),
                        crossTenantQuoteId.toString());

        assertThat(byId.get(activeQuoteId.toString()).path("status").asString()).isEqualTo("ACTIVE");
        assertThat(byId.get(expiredQuoteId.toString()).path("status").asString())
                .isEqualTo("EXPIRED");
        assertThat(byId.get(invalidatedQuoteId.toString()).path("status").asString())
                .isEqualTo("INVALIDATED");
        assertThat(byId.get(mergedGuestQuoteId.toString()).path("ownershipType").asString())
                .isEqualTo("GUEST");
        assertThat(byId.get(activeQuoteId.toString())
                        .path("deliveryAddress")
                        .path("line1")
                        .asString())
                .isEqualTo("99 Secret Residency");

        // Verify personalization preservation ("00", "07") and strict data minimization (zero HMAC/key/digest/origin).
        assertThat(rawJson)
                .contains("\"PRIYA\"")
                .contains("\"00\"")
                .contains("\"RAHUL\"")
                .contains("\"07\"")
                .doesNotContain("quoteHash")
                .doesNotContain("keyId")
                .doesNotContain("guestCartTokenHash")
                .doesNotContain("stockOrigin")
                .doesNotContain("OTHERNAME")
                .doesNotContain("UNMERGED")
                .doesNotContain("LOOMNAME");
    }

    @Test
    void erasureScrubsNestedPiiInvalidatesQuotesRejectsValidationAndRollsBackAtomically() throws Exception {
        StoreFixture kit = scenario.kitroom();
        StoreFixture loom = scenario.loomcraft();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        ShopperSessionFixture otherShopper =
                suite.registerAndVerifyShopper(kit, "keep.privacy@commerceos.test", "Other!2026Z", "Keep Buyer");
        UUID otherAddressId = createSavedAddress(kit, otherShopper, "Keep Buyer", "9833344556", "22 Keep Lane");

        CsrfTokenBundle mergedCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie mergedGuestCookie = addGuestJersey(kit, mergedCsrf, null, kitCatalog, "GUESTSECRET", "07");
        UUID mergedGuestQuoteId = createGuestQuote(kit, mergedCsrf, mergedGuestCookie, "Guest Secret", "9811122334");
        suite.mockMvc()
                .perform(shopperMutate(post("/api/v1/cart/merge"), "POST", "/api/v1/cart/merge", kit, shopper, Map.of())
                        .cookie(mergedGuestCookie))
                .andExpect(status().isOk());

        addAccountJersey(kit, shopper, kitCatalog, "SECRETNAME", "07");
        UUID acctQuoteId = createAccountQuote(kit, shopper, kitCatalog.addressId(), "COD");

        // Bystanders: same-tenant customer, unmerged guest sharing recipient phone, cross-tenant customer.
        addAccountJersey(kit, otherShopper, kitCatalog, "KEPTOTHER", "19");
        UUID otherQuoteId = createAccountQuote(kit, otherShopper, otherAddressId, "PREPAID");
        CsrfTokenBundle unmergedCsrf = suite.fetchCsrf(kit.storefrontOrigin(), kit);
        Cookie unmergedGuestCookie = addGuestJersey(kit, unmergedCsrf, null, kitCatalog, "KEPTGUEST", "21");
        UUID unmergedQuoteId = createGuestQuote(kit, unmergedCsrf, unmergedGuestCookie, "Unmerged Guest", "9811122334");
        addAccountJersey(loom, scenario.loomcraftShopper(), loomCatalog, "KEPTLOOM", "33");
        UUID loomQuoteId = createAccountQuote(loom, scenario.loomcraftShopper(), loomCatalog.addressId(), "PREPAID");

        UUID shopperCustomerId = findCustomerId(kit.tenantId(), shopper.userId());
        String preHashAcct = readQuoteHash(kit.tenantId(), acctQuoteId);
        String preHashGuest = readQuoteHash(kit.tenantId(), mergedGuestQuoteId);

        // 1. Atomic rollback verification: simulate exception after QuoteCustomerPrivacyParticipant updates.
        assertThatThrownBy(() -> tenantTx.executeInTenantTransaction(kit.tenantId(), () -> {
                    quotePrivacyParticipant.onCustomerAnonymized(
                            kit.tenantId(), shopperCustomerId, shopper.userId(), Instant.now());
                    throw new IllegalStateException("Forced privacy rollback");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertQuoteIntactAndActive(kit.tenantId(), acctQuoteId, "SECRETNAME");
        assertQuoteIntactAndActive(kit.tenantId(), mergedGuestQuoteId, "GUESTSECRET");

        // 2. Complete real DELETE request via merchant workflow.
        String deleteReqId = submitPrivacyRequest(kit, shopper, "DELETE", "op-q-delete-1");
        completeMerchantPrivacy(scenario.kitroomOwner(), kit.tenantId(), deleteReqId);

        // 3. Direct PostgreSQL assertions: PII removed, customer_id cleared, status INVALIDATED, quote_hash NOT
        // resigned.
        assertQuoteErasedAndInvalidated(
                kit.tenantId(), acctQuoteId, preHashAcct, "SECRETNAME", "99 Secret Residency", "9811122334");
        assertQuoteErasedAndInvalidated(
                kit.tenantId(), mergedGuestQuoteId, preHashGuest, "GUESTSECRET", "42 MG Road", "9811122334");

        // Bystanders remain completely untouched.
        assertQuoteIntactAndActive(kit.tenantId(), otherQuoteId, "KEPTOTHER");
        assertQuoteIntactAndActive(kit.tenantId(), unmergedQuoteId, "KEPTGUEST");
        assertQuoteIntactAndActive(loom.tenantId(), loomQuoteId, "KEPTLOOM");

        // 4. Erased quotes cannot be validated by deleted customer OR old raw guest cookie.
        assertThatThrownBy(() -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kit.tenantId(), acctQuoteId, shopper.userId(), null)))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> quoteValidator.validateForCheckout(new ValidateCheckoutQuoteCommand(
                        kit.tenantId(), mergedGuestQuoteId, null, mergedGuestCookie.getValue())))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void privacyAnonymizationRacesCleanlyWithQuoteCreationAndValidation() throws Exception {
        StoreFixture kit = scenario.kitroom();
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        addAccountJersey(kit, shopper, kitCatalog, "RACEUSER", "09");
        UUID existingQuoteId = createAccountQuote(kit, shopper, kitCatalog.addressId(), "PREPAID");
        String delReqId1 = submitPrivacyRequest(kit, shopper, "DELETE", "op-q-race-1");

        // Race 1: Concurrent validateForCheckout vs DELETE completion.
        runConcurrentBarrier(
                () -> quoteValidator.validateForCheckout(
                        new ValidateCheckoutQuoteCommand(kit.tenantId(), existingQuoteId, shopper.userId(), null)),
                () -> {
                    completeMerchantPrivacy(scenario.kitroomOwner(), kit.tenantId(), delReqId1);
                    return "ERASED";
                });
        assertQuoteErasedAndInvalidated(
                kit.tenantId(),
                existingQuoteId,
                readQuoteHash(kit.tenantId(), existingQuoteId),
                "RACEUSER",
                "99 Secret Residency",
                "9811122334");

        // Race 2: Concurrent createQuote vs DELETE completion on a fresh shopper.
        ShopperSessionFixture shopper2 =
                suite.registerAndVerifyShopper(kit, "race2.privacy@commerceos.test", "Other!2026Z", "Race Two");
        UUID addr2 = createSavedAddress(kit, shopper2, "Race Two", "9844455667", "88 Race Way");
        addAccountJersey(kit, shopper2, kitCatalog, "RACEUSER2", "10");
        String delReqId2 = submitPrivacyRequest(kit, shopper2, "DELETE", "op-q-race-2");

        runConcurrentBarrier(
                () -> {
                    suite.mockMvc()
                            .perform(shopperMutate(
                                    post("/api/v1/checkout/quote"),
                                    "POST",
                                    "/api/v1/checkout/quote",
                                    kit,
                                    shopper2,
                                    Map.of("cartVersion", 2L, "addressId", addr2, "paymentMethod", "PREPAID")))
                            .andReturn();
                    return "CREATED_OR_REJECTED";
                },
                () -> {
                    completeMerchantPrivacy(scenario.kitroomOwner(), kit.tenantId(), delReqId2);
                    return "ERASED";
                });

        UUID cid2 = findCustomerId(kit.tenantId(), shopper2.userId());
        Integer survivingPiiCount = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("""
                                SELECT count(*)::int FROM public.checkout_quotes
                                WHERE tenant_id = :tid AND (
                                    customer_id = :cid
                                    OR status = 'ACTIVE'
                                    OR components::text LIKE '%RACEUSER2%'
                                    OR address_snapshot::text LIKE '%88 Race Way%'
                                )
                                """)
                        .param("tid", kit.tenantId())
                        .param("cid", cid2)
                        .query(Integer.class)
                        .single());
        assertThat(survivingPiiCount).isZero();
    }

    private void runConcurrentBarrier(Callable<?> taskA, Callable<?> taskB) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> f1 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    return taskA.call();
                } catch (RuntimeException ex) {
                    return ex;
                }
            });
            Future<?> f2 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return taskB.call();
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            f1.get(30, TimeUnit.SECONDS);
            assertThat(f2.get(30, TimeUnit.SECONDS)).isEqualTo("ERASED");
        }
    }

    private void assertQuoteIntactAndActive(UUID tenantId, UUID quoteId, String expectedText) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            Map<String, String> row = jdbcClient
                    .sql("""
                            SELECT status, customer_id, components::text AS comp, address_snapshot::text AS addr
                            FROM public.checkout_quotes WHERE tenant_id = :tid AND id = :qid
                            """)
                    .param("tid", tenantId)
                    .param("qid", quoteId)
                    .query((rs, n) -> Map.of(
                            "status", rs.getString("status"),
                            "comp", rs.getString("comp"),
                            "addr", rs.getString("addr")))
                    .single();
            assertThat(row.get("status")).isEqualTo("ACTIVE");
            assertThat(row.get("comp")).contains(expectedText);
            assertThat(row.get("addr")).doesNotContain("\"erased\":true");
            return null;
        });
    }

    private void assertQuoteErasedAndInvalidated(
            UUID tenantId, UUID quoteId, String expectedHash, String textPii, String streetPii, String phonePii) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            var row = jdbcClient
                    .sql("""
                            SELECT status, customer_id, invalidated_at, quote_hash, guest_cart_token_hash,
                                   components::text AS comp, address_snapshot::text AS addr
                            FROM public.checkout_quotes WHERE tenant_id = :tid AND id = :qid
                            """)
                    .param("tid", tenantId)
                    .param("qid", quoteId)
                    .query((rs, n) -> Map.of(
                            "status", rs.getString("status"),
                            "cid", String.valueOf(rs.getObject("customer_id")),
                            "invAt", String.valueOf(rs.getObject("invalidated_at")),
                            "hash", rs.getString("quote_hash"),
                            "guestHash", rs.getString("guest_cart_token_hash"),
                            "comp", rs.getString("comp"),
                            "addr", rs.getString("addr")))
                    .single();
            assertThat(row.get("status")).isEqualTo("INVALIDATED");
            assertThat(row.get("cid")).isEqualTo("null");
            assertThat(row.get("invAt")).isNotEqualTo("null");
            assertThat(row.get("hash")).isEqualTo(expectedHash);
            assertThat(row.get("guestHash")).matches("^[0-9a-f]{64}$");
            assertThat(row.get("addr")).isEqualTo("{\"erased\": true}");
            assertThat(jsonMapper.readTree(row.get("comp")).path("erased").asBoolean())
                    .isTrue();
            assertThat(row.get("comp"))
                    .contains("[ERASED]")
                    .doesNotContain(textPii)
                    .doesNotContain("\"07\"")
                    .doesNotContain("\"00\"")
                    .doesNotContain(streetPii)
                    .doesNotContain(phonePii);
            return null;
        });
    }

    private String readQuoteHash(UUID tenantId, UUID quoteId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT quote_hash FROM public.checkout_quotes WHERE tenant_id = :tid AND id = :qid")
                        .param("tid", tenantId)
                        .param("qid", quoteId)
                        .query(String.class)
                        .single());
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

    private String submitPrivacyRequest(StoreFixture store, ShopperSessionFixture shopper, String type, String opKey)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        store,
                        "/api/v1/account/privacy-requests",
                        shopper,
                        Map.of("type", type, "operationKey", opKey)))
                .andExpect(status().isCreated())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString();
    }

    private void completeMerchantPrivacy(MerchantSessionFixture merchant, UUID tenantId, String requestId)
            throws Exception {
        suite.mockMvc()
                .perform(post("/api/v1/merchant/privacy-requests/" + requestId + "/process")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", merchant.csrfToken())
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(merchant.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("action", "COMPLETE", "decisionReason", "DPDP fulfillment"))))
                .andExpect(status().isOk());
    }

    private void backdateExpiredQuote(UUID tenantId, UUID quoteId) throws Exception {
        Instant oldCreated = Instant.now().minus(15, ChronoUnit.MINUTES);
        Instant oldExpires = oldCreated.plus(10, ChronoUnit.MINUTES);
        runAsMigrationOwner(
                tenantId,
                "UPDATE public.checkout_quotes SET created_at = ?, expires_at = ? WHERE tenant_id = ? AND id = ?",
                Timestamp.from(oldCreated),
                Timestamp.from(oldExpires),
                tenantId,
                quoteId);
    }

    private void markNonErasedInvalidated(UUID tenantId, UUID quoteId) throws Exception {
        runAsMigrationOwner(
                tenantId,
                "UPDATE public.checkout_quotes SET status = 'INVALIDATED', invalidated_at = now() "
                        + "WHERE tenant_id = ? AND id = ?",
                tenantId,
                quoteId);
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

    private Cookie addGuestJersey(
            StoreFixture store, CsrfTokenBundle csrf, Cookie existing, StoreCatalog cat, String name, String num)
            throws Exception {
        List<Map<String, Object>> selections = List.of(
                Map.of("addonId", cat.nameAddonId(), "inputValue", name),
                Map.of("addonId", cat.numberAddonId(), "inputValue", num),
                Map.of("addonId", cat.patchAddonId(), "inputValue", "SELECTED"));
        MvcResult res = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        csrf,
                        existing,
                        Map.of("variantId", cat.jerseyVarId(), "quantity", 1, "selections", selections)))
                .andExpect(status().isOk())
                .andReturn();
        Cookie returned = res.getResponse().getCookie(cookieHelper.cookieName());
        return returned != null ? returned : existing;
    }

    private void addAccountJersey(
            StoreFixture store, ShopperSessionFixture shopper, StoreCatalog cat, String name, String num)
            throws Exception {
        List<Map<String, Object>> selections = List.of(
                Map.of("addonId", cat.nameAddonId(), "inputValue", name),
                Map.of("addonId", cat.numberAddonId(), "inputValue", num),
                Map.of("addonId", cat.patchAddonId(), "inputValue", "SELECTED"));
        suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", cat.jerseyVarId(), "quantity", 1, "selections", selections)))
                .andExpect(status().isOk());
    }

    private UUID createGuestQuote(
            StoreFixture store, CsrfTokenBundle csrf, Cookie guestCookie, String recipientName, String phone)
            throws Exception {
        Map<String, Object> body = Map.of(
                "cartVersion",
                2L,
                "paymentMethod",
                "PREPAID",
                "guestAddress",
                Map.of(
                        "recipientName", recipientName,
                        "phone", phone,
                        "line1", "42 MG Road",
                        "city", "Bengaluru",
                        "stateCode", "KA",
                        "postalCode", "560001",
                        "country", "IN"));
        MvcResult res = suite.mockMvc()
                .perform(guestMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        csrf,
                        guestCookie,
                        body))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
    }

    private UUID createAccountQuote(
            StoreFixture store, ShopperSessionFixture shopper, UUID addressId, String paymentMethod) throws Exception {
        long cartVersion = fetchCartVersion(store, shopper);
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/checkout/quote"),
                        "POST",
                        "/api/v1/checkout/quote",
                        store,
                        shopper,
                        Map.of("cartVersion", cartVersion, "addressId", addressId, "paymentMethod", paymentMethod)))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("quoteId")
                .asString());
    }

    private long fetchCartVersion(StoreFixture store, ShopperSessionFixture shopper) throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperGet(store, "/api/v1/cart", shopper))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("version")
                .asLong();
    }

    private UUID createSavedAddress(
            StoreFixture store, ShopperSessionFixture shopper, String name, String phone, String street)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        store,
                        "/api/v1/account/addresses",
                        shopper,
                        Map.of(
                                "recipientName", name,
                                "phone", phone,
                                "line1", street,
                                "city", "Bengaluru",
                                "stateCode", "KA",
                                "postalCode", "560001",
                                "country", "IN")))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private MockHttpServletRequestBuilder shopperGet(StoreFixture store, String path, ShopperSessionFixture session) {
        return suite.applySignedInternalHeaders(
                get(path).header("Origin", store.storefrontOrigin()).cookie(session.sessionCookie()),
                "GET",
                path,
                store.primaryHost());
    }

    private MockHttpServletRequestBuilder guestMutate(
            MockHttpServletRequestBuilder base,
            String method,
            String path,
            StoreFixture store,
            CsrfTokenBundle csrf,
            Cookie guestCookie,
            Object body)
            throws Exception {
        base.header("Origin", store.storefrontOrigin()).header("X-CSRF-Token", csrf.token());
        if (guestCookie != null) {
            base.cookie(csrf.cookie(), guestCookie);
        } else {
            base.cookie(csrf.cookie());
        }
        base.contentType(MediaType.APPLICATION_JSON).content(jsonMapper.writeValueAsString(body));
        return suite.applySignedInternalHeaders(base, method, path, store.primaryHost());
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

    private StoreCatalog seedStoreFixture(
            StoreFixture store, ShopperSessionFixture shopper, String phone, String street) throws Exception {
        UUID tenantId = store.tenantId();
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
        UUID merchTax = UUID.randomUUID();
        UUID shipTax = UUID.randomUUID();
        UUID codTax = UUID.randomUUID();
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
                                    + "VALUES (:id, :tid, 'wh-priv', 'WH', '1 St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            insertProductAndVariant(tenantId, jerseyProd, jerseyVar, "priv-jersey", "PRIV-JERSEY-L", 100_000L, locId);
            insertProductAndVariant(tenantId, patchProd, patchVar, "priv-patch", "PRIV-PATCH", 5_000L, locId);
            insertAddon(tenantId, jerseyProd, nameAddon, "player_name", "TEXT", 10_000L, null, 1);
            insertAddon(tenantId, jerseyProd, numAddon, "player_num", "NUMBER", 5_000L, null, 2);
            insertAddon(tenantId, jerseyProd, patchAddon, "ucl_patch", "OPTION_COMPONENT", 15_000L, patchVar, 3);
            insertTaxRule(tenantId, merchTax, "61091000", 1200);
            insertTaxRule(tenantId, shipTax, "996812", 1800);
            insertTaxRule(tenantId, codTax, "998599", 1800);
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
                                    Map.of("flatChargePaise", 10_000L, "shippingTaxRuleId", shipTax.toString())))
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
                                    codTax.toString())))
                    .update();
            return null;
        });
        UUID addressId = createSavedAddress(store, shopper, "Primary Buyer", phone, street);
        return new StoreCatalog(locId, jerseyVar, nameAddon, numAddon, patchAddon, addressId);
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
}
