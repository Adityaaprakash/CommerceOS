package com.commerceos.customers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.domain.GuestOrderLinkingPolicy.RejectionReason;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end HTTP, database, RBAC, and tenant-isolation verification for shopper customer
 * profiles, India delivery addresses, pre-4D lazy initialization, guest-linking policy, and
 * merchant customer directory search.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Testcontainers
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class CustomerAccountAndDirectoryIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_9dF4wN8k";
    private static final String MIGRATION_PW = "TestMigPw_6cH7qV2x";
    private static final String RUNTIME_PW = "TestAppPw_4mZ9bT3y";
    private static final String MFA_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_B64 = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CONTROL_TOKEN = IsolationTestSupport.randomSecretBase64();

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
        registry.add("commerceos.auth.mfa-encryption-key", () -> MFA_KEY_B64);
        registry.add("commerceos.auth.csrf-hmac-key", () -> CSRF_KEY_B64);
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_B64);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CONTROL_TOKEN);
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private CustomerReadFacade customerReadFacade;

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState(Instant.parse("2026-12-01T10:00:00Z"));
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void lazyInitializesPre4dVerifiedShopperAndIsolatesIdenticalEmailsAcrossStorefronts() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("arjun@commerceos.test");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();

        // Simulate a verified pre-4D Phase 2 shopper row in Kitroom without any customers row yet.
        UUID legacyShopperId = UUID.randomUUID();
        String legacyEmail = "legacy.phase2@kitroom.example";
        suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            String realArgonHash = jdbcClient
                    .sql("SELECT password_hash FROM public.shopper_identities WHERE id = :id")
                    .param("id", s.kitroomShopper().userId())
                    .query(String.class)
                    .single();
            jdbcClient
                    .sql("""
                            INSERT INTO public.shopper_identities (
                                id, tenant_id, normalized_email, password_hash, display_name,
                                status, verified_at, credential_version, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :email, :hash, 'Legacy Shopper',
                                'ACTIVE', now(), 1, now(), now()
                            )
                            """)
                    .param("id", legacyShopperId)
                    .param("tid", kit.tenantId())
                    .param("email", legacyEmail)
                    .param("hash", realArgonHash)
                    .update();
            return null;
        });

        ShopperSessionFixture legacySession = suite.loginShopper(kit, legacyEmail, "KitShopper!2026X");

        Integer beforeCount = suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> jdbcClient
                        .sql("SELECT count(*)::int FROM public.customers WHERE shopper_identity_id = :sid")
                        .param("sid", legacyShopperId)
                        .query(Integer.class)
                        .single());
        assertThat(beforeCount).isZero();

        MvcResult firstGet = suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/profile", legacySession))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.normalizedEmail").value(legacyEmail))
                .andExpect(jsonPath("$.displayName").value("Legacy Shopper"))
                .andExpect(jsonPath("$.emailVerified").value(true))
                .andReturn();
        String legacyCustomerId = jsonMapper
                .readTree(firstGet.getResponse().getContentAsString())
                .path("id")
                .asString();

        // Repeat GET is idempotent and returns the same customer row.
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/profile", legacySession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(legacyCustomerId));

        // Same-email post-4D shoppers in Kitroom and Loomcraft get independent customer profiles.
        MvcResult kitProfileRes = suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/profile", s.kitroomShopper()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.normalizedEmail").value("arjun@commerceos.test"))
                .andReturn();
        MvcResult loomProfileRes = suite.mockMvc()
                .perform(shopperGet(loom, "/api/v1/account/profile", s.loomcraftShopper()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.normalizedEmail").value("arjun@commerceos.test"))
                .andReturn();

        String kitCustId = jsonMapper
                .readTree(kitProfileRes.getResponse().getContentAsString())
                .path("id")
                .asString();
        String loomCustId = jsonMapper
                .readTree(loomProfileRes.getResponse().getContentAsString())
                .path("id")
                .asString();
        assertThat(kitCustId).isNotEqualTo(loomCustId);

        // If-Match preconditions + profile update syncs Kitroom display name without touching Loomcraft.
        suite.mockMvc()
                .perform(shopperPatch(
                        kit,
                        "/api/v1/account/profile",
                        s.kitroomShopper(),
                        null,
                        Map.of("displayName", "Arjun Updated")))
                .andExpect(status().isPreconditionFailed());
        suite.mockMvc()
                .perform(shopperPatch(
                        kit,
                        "/api/v1/account/profile",
                        s.kitroomShopper(),
                        "99",
                        Map.of("displayName", "Arjun Updated")))
                .andExpect(status().isPreconditionFailed());
        suite.mockMvc()
                .perform(shopperPatch(
                        kit,
                        "/api/v1/account/profile",
                        s.kitroomShopper(),
                        "1",
                        Map.of("displayName", "Arjun Kitroom", "phone", "+91 98765-43210", "marketingConsent", true)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.displayName").value("Arjun Kitroom"))
                .andExpect(jsonPath("$.phone").value("9876543210"))
                .andExpect(jsonPath("$.marketingConsent").value(true));

        suite.mockMvc()
                .perform(shopperGet(loom, "/api/v1/account/profile", s.loomcraftShopper()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("Loom Shopper"))
                .andExpect(jsonPath("$.marketingConsent").value(false));

        // Security checks on /api/v1/account/**: client X-Tenant-Id rejected, merchant/platform rejected, bad
        // CSRF/Origin rejected.
        assertAccountEndpointSecurityBoundaries(kit, s);
    }

    private void assertAccountEndpointSecurityBoundaries(StoreFixture kit, DualTenantScenario s) throws Exception {
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/profile", s.kitroomShopper())
                        .header("X-Tenant-Id", kit.tenantId().toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));
        suite.mockMvc()
                .perform(get("/api/v1/account/profile")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .cookie(s.kitroomOwner().sessionCookie()))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        patch("/api/v1/account/profile")
                                .header("Origin", "https://evil.example")
                                .header("X-CSRF-Token", s.kitroomShopper().csrfToken())
                                .header("If-Match", "2")
                                .cookie(s.kitroomShopper().sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"displayName\":\"Bad Origin\"}"),
                        "PATCH",
                        "/api/v1/account/profile",
                        kit.primaryHost()))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(suite.applySignedInternalHeaders(
                        patch("/api/v1/account/profile")
                                .header("Origin", kit.storefrontOrigin())
                                .header("X-CSRF-Token", "bad-csrf")
                                .header("If-Match", "2")
                                .cookie(s.kitroomShopper().sessionCookie())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"displayName\":\"Bad Csrf\"}"),
                        "PATCH",
                        "/api/v1/account/profile",
                        kit.primaryHost()))
                .andExpect(status().isForbidden());
    }

    @Test
    void enforcesIndiaAddressValidationLimitsDefaultSwitchDeletePromotionAndSameTenantIdor() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("addr.one@commerceos.test");
        StoreFixture kit = s.kitroom();
        ShopperSessionFixture shopper1 = s.kitroomShopper();
        ShopperSessionFixture shopper2 =
                suite.registerAndVerifyShopper(kit, "addr.two@commerceos.test", "ShopTwo!2026B", "Second Shopper");

        // Validation failures: bad PIN, bad state code, bad country, BiDi char, bad mobile.
        suite.mockMvc()
                .perform(shopperPost(
                        kit,
                        "/api/v1/account/addresses",
                        shopper1,
                        Map.of(
                                "recipientName", "Evil\u202EName",
                                "phone", "5555555555",
                                "line1", "10 MG Road",
                                "city", "Bengaluru",
                                "stateCode", "ZZ",
                                "postalCode", "060001",
                                "country", "US")))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // First address auto-promotes to default even when defaultFlag=false or omitted.
        suite.clock().advance(java.time.Duration.ofSeconds(1));
        MvcResult create1 = suite.mockMvc()
                .perform(shopperPost(
                        kit,
                        "/api/v1/account/addresses",
                        shopper1,
                        Map.of(
                                "recipientName", "आर्यन Sharma",
                                "phone", "+91 98765-43210",
                                "line1", "12 Church Street",
                                "line2", "Floor 2",
                                "city", "Bengaluru",
                                "stateCode", "ka",
                                "postalCode", "560001",
                                "defaultFlag", false)))
                .andExpect(status().isCreated())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.defaultFlag").value(true))
                .andExpect(jsonPath("$.phone").value("9876543210"))
                .andExpect(jsonPath("$.stateCode").value("KA"))
                .andExpect(jsonPath("$.country").value("IN"))
                .andReturn();
        String addr1Id = jsonMapper
                .readTree(create1.getResponse().getContentAsString())
                .path("id")
                .asString();

        // Second address with defaultFlag=false leaves addr1 as default.
        suite.clock().advance(java.time.Duration.ofSeconds(1));
        MvcResult create2 = suite.mockMvc()
                .perform(shopperPost(
                        kit,
                        "/api/v1/account/addresses",
                        shopper1,
                        Map.of(
                                "recipientName", "Work Address",
                                "phone", "09123456789",
                                "line1", "44 Indiranagar",
                                "city", "Bengaluru",
                                "stateCode", "KA",
                                "postalCode", "560038",
                                "defaultFlag", false)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.defaultFlag").value(false))
                .andReturn();
        String addr2Id = jsonMapper
                .readTree(create2.getResponse().getContentAsString())
                .path("id")
                .asString();

        // Third address with defaultFlag=true switches default from addr1 to addr3.
        suite.clock().advance(java.time.Duration.ofSeconds(1));
        MvcResult create3 = suite.mockMvc()
                .perform(shopperPost(
                        kit,
                        "/api/v1/account/addresses",
                        shopper1,
                        Map.of(
                                "recipientName", "Home Address",
                                "phone", "9988776655",
                                "line1", "99 Koramangala",
                                "city", "Bengaluru",
                                "stateCode", "KA",
                                "postalCode", "560034",
                                "defaultFlag", true)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.defaultFlag").value(true))
                .andReturn();
        String addr3Id = jsonMapper
                .readTree(create3.getResponse().getContentAsString())
                .path("id")
                .asString();

        // Deleting default addr3 deterministically promotes earliest remaining address (addr1).
        suite.mockMvc()
                .perform(shopperDelete(kit, "/api/v1/account/addresses/" + addr3Id, shopper1))
                .andExpect(status().isNoContent());

        MvcResult listRes = suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/addresses", shopper1))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items =
                jsonMapper.readTree(listRes.getResponse().getContentAsString()).path("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).path("id").asString()).isEqualTo(addr1Id);
        assertThat(items.get(0).path("defaultFlag").asBoolean()).isTrue();
        assertThat(items.get(1).path("id").asString()).isEqualTo(addr2Id);
        assertThat(items.get(1).path("defaultFlag").asBoolean()).isFalse();

        // Same-tenant customer IDOR attempts fail with 404 NOT_FOUND.
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/addresses/" + addr1Id, shopper2))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperPatch(
                        kit, "/api/v1/account/addresses/" + addr1Id, shopper2, "1", Map.of("city", "Mumbai")))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(shopperDelete(kit, "/api/v1/account/addresses/" + addr1Id, shopper2))
                .andExpect(status().isNotFound());

        // Patch addr2 with stale version -> 412; valid version switching default -> succeeds.
        suite.mockMvc()
                .perform(shopperPatch(
                        kit, "/api/v1/account/addresses/" + addr2Id, shopper1, "9", Map.of("defaultFlag", true)))
                .andExpect(status().isPreconditionFailed());
        suite.mockMvc()
                .perform(shopperPatch(
                        kit,
                        "/api/v1/account/addresses/" + addr2Id,
                        shopper1,
                        "1",
                        Map.of("defaultFlag", true, "clearLine2", true)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.defaultFlag").value(true));
    }

    @Test
    void enforcesMerchantDirectorySearchRbacCursorBindingTenantLifecycleAndGuestLinkingPolicy() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("dir.shopper@commerceos.test");
        StoreFixture kit = s.kitroom();
        StoreFixture loom = s.loomcraft();

        // Trigger customer creation and add an address for savedAddressCount verification.
        suite.mockMvc()
                .perform(shopperPatch(
                        kit,
                        "/api/v1/account/profile",
                        s.kitroomShopper(),
                        "1",
                        Map.of("displayName", "Rohan Verma", "phone", "9876501234")))
                .andExpect(status().isOk());
        suite.clock().advance(java.time.Duration.ofSeconds(1));
        suite.registerAndVerifyShopper(kit, "priya.nair@kitroom.example", "Priya!2026Z", "Priya Nair");

        // Ensure address count=1 on Rohan Verma, 0 raw street lines exposed in merchant directory.
        suite.mockMvc()
                .perform(shopperPost(
                        kit,
                        "/api/v1/account/addresses",
                        s.kitroomShopper(),
                        Map.of(
                                "recipientName", "Rohan Verma",
                                "phone", "9876501234",
                                "line1", "Secret Street 77",
                                "city", "Mumbai",
                                "stateCode", "MH",
                                "postalCode", "400001")))
                .andExpect(status().isCreated());

        // Invite MANAGER and FINANCE in Kitroom for RBAC matrix verification.
        MerchantSessionFixture manager = suite.enrollMfa(
                suite.registerAndVerifyMerchant("kit.manager@commerceos.test", "MgrPassword!2026M", "Kit Manager"));
        MerchantSessionFixture finance = suite.enrollMfa(
                suite.registerAndVerifyMerchant("kit.finance@commerceos.test", "FinPassword!2026F", "Kit Finance"));
        suite.inviteAndAccept(
                s.kitroomOwner(), kit.tenantId(), manager.email(), SystemRole.MANAGER, List.of(), manager);
        suite.inviteAndAccept(
                s.kitroomOwner(), kit.tenantId(), finance.email(), SystemRole.FINANCE, List.of(), finance);

        // MANAGER and OWNER allowed; CATALOG (shared on loom), FULFILMENT (kitroomSupport), FINANCE, Shopper, Platform
        // denied.
        MvcResult dirRes = suite.mockMvc()
                .perform(merchantGet(manager, kit.tenantId(), "/api/v1/merchant/customers?q=rohan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].displayName").value("Rohan Verma"))
                .andExpect(jsonPath("$.items[0].emailMasked").value("d***@commerceos.test"))
                .andExpect(jsonPath("$.items[0].phoneMasked").value("******1234"))
                .andExpect(jsonPath("$.items[0].savedAddressCount").value(1))
                .andReturn();
        String dirJson = dirRes.getResponse().getContentAsString();
        assertThat(dirJson).doesNotContain("Secret Street 77").doesNotContain("dir.shopper@commerceos.test");
        String rohanCustomerId =
                jsonMapper.readTree(dirJson).path("items").get(0).path("id").asString();

        // Detail endpoint shows savedAddressCount=1, never raw address lines.
        MvcResult detailRes = suite.mockMvc()
                .perform(merchantGet(s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers/" + rohanCustomerId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.savedAddressCount").value(1))
                .andExpect(jsonPath("$.emailVerified").value(true))
                .andReturn();
        assertThat(detailRes.getResponse().getContentAsString()).doesNotContain("Secret Street 77");

        // Cross-tenant detail lookup returns 404.
        suite.mockMvc()
                .perform(merchantGet(
                        s.loomcraftOwner(), loom.tenantId(), "/api/v1/merchant/customers/" + rohanCustomerId))
                .andExpect(status().isNotFound());

        // Keyset pagination & cursor tamper/filter/tenant mismatch rejection.
        MvcResult page1 = suite.mockMvc()
                .perform(merchantGet(s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers?limit=1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn();
        String cursor = jsonMapper
                .readTree(page1.getResponse().getContentAsString())
                .path("nextCursor")
                .asString();
        suite.mockMvc()
                .perform(merchantGet(
                        s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers?limit=1&cursor=" + cursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));
        suite.mockMvc()
                .perform(
                        merchantGet(s.loomcraftOwner(), loom.tenantId(), "/api/v1/merchant/customers?cursor=" + cursor))
                .andExpect(status().isBadRequest());
        suite.mockMvc()
                .perform(merchantGet(
                        s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers?q=priya&cursor=" + cursor))
                .andExpect(status().isBadRequest());

        // Verify EXPLAIN uses pg_trgm / index lookup on customer search when sequential scans disabled.
        String planText = suite.executeInTrustedTenantTx(kit.tenantId(), () -> {
            jdbcClient
                    .sql("SELECT set_config('enable_seqscan', 'off', true)")
                    .query(String.class)
                    .single();
            List<String> lines = jdbcClient
                    .sql("""
                            EXPLAIN SELECT id FROM public.customers
                            WHERE tenant_id = :tid
                              AND anonymized_at IS NULL
                              AND (lower(display_name) LIKE :q OR normalized_email LIKE :q OR phone LIKE :q)
                            """)
                    .param("tid", kit.tenantId())
                    .param("q", "%rohan%")
                    .query(String.class)
                    .list();
            return String.join("\n", lines);
        });
        assertThat(planText).containsAnyOf("idx_customers_tenant_", "Index", "Bitmap");

        // RBAC denials, guest-order linking checks, and suspended tenant lifecycle verification.
        assertDirectoryRbacAndLifecycle(s, kit, loom, finance, rohanCustomerId);
    }

    private void assertDirectoryRbacAndLifecycle(
            DualTenantScenario s,
            StoreFixture kit,
            StoreFixture loom,
            MerchantSessionFixture finance,
            String rohanCustomerId)
            throws Exception {
        // RBAC denials on directory and privacy queue endpoints.
        suite.mockMvc()
                .perform(merchantGet(s.kitroomSupport(), kit.tenantId(), "/api/v1/merchant/customers"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(finance, kit.tenantId(), "/api/v1/merchant/customers"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(s.sharedMerchant(), loom.tenantId(), "/api/v1/merchant/customers"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet(s.kitroomSupport(), kit.tenantId(), "/api/v1/merchant/privacy-requests"))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(get("/api/v1/merchant/customers")
                        .header("Origin", kit.storefrontOrigin())
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(s.kitroomShopper().sessionCookie()))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(get("/api/v1/merchant/customers")
                        .header("Origin", TenantIsolationSuite.PLATFORM_ORIGIN)
                        .header("X-Tenant-Id", kit.tenantId().toString())
                        .cookie(s.platformRequester().sessionCookie()))
                .andExpect(status().isForbidden());

        // Search inference protection: short queries (<3) rejected 422; partial email/phone substrings return 0
        // matches while exact email, exact phone, and last-4 phone work legitimately.
        suite.mockMvc()
                .perform(merchantGet(s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers?q=98"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        suite.mockMvc()
                .perform(merchantGet(s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers?q=650"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        suite.mockMvc()
                .perform(merchantGet(s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers?q=dir.s"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        suite.mockMvc()
                .perform(merchantGet(
                        s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers?q=dir.shopper@commerceos.test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));
        suite.mockMvc()
                .perform(merchantGet(s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers?q=9876501234"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));
        suite.mockMvc()
                .perform(merchantGet(s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers?q=1234"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1));

        // Guest order linking prerequisites against persisted customer + ShopperIdentityPort.
        UUID custUuid = UUID.fromString(rohanCustomerId);
        var sameStoreOk = customerReadFacade.evaluateGuestOrderLinking(
                kit.tenantId(), s.kitroomShopper().userId(), "DIR.SHOPPER@COMMERCEOS.TEST", null, false);
        assertThat(sameStoreOk.eligible()).isTrue();
        assertThat(sameStoreOk.reason()).isEqualTo(RejectionReason.NONE);
        assertThat(sameStoreOk.customerId()).isEqualTo(custUuid);

        var historicallyExcluded = customerReadFacade.evaluateGuestOrderLinking(
                kit.tenantId(), s.kitroomShopper().userId(), "DIR.SHOPPER@COMMERCEOS.TEST", null, true);
        assertThat(historicallyExcluded.eligible()).isFalse();
        assertThat(historicallyExcluded.reason()).isEqualTo(RejectionReason.HISTORICAL_ORDER_EXCLUDED);

        // Loomcraft shopper identity must never link inside Kitroom even with identical email.
        var crossStoreDenied = customerReadFacade.evaluateGuestOrderLinking(
                kit.tenantId(), s.loomcraftShopper().userId(), "dir.shopper@commerceos.test", null, false);
        assertThat(crossStoreDenied.eligible()).isFalse();
        assertThat(crossStoreDenied.customerId()).isNull();

        // Suspended tenant blocks both merchant customer endpoints and storefront shopper account endpoints.
        tenantProvisioningService.updateTenantStatus(kit.tenantId(), TenantStatus.SUSPENDED, "Suspend check");
        suite.mockMvc()
                .perform(merchantGet(s.kitroomOwner(), kit.tenantId(), "/api/v1/merchant/customers"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_SUSPENDED"));
        suite.mockMvc()
                .perform(shopperGet(kit, "/api/v1/account/profile", s.kitroomShopper()))
                .andExpect(status().isForbidden());
    }

    private MockHttpServletRequestBuilder shopperGet(StoreFixture store, String path, ShopperSessionFixture session) {
        return suite.applySignedInternalHeaders(
                get(path).header("Origin", store.storefrontOrigin()).cookie(session.sessionCookie()),
                "GET",
                path,
                store.primaryHost());
    }

    private MockHttpServletRequestBuilder shopperPost(
            StoreFixture store, String path, ShopperSessionFixture session, Object body) throws Exception {
        return suite.signedStorefrontPost(store, path, session, body);
    }

    private MockHttpServletRequestBuilder shopperPatch(
            StoreFixture store, String path, ShopperSessionFixture session, String ifMatch, Object body)
            throws Exception {
        MockHttpServletRequestBuilder req = patch(path)
                .header("Origin", store.storefrontOrigin())
                .header("X-CSRF-Token", session.csrfToken())
                .cookie(session.sessionCookie())
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(body));
        if (ifMatch != null) {
            req.header("If-Match", ifMatch);
        }
        return suite.applySignedInternalHeaders(req, "PATCH", path, store.primaryHost());
    }

    private MockHttpServletRequestBuilder shopperDelete(
            StoreFixture store, String path, ShopperSessionFixture session) {
        return suite.applySignedInternalHeaders(
                delete(path)
                        .header("Origin", store.storefrontOrigin())
                        .header("X-CSRF-Token", session.csrfToken())
                        .cookie(session.sessionCookie()),
                "DELETE",
                path,
                store.primaryHost());
    }

    private MockHttpServletRequestBuilder merchantGet(MerchantSessionFixture merchant, UUID tenantId, String path) {
        return get(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(merchant.sessionCookie());
    }
}
