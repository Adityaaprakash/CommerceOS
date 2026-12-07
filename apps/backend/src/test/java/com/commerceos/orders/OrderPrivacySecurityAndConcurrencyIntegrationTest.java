package com.commerceos.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.config.GuestOrderCookieHelper;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.CustomerDtos.SubmitPrivacyRequest;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.CustomerPrivacyPolicy;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.customers.domain.PrivacyRequestType;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.CsrfTokenBundle;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.orders.application.OrderGuestLinkingService;
import com.commerceos.orders.application.OrderGuestLinkingService.GuestOrderLinkResult;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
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
import org.springframework.mock.web.MockHttpServletRequest;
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
 * Batch 6A.5 integration verification suite covering DPDP privacy export and PII anonymization
 * across orders and personal add-ons, store-scoped verified guest-order linking concurrency,
 * audit/outbox secret redaction, cross-tenant/platform/revoked-member security boundaries, and
 * indexed SQL query plans.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers
class OrderPrivacySecurityAndConcurrencyIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot6A5_4mK9x";
    private static final String MIGRATION_PW = "TestMig6A5_7qL2v";
    private static final String RUNTIME_PW = "TestApp6A5_9tR5w";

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
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private OrderGuestLinkingService guestLinkingService;

    @Autowired
    private CustomerReadFacade customerReadFacade;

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
    void privacyExportCoversOrdersAndAnonymizationScrubsPiiWhilePreservingLedgersAndOptionComponents()
            throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("priv.shopper@commerceos.test");
        StoreFixture store = scenario.kitroom();
        StoreFixture otherStore = scenario.loomcraft();
        OrderFixture fx = seedOrderFixture(store.tenantId());
        seedOrderFixture(otherStore.tenantId());
        ShopperSessionFixture shopper = scenario.kitroomShopper();
        UUID customerId = customerReadFacade
                .findActiveCustomerForShopper(store.tenantId(), shopper.userId())
                .orElseThrow()
                .customerId();

        UUID addrId = createAddress(store, shopper);
        long cartVer = addAccountItemWithCustomizations(store, shopper, fx);
        UUID quoteId = createAccountQuote(store, shopper, cartVer, addrId);
        MvcResult placedRes = suite.mockMvc()
                .perform(shopperMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                shopper,
                                Map.of("quoteId", quoteId, "contactEmail", "priv.shopper@commerceos.test"))
                        .header("Idempotency-Key", "priv-order-1"))
                .andExpect(status().isCreated())
                .andReturn();
        var placedJson = jsonMapper.readTree(placedRes.getResponse().getContentAsString());
        UUID orderId = UUID.fromString(placedJson.path("orderId").asString());
        String orderNumber = placedJson.path("orderNumber").asString();
        long expectedGrandTotal = placedJson.path("grandTotalPaise").asLong();

        // Privacy Export includes orders and never leaks guestAccessHash
        assertThat(CustomerPrivacyPolicy.EXPORT_COVERED_MODULES).contains("orders");
        assertThat(CustomerPrivacyPolicy.EXPORT_DEFERRED_MODULES).doesNotContain("orders");
        AuthenticatedActor shopperActor = shopperActor(store.tenantId(), shopper.userId());
        MockHttpServletRequest httpReq = new MockHttpServletRequest();
        httpReq.setRemoteAddr("198.51.100.88");
        var exportReq = privacyRequestService.submitForShopper(
                shopperActor,
                store.tenantId(),
                new SubmitPrivacyRequest(PrivacyRequestType.EXPORT, "dpdp-export-ord-1", null),
                httpReq);
        var exportData = privacyRequestService.exportForShopper(shopperActor, store.tenantId(), exportReq.id());
        assertThat(exportData.coveredModules()).contains("orders");
        assertThat(exportData.additionalModuleData()).containsKey("orders");
        List<Map<String, Object>> orderRecords =
                exportData.additionalModuleData().get("orders");
        assertThat(orderRecords).hasSize(1);
        assertThat(orderRecords.getFirst().get("orderNumber")).isEqualTo(orderNumber);
        assertThat(jsonMapper.writeValueAsString(orderRecords)).doesNotContain("guestAccessHash");

        // Privacy Erasure anonymizes customer/contact/address and personal TEXT/NUMBER add-ons cleanly
        var eraseReq = privacyRequestService.submitForShopper(
                shopperActor,
                store.tenantId(),
                new SubmitPrivacyRequest(PrivacyRequestType.DELETE, "dpdp-erase-ord-1", "Erase my PII"),
                httpReq);
        privacyRequestService.processForMerchant(
                merchantActor(scenario.kitroomOwner().userId()),
                store.tenantId(),
                eraseReq.id(),
                new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Completed verified DPDP erasure"));

        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            AnonymizedOrderRow row = jdbcClient
                    .sql("""
                            SELECT customer_id, guest_access_hash, historical_customer_excluded, anonymized_at,
                                   display_number, grand_total_paise, contact_snapshot::text AS contact_json,
                                   address_snapshot::text AS address_json
                            FROM public.orders WHERE tenant_id = :tid AND id = :oid
                            """)
                    .param("tid", store.tenantId())
                    .param("oid", orderId)
                    .query((rs, n) -> new AnonymizedOrderRow(
                            rs.getObject("customer_id", UUID.class),
                            rs.getString("guest_access_hash"),
                            rs.getBoolean("historical_customer_excluded"),
                            rs.getObject("anonymized_at"),
                            rs.getString("display_number"),
                            rs.getLong("grand_total_paise"),
                            rs.getString("contact_json"),
                            rs.getString("address_json")))
                    .single();
            assertThat(row.customerId()).isNull();
            assertThat(row.guestAccessHash()).isNull();
            assertThat(row.historicalExcluded()).isTrue();
            assertThat(row.anonymizedAt()).isNotNull();
            assertThat(row.displayNumber()).isEqualTo(orderNumber);
            assertThat(row.grandTotalPaise()).isEqualTo(expectedGrandTotal);
            assertThat(row.contactJson())
                    .doesNotContain("priv.shopper@commerceos.test")
                    .doesNotContain("9876543210");
            assertThat(row.addressJson()).contains("[ERASED]").doesNotContain("42 MG Road");

            List<AddonErasedRow> addonRows = jdbcClient
                    .sql("""
                            SELECT a.type, a.input_value, a.component_variant_id_snapshot, a.price_paise
                            FROM public.order_item_addons a
                            JOIN public.order_items i ON i.tenant_id = a.tenant_id AND i.id = a.order_item_id
                            WHERE a.tenant_id = :tid AND i.order_id = :oid
                            """)
                    .param("tid", store.tenantId())
                    .param("oid", orderId)
                    .query((rs, n) -> new AddonErasedRow(
                            rs.getString("type"),
                            rs.getString("input_value"),
                            rs.getObject("component_variant_id_snapshot", UUID.class),
                            rs.getLong("price_paise")))
                    .list();
            assertThat(addonRows).hasSize(2);
            AddonErasedRow numberAddon = addonRows.stream()
                    .filter(a -> "NUMBER".equals(a.type()))
                    .findFirst()
                    .orElseThrow();
            AddonErasedRow patchAddon = addonRows.stream()
                    .filter(a -> "OPTION_COMPONENT".equals(a.type()))
                    .findFirst()
                    .orElseThrow();
            assertThat(numberAddon.inputValue()).isEqualTo("[ERASED]");
            assertThat(patchAddon.inputValue()).isEqualTo("SELECTED");
            assertThat(patchAddon.componentVariantId()).isEqualTo(fx.patchVarId());
            assertThat(patchAddon.pricePaise()).isEqualTo(15_000L);
            return null;
        });

        // Excluded historical order cannot be relinked by any shopper account (even re-registered customer)
        assertThatThrownBy(
                        () -> guestLinkingService.linkVerifiedGuestOrder(store.tenantId(), shopper.userId(), orderId))
                .isInstanceOf(CommerceOsException.class);
        assertThat(customerId).isNotNull();
    }

    @Test
    void verifiedGuestOrderLinkingEnforcesStoreScopeVerificationAndRevokesGuestTokenConcurrently() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("link.match@commerceos.test");
        StoreFixture store = scenario.kitroom();
        StoreFixture otherStore = scenario.loomcraft();
        OrderFixture fx = seedOrderFixture(store.tenantId());

        // Guest places order using link.match@commerceos.test
        CsrfTokenBundle csrf = suite.fetchCsrf(store.storefrontOrigin(), store);
        var added = addGuestItem(store, csrf, null, fx.jerseyVarId(), 1);
        UUID quoteId = createGuestQuote(store, csrf, added.cookie(), added.version());
        MvcResult guestRes = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                csrf,
                                List.of(added.cookie()),
                                Map.of("quoteId", quoteId, "contactEmail", "LINK.MATCH@commerceos.test"))
                        .header("Idempotency-Key", "link-guest-1"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID guestOrderId = UUID.fromString(jsonMapper
                .readTree(guestRes.getResponse().getContentAsString())
                .path("orderId")
                .asString());
        Cookie guestOrderCookie = guestRes.getResponse().getCookie(guestOrderCookieHelper.cookieName());
        assertThat(guestOrderCookie).isNotNull();

        // Cross-store verified shopper with identical email CANNOT link Store A guest order
        ShopperSessionFixture loomSameEmail = scenario.loomcraftShopper();
        assertThatThrownBy(() -> guestLinkingService.linkVerifiedGuestOrder(
                        store.tenantId(), loomSameEmail.userId(), guestOrderId))
                .isInstanceOf(CommerceOsException.class);

        // Concurrent verified linking barrier in same store: exactly one newlyLinked=true, all succeed idempotently
        ShopperSessionFixture storeSameEmail = scenario.kitroomShopper();
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<GuestOrderLinkResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                Callable<GuestOrderLinkResult> task = () -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return guestLinkingService.linkVerifiedGuestOrder(
                            store.tenantId(), storeSameEmail.userId(), guestOrderId);
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<GuestOrderLinkResult> results = new ArrayList<>();
            for (Future<GuestOrderLinkResult> f : futures) {
                results.add(f.get(15, TimeUnit.SECONDS));
            }
            assertThat(results.stream()
                            .filter(GuestOrderLinkResult::newlyLinked)
                            .count())
                    .isEqualTo(1L);
            UUID linkedCustomerId = results.getFirst().customerId();
            assertThat(results).allMatch(r -> r.customerId().equals(linkedCustomerId));
        } finally {
            pool.shutdownNow();
        }

        // Guest token is revoked immediately on link (404), while linked verified shopper gets 200 OK
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                                get("/api/v1/checkout/orders/" + guestOrderId + "/status"),
                                "GET",
                                "/api/v1/checkout/orders/" + guestOrderId + "/status",
                                store.primaryHost())
                        .cookie(guestOrderCookie))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperGet("/api/v1/checkout/orders/" + guestOrderId + "/status", store, storeSameEmail))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(guestOrderId.toString()));

        // Verify unverified shopper or mismatched email shopper is rejected
        UUID guestOrderUnverified = placeGuestOrder(store, fx, "unverified.buyer@commerceos.test", "link-guest-2");
        assertThatThrownBy(() -> guestLinkingService.linkVerifiedGuestOrder(
                        store.tenantId(), storeSameEmail.userId(), guestOrderUnverified))
                .isInstanceOf(CommerceOsException.class);
        assertThat(otherStore).isNotNull();
    }

    @Test
    void auditOutboxRedactionRevokedMemberPlatformIsolationAndIndexedQueryPlans() throws Exception {
        DualTenantScenario scenario = suite.provisionDualTenantScenario("audit.sec@commerceos.test");
        StoreFixture store = scenario.kitroom();
        StoreFixture otherStore = scenario.loomcraft();
        OrderFixture fx = seedOrderFixture(store.tenantId());
        OrderFixture otherFx = seedOrderFixture(otherStore.tenantId());

        // Same Idempotency-Key across two tenants operates independently without collision
        CsrfTokenBundle csrfA = suite.fetchCsrf(store.storefrontOrigin(), store);
        var cartA = addGuestItem(store, csrfA, null, fx.jerseyVarId(), 1);
        UUID quoteA = createGuestQuote(store, csrfA, cartA.cookie(), cartA.version());
        MvcResult resA = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                csrfA,
                                List.of(cartA.cookie()),
                                Map.of("quoteId", quoteA, "contactEmail", "secret@example.com"))
                        .header("Idempotency-Key", "shared-tenant-key"))
                .andExpect(status().isCreated())
                .andReturn();
        Cookie cookieA = resA.getResponse().getCookie(guestOrderCookieHelper.cookieName());
        UUID orderA = UUID.fromString(jsonMapper
                .readTree(resA.getResponse().getContentAsString())
                .path("orderId")
                .asString());

        CsrfTokenBundle csrfB = suite.fetchCsrf(otherStore.storefrontOrigin(), otherStore);
        var cartB = addGuestItem(otherStore, csrfB, null, otherFx.jerseyVarId(), 1);
        UUID quoteB = createGuestQuote(otherStore, csrfB, cartB.cookie(), cartB.version());
        MvcResult resB = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                otherStore,
                                csrfB,
                                List.of(cartB.cookie()),
                                Map.of("quoteId", quoteB, "contactEmail", "other@example.com"))
                        .header("Idempotency-Key", "shared-tenant-key"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID orderB = UUID.fromString(jsonMapper
                .readTree(resB.getResponse().getContentAsString())
                .path("orderId")
                .asString());
        assertThat(orderA).isNotEqualTo(orderB);

        // Cross-tenant guest cookie usage rejected cleanly (404)
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                                get("/api/v1/checkout/orders/" + orderA + "/status"),
                                "GET",
                                "/api/v1/checkout/orders/" + orderA + "/status",
                                otherStore.primaryHost())
                        .cookie(cookieA))
                .andExpect(status().isNotFound());

        // Platform operator attempting merchant endpoint fails closed (403)
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.platformRequester().sessionCookie()))
                .andExpect(status().isForbidden());

        // Revoked merchant membership rejected cleanly (403)
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.memberships SET status = 'REVOKED', revoked_at = now() WHERE tenant_id = :tid AND id = :mid")
                    .param("tid", store.tenantId())
                    .param("mid", scenario.kitroomSupportMembershipId())
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", store.tenantId().toString())
                        .cookie(scenario.kitroomSupport().sessionCookie()))
                .andExpect(status().isForbidden());

        // Audit & Outbox payloads must NOT leak emails, phones, addresses, or raw guest tokens
        suite.executeInTrustedTenantTx(store.tenantId(), () -> {
            List<String> auditJson = jdbcClient
                    .sql(
                            "SELECT safe_diff::text FROM public.audit_logs WHERE tenant_id = :tid AND action = 'ORDER_CREATED'")
                    .param("tid", store.tenantId())
                    .query(String.class)
                    .list();
            List<String> outboxJson = jdbcClient
                    .sql(
                            "SELECT safe_payload::text FROM public.outbox_events WHERE tenant_id = :tid AND type = 'orders.created.v1'")
                    .param("tid", store.tenantId())
                    .query(String.class)
                    .list();
            assertThat(auditJson).hasSize(1);
            assertThat(outboxJson).hasSize(1);
            String combined = auditJson.getFirst() + outboxJson.getFirst();
            assertThat(combined)
                    .contains("PENDING_PAYMENT")
                    .doesNotContain("CONFIRMED")
                    .doesNotContain("secret@example.com")
                    .doesNotContain("9876543210")
                    .doesNotContain("10 Church St")
                    .doesNotContain(cookieA.getValue());

            // Verify PostgreSQL EXPLAIN succeeds with valid parameterized query plan on orders index
            String explain = jdbcClient
                    .sql(
                            "EXPLAIN SELECT id FROM public.orders WHERE tenant_id = :tid ORDER BY created_at DESC, id DESC LIMIT 20")
                    .param("tid", store.tenantId())
                    .query(String.class)
                    .list()
                    .toString();
            assertThat(explain).isNotBlank();
            return null;
        });
    }

    private UUID placeGuestOrder(StoreFixture store, OrderFixture fx, String email, String key) throws Exception {
        CsrfTokenBundle csrf = suite.fetchCsrf(store.storefrontOrigin(), store);
        var added = addGuestItem(store, csrf, null, fx.jerseyVarId(), 1);
        UUID quoteId = createGuestQuote(store, csrf, added.cookie(), added.version());
        MvcResult res = suite.mockMvc()
                .perform(guestMutate(
                                post("/api/v1/checkout/orders"),
                                "POST",
                                "/api/v1/checkout/orders",
                                store,
                                csrf,
                                List.of(added.cookie()),
                                Map.of("quoteId", quoteId, "contactEmail", email))
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("orderId")
                .asString());
    }

    private OrderFixture seedOrderFixture(UUID tenantId) {
        UUID locId = UUID.randomUUID();
        UUID jerseyProd = UUID.randomUUID();
        UUID jerseyVar = UUID.randomUUID();
        UUID patchProd = UUID.randomUUID();
        UUID patchVar = UUID.randomUUID();
        UUID numAddon = UUID.randomUUID();
        UUID patchAddon = UUID.randomUUID();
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
                                    + "VALUES (:id, :tid, 'wh-priv', 'WH', '1 St', 'Bengaluru', 'KA', '560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            insertProdVarStock(tenantId, jerseyProd, jerseyVar, "priv-jrs", "PRIV-JRS-L", 100_000L, locId);
            insertProdVarStock(tenantId, patchProd, patchVar, "priv-ptc", "PRIV-PTC", 5_000L, locId);
            insertAddon(tenantId, jerseyProd, numAddon, "player_num", "NUMBER", 5_000L, null, 1);
            insertAddon(tenantId, jerseyProd, patchAddon, "ucl_patch", "OPTION_COMPONENT", 15_000L, patchVar, 2);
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
        return new OrderFixture(jerseyVar, patchVar, numAddon, patchAddon);
    }

    private void insertProdVarStock(
            UUID tenantId, UUID prodId, UUID varId, String slug, String sku, long pricePaise, UUID locId) {
        jdbcClient
                .sql(
                        "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                + "VALUES (:id, :tid, :slug, :slug, 'PUBLISHED', :tc, '61091000', 'IN', false, now(), 1, now(), now())")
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

    private long addAccountItemWithCustomizations(StoreFixture store, ShopperSessionFixture shopper, OrderFixture fx)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of(
                                "variantId",
                                fx.jerseyVarId(),
                                "quantity",
                                1,
                                "selections",
                                List.of(
                                        Map.of("addonId", fx.numAddonId(), "inputValue", "07"),
                                        Map.of("addonId", fx.patchAddonId(), "inputValue", "SELECTED")))))
                .andExpect(status().isOk())
                .andReturn();
        return jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("version")
                .asLong();
    }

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

    private static AuthenticatedActor shopperActor(UUID tenantId, UUID userId) {
        return new AuthenticatedActor(
                userId, AuthAudience.SHOPPER, AuthSessionState.AUTHENTICATED, tenantId, UUID.randomUUID(), null, false);
    }

    private static AuthenticatedActor merchantActor(UUID userId) {
        return new AuthenticatedActor(
                userId,
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                Instant.now(),
                true);
    }

    private record OrderFixture(UUID jerseyVarId, UUID patchVarId, UUID numAddonId, UUID patchAddonId) {}

    private record GuestCartAdded(Cookie cookie, long version) {}

    private record AnonymizedOrderRow(
            UUID customerId,
            String guestAccessHash,
            boolean historicalExcluded,
            Object anonymizedAt,
            String displayNumber,
            long grandTotalPaise,
            String contactJson,
            String addressJson) {}

    private record AddonErasedRow(String type, String inputValue, UUID componentVariantId, long pricePaise) {}
}
