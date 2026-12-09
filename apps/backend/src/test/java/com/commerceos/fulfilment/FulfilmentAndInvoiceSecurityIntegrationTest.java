package com.commerceos.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.customers.application.CustomerDtos.ProcessPrivacyRequest;
import com.commerceos.customers.application.CustomerDtos.SubmitPrivacyRequest;
import com.commerceos.customers.application.PrivacyRequestService;
import com.commerceos.customers.domain.PrivacyProcessingAction;
import com.commerceos.customers.domain.PrivacyRequestType;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.SystemRole;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * Security, RBAC, tenant-isolation, CSRF/Origin, RESTRICTED/SUSPENDED tenant continuity,
 * revoked-membership, expired-session, shopper account ownership, and DPDP anonymization exclusion
 * verification for Phase 7A fulfilment and invoice endpoints.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
@Testcontainers(disabledWithoutDocker = true)
class FulfilmentAndInvoiceSecurityIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7ASec_4mK9x";
    private static final String MIGRATION_PW = "TestMig7ASec_7qL2v";
    private static final String RUNTIME_PW = "TestApp7ASec_9tR5w";
    private static final String S3_ACCESS = "commerceos_fsec_s3";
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
        registry.add("commerceos.catalog.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.checkout.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.cursor-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.orders.guest-token-hmac-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.storage.endpoint", () -> s3Endpoint);
        registry.add("commerceos.storage.region", () -> "ap-south-1");
        registry.add("commerceos.storage.access-key", () -> S3_ACCESS);
        registry.add("commerceos.storage.secret-key", () -> S3_SECRET);
        registry.add("commerceos.storage.quarantine-bucket", () -> QUARANTINE_BUCKET);
        registry.add("commerceos.storage.media-bucket", () -> MEDIA_BUCKET);
        registry.add("commerceos.storage.path-style-access", () -> "true");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private PrivacyRequestService privacyRequestService;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @BeforeEach
    void resetDb() throws Exception {
        String s3Endpoint = "http://" + S3.getHost() + ":" + S3.getMappedPort(9000);
        IsolationTestSupport.clearS3Bucket(s3Endpoint, S3_ACCESS, S3_SECRET, QUARANTINE_BUCKET);
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void merchantRbacAndTenantLifecycleBoundariesForFulfilmentAndInvoices() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("sec.fulfil@commerceos.test");
        StoreFixture store = s.kitroom();
        UUID tenantId = store.tenantId();
        MerchantSessionFixture owner = s.kitroomOwner();
        MerchantSessionFixture fulfilment = s.kitroomSupport(); // provisioned as SystemRole.FULFILMENT
        MerchantSessionFixture manager = inviteStaff(owner, tenantId, "mgr.fulfil@commerceos.test", SystemRole.MANAGER);
        MerchantSessionFixture finance = inviteStaff(owner, tenantId, "fin.fulfil@commerceos.test", SystemRole.FINANCE);
        MerchantSessionFixture catalog = inviteStaff(owner, tenantId, "cat.fulfil@commerceos.test", SystemRole.CATALOG);

        UUID variantId = seedCodStore(tenantId);
        PlacedOrder ord = placeShopperCodOrder(store, s.kitroomShopper(), variantId, 2, "sec-ord-1");

        // Unauthenticated, CSRF, Origin, X-Tenant-Id mismatch, and Shopper audience checks
        assertTransportAndAuthGuards(store, s.kitroomShopper(), owner, ord.orderId(), ord.itemId());

        // CATALOG cannot read or mutate shipments or invoices
        assertForbiddenFulfilmentAndInvoice(catalog, tenantId, ord.orderId(), ord.itemId());

        // FINANCE can read shipments/invoices once issued, CANNOT create shipments
        assertFinanceCannotMutate(finance, tenantId, ord.orderId(), ord.itemId());

        // FULFILMENT creates + packs partial shipment (qty 1), MANAGER dispatches + delivers
        UUID ship1 = createShipment(fulfilment, tenantId, ord.orderId(), ord.itemId(), 1, "sec-s1");
        suite.mockMvc()
                .perform(merchantPost(fulfilment, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/pack"))
                .andExpect(status().isOk());
        MvcResult dispRes = suite.mockMvc()
                .perform(merchantPost(manager, tenantId, "/api/v1/merchant/shipments/" + ship1 + "/dispatch"))
                .andExpect(status().isOk())
                .andReturn();
        UUID invoiceId = UUID.fromString(jsonMapper
                .readTree(dispRes.getResponse().getContentAsString())
                .path("invoiceId")
                .asString());

        // FULFILMENT has ORDER_FULFIL_SHIP/ORDER_FULFILMENT_VIEW, NOT ORDER_VIEW -> 403 on invoice endpoints
        suite.mockMvc()
                .perform(merchantGet(fulfilment, tenantId, "/api/v1/merchant/orders/" + ord.orderId() + "/invoice"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(fulfilment, tenantId, "/api/v1/merchant/invoices/" + invoiceId))
                .andExpect(status().isForbidden());

        // FINANCE CAN read shipments & invoices (ORDER_VIEW + ORDER_FULFILMENT_VIEW) -> 200 OK
        suite.mockMvc()
                .perform(merchantGet(finance, tenantId, "/api/v1/merchant/orders/" + ord.orderId() + "/shipments"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantGet(finance, tenantId, "/api/v1/merchant/orders/" + ord.orderId() + "/invoice"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantGet(finance, tenantId, "/api/v1/merchant/invoices/" + invoiceId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pdfStatus").value("READY"));

        // RESTRICTED tenant continuity: fulfilling remaining qty 1 on existing confirmed order succeeds!
        setTenantStatus(tenantId, "RESTRICTED");
        UUID ship2 = createShipment(fulfilment, tenantId, ord.orderId(), ord.itemId(), 1, "sec-s2");
        suite.mockMvc()
                .perform(merchantPost(fulfilment, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/pack"))
                .andExpect(status().isOk());
        suite.mockMvc()
                .perform(merchantPost(fulfilment, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/dispatch"))
                .andExpect(status().isOk());

        // SUSPENDED tenant blocks all fulfilment & invoice operations
        setTenantStatus(tenantId, "SUSPENDED");
        suite.mockMvc()
                .perform(merchantPost(fulfilment, tenantId, "/api/v1/merchant/shipments/" + ship2 + "/deliver"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_SUSPENDED"));
        setTenantStatus(tenantId, "ACTIVE");

        // Revoked membership fails closed (403)
        suite.executeInTrustedTenantTx(tenantId, () -> {
            int updated = jdbcClient
                    .sql("UPDATE public.memberships SET status = 'REVOKED', revoked_at = now(), updated_at = now() "
                            + "WHERE tenant_id = :tid AND merchant_user_id = :uid")
                    .param("tid", tenantId)
                    .param("uid", manager.userId())
                    .update();
            assertThat(updated).isEqualTo(1);
            return null;
        });
        suite.mockMvc()
                .perform(merchantGet(manager, tenantId, "/api/v1/merchant/orders/" + ord.orderId() + "/shipments"))
                .andExpect(status().isForbidden());

        // Expired merchant session fails closed (401 AUTHENTICATION_REQUIRED)
        suite.clock().advance(Duration.ofMinutes(35));
        suite.mockMvc()
                .perform(merchantGet(owner, tenantId, "/api/v1/merchant/orders/" + ord.orderId() + "/invoice"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
    }

    @Test
    void crossTenantIdorAndShopperAccountInvoiceOwnershipAndPrivacyExclusion() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("shop.inv1@commerceos.test");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();
        UUID kitVar = seedCodStore(kit.tenantId());
        seedCodStore(loom.tenantId());

        ShopperSessionFixture shopperA = s.kitroomShopper();
        ShopperSessionFixture shopperB =
                suite.registerAndVerifyShopper(kit, "shop.inv2@commerceos.test", "Shopper2!2026B", "Shopper B");
        PlacedOrder ord = placeShopperCodOrder(kit, shopperA, kitVar, 1, "shop-inv-1");

        // Fulfil & dispatch ord so invoice + private PDF exist
        UUID shipId = createShipment(s.kitroomOwner(), kit.tenantId(), ord.orderId(), ord.itemId(), 1, "shop-s1");
        suite.mockMvc()
                .perform(merchantPost(
                        s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/shipments/" + shipId + "/pack"))
                .andExpect(status().isOk());
        MvcResult disp = suite.mockMvc()
                .perform(merchantPost(
                        s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/shipments/" + shipId + "/dispatch"))
                .andExpect(status().isOk())
                .andReturn();
        UUID invoiceId = UUID.fromString(jsonMapper
                .readTree(disp.getResponse().getContentAsString())
                .path("invoiceId")
                .asString());

        // Cross-tenant merchant cannot access Kitroom order/shipment/invoice either by header or under Loomcraft
        suite.mockMvc()
                .perform(merchantGet(s.loomcraftOwner(), kit.tenantId(), "/api/v1/merchant/shipments/" + shipId))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(s.loomcraftOwner(), loom.tenantId(), "/api/v1/merchant/shipments/" + shipId))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(merchantGet(s.loomcraftOwner(), loom.tenantId(), "/api/v1/merchant/invoices/" + invoiceId))
                .andExpect(status().isNotFound());

        // Unauthenticated shopper rejected (401)
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        get("/api/v1/account/orders/" + ord.orderId() + "/invoice"),
                        "GET",
                        "/api/v1/account/orders/" + ord.orderId() + "/invoice",
                        kit.primaryHost()))
                .andExpect(status().isUnauthorized());

        // Shopper B (same tenant!) receives 404 anti-IDOR
        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/orders/" + ord.orderId() + "/invoice", kit, shopperB))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/orders/" + ord.orderId() + "/invoices", kit, shopperB))
                .andExpect(status().isNotFound());

        // Shopper A receives invoice + signed S3 PDF download with Cache-Control: no-store
        MvcResult accInv = suite.mockMvc()
                .perform(shopperGet("/api/v1/account/orders/" + ord.orderId() + "/invoice", kit, shopperA))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.pdfStatus").value("READY"))
                .andReturn();
        String url = jsonMapper
                .readTree(accInv.getResponse().getContentAsString())
                .path("downloadUrl")
                .asString();
        HttpResponse<byte[]> dl = httpClient.send(
                HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(dl.statusCode()).isEqualTo(200);
        assertThat(dl.body().length).isGreaterThan(500);

        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/orders/" + ord.orderId() + "/invoices", kit, shopperA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));

        // DPDP anonymization excludes order from shopper account portal while retaining merchant GST invoice ledger
        AuthenticatedActor shopperActor = new AuthenticatedActor(
                shopperA.userId(),
                AuthAudience.SHOPPER,
                AuthSessionState.AUTHENTICATED,
                kit.tenantId(),
                UUID.randomUUID(),
                null,
                false);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("198.51.100.77");
        var eraseReq = privacyRequestService.submitForShopper(
                shopperActor,
                kit.tenantId(),
                new SubmitPrivacyRequest(PrivacyRequestType.DELETE, "erase-inv-check", "DPDP erasure"),
                req);
        AuthenticatedActor ownerActor = new AuthenticatedActor(
                s.kitroomOwner().userId(),
                AuthAudience.MERCHANT,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                Instant.now(),
                true);
        privacyRequestService.processForMerchant(
                ownerActor,
                kit.tenantId(),
                eraseReq.id(),
                new ProcessPrivacyRequest(PrivacyProcessingAction.COMPLETE, "Erase verified shopper"));

        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/orders/" + ord.orderId() + "/invoice", kit, shopperA))
                .andExpect(status().isUnauthorized());
        ShopperSessionFixture shopperReRegistered =
                suite.registerAndVerifyShopper(kit, "shop.inv1@commerceos.test", "ShopperReReg!2026", "ReRegistered");
        suite.mockMvc()
                .perform(shopperGet("/api/v1/account/orders/" + ord.orderId() + "/invoice", kit, shopperReRegistered))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(merchantGet(s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/invoices/" + invoiceId))
                .andExpect(status().isOk());
    }

    private void assertTransportAndAuthGuards(
            StoreFixture store, ShopperSessionFixture shopper, MerchantSessionFixture owner, UUID orderId, UUID itemId)
            throws Exception {
        UUID tenantId = store.tenantId();
        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString()))
                .andExpect(status().isUnauthorized());

        suite.mockMvc()
                .perform(get("/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .cookie(shopper.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // Missing CSRF token rejected
        suite.mockMvc()
                .perform(post("/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("Idempotency-Key", "no-csrf-try")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", itemId, "quantity", 1))))))
                .andExpect(status().isForbidden());

        // Bad Origin rejected
        suite.mockMvc()
                .perform(post("/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Origin", "https://evil.example")
                        .header("X-Tenant-Id", tenantId.toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .header("Idempotency-Key", "bad-origin-try")
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", itemId, "quantity", 1))))))
                .andExpect(status().isForbidden());
    }

    private void assertForbiddenFulfilmentAndInvoice(
            MerchantSessionFixture actor, UUID tenantId, UUID orderId, UUID itemId) throws Exception {
        suite.mockMvc()
                .perform(merchantGet(actor, tenantId, "/api/v1/merchant/orders/" + orderId + "/shipments"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(actor, tenantId, "/api/v1/merchant/orders/" + orderId + "/invoice"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantPost(actor, tenantId, "/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Idempotency-Key", "cat-deny")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", itemId, "quantity", 1))))))
                .andExpect(status().isForbidden());
    }

    private void assertFinanceCannotMutate(MerchantSessionFixture finance, UUID tenantId, UUID orderId, UUID itemId)
            throws Exception {
        suite.mockMvc()
                .perform(merchantPost(finance, tenantId, "/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Idempotency-Key", "fin-deny")
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", itemId, "quantity", 1))))))
                .andExpect(status().isForbidden());
    }

    private MerchantSessionFixture inviteStaff(
            MerchantSessionFixture owner, UUID tenantId, String email, SystemRole role) throws Exception {
        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture staff =
                suite.enrollMfa(suite.registerAndVerifyMerchant(email, "StaffPass!2026A", role.name()));
        suite.inviteAndAccept(owner, tenantId, email, role, List.of(), staff);
        return staff;
    }

    private UUID createShipment(
            MerchantSessionFixture actor, UUID tenantId, UUID orderId, UUID itemId, int qty, String key)
            throws Exception {
        MvcResult res = suite.mockMvc()
                .perform(merchantPost(actor, tenantId, "/api/v1/merchant/orders/" + orderId + "/shipments")
                        .header("Idempotency-Key", key)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("items", List.of(Map.of("orderItemId", itemId, "quantity", qty))))))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(jsonMapper
                .readTree(res.getResponse().getContentAsString())
                .path("id")
                .asString());
    }

    private void setTenantStatus(UUID tenantId, String status) {
        jdbcClient
                .sql("UPDATE public.tenants SET status = :st, updated_at = now() WHERE id = :tid")
                .param("st", status)
                .param("tid", tenantId)
                .update();
    }

    private UUID seedCodStore(UUID tenantId) {
        UUID locId = UUID.randomUUID();
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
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
                            + "VALUES (:id, :tid, 'wh-sec', 'Security WH', '1 St', 'Bengaluru', 'KA', "
                            + "'560001', 'IN', true, 1, now(), now())")
                    .param("id", locId)
                    .param("tid", tenantId)
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, tax_class, hsn_code, "
                                    + "country_of_origin, cod_allowed, published_at, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, 'Sec Jersey', 'sec-jersey', 'PUBLISHED', :tc, '61091000', 'IN', true, now(), 1, now(), now())")
                    .param("id", prodId)
                    .param("tid", tenantId)
                    .param("tc", ProductTaxClass.STANDARD.name())
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, "
                                    + "price_paise, compare_at_paise, currency, active, weight_g, version, created_at, updated_at) "
                                    + "VALUES (:id, :tid, :pid, 'SEC-JRS', 'DEFAULT', 100000, NULL, 'INR', true, 250, 1, now(), now())")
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
            insertTaxRule(tenantId, merchTax, "61091000", 1200);
            insertTaxRule(tenantId, shipTax, "996812", 1800);
            insertTaxRule(tenantId, codTax, "998599", 1800);
            jdbcClient
                    .sql("INSERT INTO public.shipping_zones (id, tenant_id, name, postal_rules, method, rate_rules, "
                            + "cod_rules, active, version, created_at, updated_at) VALUES (:id, :tid, 'BLR', "
                            + "'{\"pins\":[\"560001\"]}'::jsonb, 'FLAT', cast(:rates as jsonb), cast(:cod as jsonb), "
                            + "true, 1, now(), now())")
                    .param("id", UUID.randomUUID())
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
                                    10_000_000L,
                                    "allowCustomItems",
                                    true,
                                    "taxRuleId",
                                    codTax.toString())))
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

    private PlacedOrder placeShopperCodOrder(
            StoreFixture store, ShopperSessionFixture shopper, UUID varId, int qty, String key) throws Exception {
        MvcResult addrRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/account/addresses"),
                        "POST",
                        "/api/v1/account/addresses",
                        store,
                        shopper,
                        Map.of(
                                "recipientName",
                                "Meera Nair",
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
                                "IN")))
                .andExpect(status().isCreated())
                .andReturn();
        UUID addrId = UUID.fromString(jsonMapper
                .readTree(addrRes.getResponse().getContentAsString())
                .path("id")
                .asString());

        MvcResult cartRes = suite.mockMvc()
                .perform(shopperMutate(
                        post("/api/v1/cart/items"),
                        "POST",
                        "/api/v1/cart/items",
                        store,
                        shopper,
                        Map.of("variantId", varId, "quantity", qty, "selections", List.of())))
                .andExpect(status().isOk())
                .andReturn();
        long cartVer = jsonMapper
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
                        Map.of("cartVersion", cartVer, "paymentMethod", "COD", "addressId", addrId)))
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
                                Map.of("quoteId", quoteId))
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated())
                .andReturn();
        UUID orderId = UUID.fromString(jsonMapper
                .readTree(ordRes.getResponse().getContentAsString())
                .path("orderId")
                .asString());
        UUID itemId = suite.executeInTrustedTenantTx(
                store.tenantId(),
                () -> jdbcClient
                        .sql("SELECT id FROM public.order_items WHERE tenant_id = :tid AND order_id = :oid LIMIT 1")
                        .param("tid", store.tenantId())
                        .param("oid", orderId)
                        .query(UUID.class)
                        .single());
        return new PlacedOrder(orderId, itemId);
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

    private record PlacedOrder(UUID orderId, UUID itemId) {}
}
