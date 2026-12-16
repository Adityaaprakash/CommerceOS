package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.PlatformSessionFixture;
import com.commerceos.isolation.TenantIsolationSuite.ShopperSessionFixture;
import com.commerceos.platformops.internal.analytics.AnalyticsAggregationCoordinator;
import com.commerceos.platformops.internal.analytics.CommerceAnalyticsIngestionService;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.tenancy.application.SystemRole;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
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
 * End-to-end MockMvc + PostgreSQL + Redis verification for Phase 7E.3 merchant analytics APIs,
 * financial reconciliation, UTC/Asia-Kolkata equivalence, empty/validation responses, RBAC/MFA/RLS,
 * lifecycle continuity, connection-pool hygiene, and strict PII absence.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({IsolationTestSupport.HarnessBeansConfig.class, TenantIsolationSuite.Config.class})
class MerchantAnalyticsApiAndReconciliationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7E3_3mK8x";
    private static final String MIGRATION_PW = "TestMig7E3_6qL4v";
    private static final String RUNTIME_PW = "TestApp7E3_9tR2w";
    private static final String STAFF_PW = "StrongPass#Anl7E3";
    private static final String SECRET_CUSTOMER_NAME = "Aarav SecretCustomer";
    private static final String SECRET_CUSTOMER_EMAIL = "aarav.secret@private.example";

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
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private CommerceAnalyticsIngestionService ingestionService;

    @Autowired
    private AnalyticsAggregationCoordinator coordinator;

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
    void reconcilesKpiSummaryTrendsTimezonesLateEventsAndEmptyRangesWithoutPii() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("anl.recon@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();

        // Empty-data tenant query returns clean zero summary + empty trend array (zero fake points).
        suite.mockMvc()
                .perform(merchantGet(
                        kitOwner,
                        kitId,
                        "/api/v1/merchant/analytics?startDate=2026-12-01&endDate=2026-12-05&timezone=UTC"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.summary.eligibleOrderCount").value(0))
                .andExpect(jsonPath("$.summary.netSalesPaise").value(0))
                .andExpect(jsonPath("$.dailyTrend").isEmpty())
                .andExpect(jsonPath("$.freshness.upToDate").value(true));

        // Seed multi-day Kitroom & Loomcraft commercial fixtures:
        // Order A: 2026-12-16T10:00:00Z (Dec 16 UTC & IST): Prepaid 100k subtotal, 10k disc, 76_271 taxable,
        //          13_729 tax, 90_000 grand + capture 90_000.
        // Order B: 2026-12-16T19:00:00Z (Dec 16 UTC, Dec 17 IST): Prepaid 2 units, 60k subtotal, 50_847 taxable,
        //          9_153 tax, 60_000 grand + capture 60_000 + refund 1 unit (30_000 / 25_424 product).
        // Excluded: PENDING_PAYMENT order (40k), is_test order (50k), Credit Note duplicate guard, replacement (+1).
        // Beta tenant Loomcraft order (99k) stays isolated.
        Instant t10 = Instant.parse("2026-12-16T10:00:00Z");
        Instant t19 = Instant.parse("2026-12-16T19:00:00Z");
        SeededHandles handles = seedKitroomAndLoomcraftFixtures(kitId, loomId, t10, t19);
        coordinator.runForTenant(kitId);
        coordinator.runForTenant(loomId);

        MvcResult utcRes = suite.mockMvc()
                .perform(merchantGet(
                        kitOwner,
                        kitId,
                        "/api/v1/merchant/analytics?startDate=2026-12-16&endDate=2026-12-17&timezone=UTC"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timezone").value("UTC"))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.freshness.upToDate").value(true))
                .andExpect(jsonPath("$.dailyTrend.length()").value(1))
                .andReturn();
        String utcBody = utcRes.getResponse().getContentAsString();
        JsonNode utcJson = jsonMapper.readTree(utcBody);
        assertZeroPii(utcBody);
        assertSummaryReconcilesExactlyWithDailyTrend(utcJson);

        assertThat(utcJson.at("/summary/eligibleOrderCount").asInt()).isEqualTo(2);
        assertThat(utcJson.at("/summary/prepaidOrderCount").asInt()).isEqualTo(2);
        assertThat(utcJson.at("/summary/replacementOrderCount").asInt()).isEqualTo(1);
        assertThat(utcJson.at("/summary/refundCount").asInt()).isEqualTo(1);
        assertThat(utcJson.at("/summary/unitsSold").asInt()).isEqualTo(3);
        assertThat(utcJson.at("/summary/grossMerchandiseValuePaise").asLong()).isEqualTo(160_000L);
        assertThat(utcJson.at("/summary/discountsPaise").asLong()).isEqualTo(10_000L);
        assertThat(utcJson.at("/summary/merchandiseTaxablePaise").asLong()).isEqualTo(127_118L);
        assertThat(utcJson.at("/summary/recognizedProductRefundPaise").asLong()).isEqualTo(25_424L);
        assertThat(utcJson.at("/summary/netSalesPaise").asLong()).isEqualTo(127_118L - 25_424L);

        // Equivalent Asia/Kolkata range splits across Dec 16 & Dec 17 IST while summing to identical totals!
        MvcResult istRes = suite.mockMvc()
                .perform(merchantGet(
                        kitOwner,
                        kitId,
                        "/api/v1/merchant/analytics?startDate=2026-12-16&endDate=2026-12-17&timezone=Asia/Kolkata"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timezone").value("Asia/Kolkata"))
                .andExpect(jsonPath("$.dailyTrend.length()").value(2))
                .andReturn();
        JsonNode istJson = jsonMapper.readTree(istRes.getResponse().getContentAsString());
        assertSummaryReconcilesExactlyWithDailyTrend(istJson);
        assertThat(istJson.at("/summary/eligibleOrderCount").asInt())
                .isEqualTo(utcJson.at("/summary/eligibleOrderCount").asInt());
        assertThat(istJson.at("/summary/netSalesPaise").asLong())
                .isEqualTo(utcJson.at("/summary/netSalesPaise").asLong());
        assertThat(istJson.at("/dailyTrend/0/metricDay").asString()).isEqualTo("2026-12-16");
        assertThat(istJson.at("/dailyTrend/0/netSalesPaise").asLong()).isEqualTo(76_271L);
        assertThat(istJson.at("/dailyTrend/1/metricDay").asString()).isEqualTo("2026-12-17");
        assertThat(istJson.at("/dailyTrend/1/netSalesPaise").asLong()).isEqualTo(50_847L - 25_424L);

        // Late-arriving second refund event on Dec 17 UTC shifts freshness temporarily, then converges after worker
        // run.
        Instant lateAt = Instant.parse("2026-12-17T06:00:00Z");
        UUID lateRefundId = seedLateGatewayRefund(kitId, handles.orderAId(), handles.txAId(), 90_000L, 1, lateAt);
        ingestionService.ingestOutboxClaim(
                claim(kitId, "payments.refund_succeeded.v1", "{\"refundId\":\"" + lateRefundId + "\"}", lateAt));

        suite.mockMvc()
                .perform(merchantGet(
                        kitOwner,
                        kitId,
                        "/api/v1/merchant/analytics?startDate=2026-12-16&endDate=2026-12-17&timezone=UTC"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.freshness.upToDate").value(false))
                .andExpect(jsonPath("$.freshness.pendingDirtyBuckets").value(1));

        coordinator.runForTenant(kitId);
        MvcResult afterLateRes = suite.mockMvc()
                .perform(merchantGet(
                        kitOwner,
                        kitId,
                        "/api/v1/merchant/analytics?startDate=2026-12-16&endDate=2026-12-17&timezone=UTC"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.freshness.upToDate").value(true))
                .andExpect(jsonPath("$.dailyTrend.length()").value(2))
                .andReturn();
        JsonNode afterLateJson = jsonMapper.readTree(afterLateRes.getResponse().getContentAsString());
        assertSummaryReconcilesExactlyWithDailyTrend(afterLateJson);
        assertThat(afterLateJson.at("/summary/refundCount").asInt()).isEqualTo(2);
        assertThat(afterLateJson.at("/summary/netSalesPaise").asLong()).isEqualTo(50_847L - 25_424L);
    }

    @Test
    void enforcesRbacMfaLifecycleValidationCrossTenantIdorAndPoolCleanup() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("anl.rbac@commerceos.test");
        UUID kitId = s.kitroom().tenantId();
        UUID loomId = s.loomcraft().tenantId();
        MerchantSessionFixture kitOwner = s.kitroomOwner();
        MerchantSessionFixture loomOwner = s.loomcraftOwner();

        Instant t10 = Instant.parse("2026-12-16T10:00:00Z");
        seedKitroomAndLoomcraftFixtures(kitId, loomId, t10, t10.plusSeconds(32400));
        coordinator.runForTenant(kitId);
        coordinator.runForTenant(loomId);

        MerchantSessionFixture finance =
                createStaffSession(kitOwner, kitId, "fin.anl@commerceos.test", SystemRole.FINANCE, List.of(), true);
        MerchantSessionFixture unEnrolledFinance =
                createStaffSession(kitOwner, kitId, "nomfa.anl@commerceos.test", SystemRole.FINANCE, List.of(), false);
        MerchantSessionFixture finMgr = createStaffSession(
                kitOwner, kitId, "finmgr.anl@commerceos.test", SystemRole.MANAGER, List.of("FINANCE_EXPORT"), true);
        MerchantSessionFixture plainMgr =
                createStaffSession(kitOwner, kitId, "mgr.anl@commerceos.test", SystemRole.MANAGER, List.of(), true);
        MerchantSessionFixture catalog =
                createStaffSession(kitOwner, kitId, "cat.anl@commerceos.test", SystemRole.CATALOG, List.of(), false);
        MerchantSessionFixture fulfilment =
                createStaffSession(kitOwner, kitId, "ful.anl@commerceos.test", SystemRole.FULFILMENT, List.of(), false);

        verifyNonMerchantAndForbiddenRoles(
                s, kitId, loomId, loomOwner, unEnrolledFinance, plainMgr, catalog, fulfilment);

        // Authorized OWNER, FINANCE (with enrolled MFA), and MANAGER+FINANCE_EXPORT succeed cleanly.
        for (MerchantSessionFixture allowed : List.of(kitOwner, finance, finMgr)) {
            suite.mockMvc()
                    .perform(merchantGet(
                            allowed,
                            kitId,
                            "/api/v1/merchant/analytics?startDate=2026-12-16&endDate=2026-12-17&metric=NET_SALES"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.tenantId").value(kitId.toString()))
                    .andExpect(jsonPath("$.metricFocus").value("NET_SALES"));
        }

        // Client query override ?tenantId=<loomId> cannot leak Loomcraft metrics into Kitroom response.
        suite.mockMvc()
                .perform(merchantGet(
                        kitOwner,
                        kitId,
                        "/api/v1/merchant/analytics?startDate=2026-12-16&endDate=2026-12-17&tenantId=" + loomId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(kitId.toString()))
                .andExpect(jsonPath("$.summary.eligibleOrderCount").value(2));

        verifyQueryValidationErrors(kitOwner, kitId);
        verifyLifecycleRevocationAndPoolCleanup(kitOwner, finance, kitId);
    }

    private void verifyNonMerchantAndForbiddenRoles(
            DualTenantScenario s,
            UUID kitId,
            UUID loomId,
            MerchantSessionFixture loomOwner,
            MerchantSessionFixture unEnrolledFinance,
            MerchantSessionFixture plainMgr,
            MerchantSessionFixture catalog,
            MerchantSessionFixture fulfilment)
            throws Exception {
        String path = "/api/v1/merchant/analytics?startDate=2026-12-16&endDate=2026-12-17";
        suite.mockMvc()
                .perform(get(path)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString()))
                .andExpect(status().isUnauthorized());

        PlatformSessionFixture platformAdmin = s.platformRequester();
        suite.mockMvc()
                .perform(get(path)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(platformAdmin.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        ShopperSessionFixture shopper =
                suite.registerAndVerifyShopper(s.kitroom(), "shop.anl@commerceos.test", STAFF_PW, "Analytics Shopper");
        suite.mockMvc()
                .perform(get(path)
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", kitId.toString())
                        .cookie(shopper.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // FINANCE lacking MFA enrollment blocked fail-closed (MFA_ENROLL_REQUIRED).
        suite.mockMvc()
                .perform(merchantGet(unEnrolledFinance, kitId, path))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_ENROLL_REQUIRED"));

        // Roles lacking FINANCE_EXPORT and cross-tenant owner rejected cleanly.
        for (MerchantSessionFixture denied : List.of(plainMgr, catalog, fulfilment)) {
            suite.mockMvc().perform(merchantGet(denied, kitId, path)).andExpect(status().isForbidden());
        }
        suite.mockMvc().perform(merchantGet(loomOwner, kitId, path)).andExpect(status().isForbidden());
        assertThat(loomId).isNotEqualTo(kitId);
    }

    private void verifyQueryValidationErrors(MerchantSessionFixture owner, UUID kitId) throws Exception {
        suite.mockMvc()
                .perform(merchantGet(owner, kitId, "/api/v1/merchant/analytics?startDate=not-a-date"))
                .andExpect(status().isBadRequest());
        suite.mockMvc()
                .perform(
                        merchantGet(owner, kitId, "/api/v1/merchant/analytics?startDate=2026-12-20&endDate=2026-12-16"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        suite.mockMvc()
                .perform(
                        merchantGet(owner, kitId, "/api/v1/merchant/analytics?startDate=2026-01-01&endDate=2026-06-01"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        suite.mockMvc()
                .perform(merchantGet(owner, kitId, "/api/v1/merchant/analytics?timezone=America/New_York"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        suite.mockMvc()
                .perform(merchantGet(owner, kitId, "/api/v1/merchant/analytics?currency=USD"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        suite.mockMvc()
                .perform(merchantGet(owner, kitId, "/api/v1/merchant/analytics?metric=BOGUS_KPI"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    private void verifyLifecycleRevocationAndPoolCleanup(
            MerchantSessionFixture kitOwner, MerchantSessionFixture finance, UUID kitId) throws Exception {
        String path = "/api/v1/merchant/analytics?startDate=2026-12-16&endDate=2026-12-17";

        // RESTRICTED tenant retains analytics read continuity for authorized roles.
        updateTenantStatus(kitId, "RESTRICTED");
        suite.mockMvc().perform(merchantGet(finance, kitId, path)).andExpect(status().isOk());

        // Revoked membership blocks immediately even with valid session cookie.
        UUID finUserId = finance.userId();
        suite.executeInTrustedTenantTx(kitId, () -> {
            jdbcClient
                    .sql(
                            "UPDATE public.memberships SET status = 'REVOKED', revoked_at = now(), updated_at = now() WHERE tenant_id = :tid AND merchant_user_id = :uid")
                    .param("tid", kitId)
                    .param("uid", finUserId)
                    .update();
            return null;
        });
        suite.mockMvc()
                .perform(merchantGet(finance, kitId, path))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEMBERSHIP_REQUIRED"));

        // SUSPENDED and ARCHIVED workspaces reject analytics requests cleanly.
        updateTenantStatus(kitId, "SUSPENDED");
        suite.mockMvc()
                .perform(merchantGet(kitOwner, kitId, path))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_SUSPENDED"));
        updateTenantStatus(kitId, "ARCHIVED");
        suite.mockMvc().perform(merchantGet(kitOwner, kitId, path)).andExpect(status().isForbidden());

        // Pooled runtime DB connection retains zero leftover app.tenant_id binding after MockMvc requests.
        try (Connection rt = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW);
                PreparedStatement ps = rt.prepareStatement("SELECT current_setting('app.tenant_id', true)");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            assertThat(rs.getString(1)).isNullOrEmpty();
        }
    }

    private void updateTenantStatus(UUID tenantId, String status) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.tenants SET status = :st, updated_at = now() WHERE id = :tid")
                    .param("st", status)
                    .param("tid", tenantId)
                    .update();
            return null;
        });
    }

    private static void assertSummaryReconcilesExactlyWithDailyTrend(JsonNode root) {
        JsonNode summary = root.path("summary");
        JsonNode trend = root.path("dailyTrend");
        long netSum = 0L;
        long taxableSum = 0L;
        long grossSum = 0L;
        long refundSum = 0L;
        int orderCountSum = 0;
        for (JsonNode day : trend) {
            netSum += day.path("netSalesPaise").asLong();
            taxableSum += day.path("merchandiseTaxablePaise").asLong();
            grossSum += day.path("grossSalesPaise").asLong();
            refundSum += day.path("recognizedProductRefundPaise").asLong();
            orderCountSum += day.path("eligibleOrderCount").asInt();
            assertThat(day.path("netSalesPaise").asLong())
                    .isEqualTo(day.path("merchandiseTaxablePaise").asLong()
                            - day.path("recognizedProductRefundPaise").asLong()
                            - day.path("cancelledUnrefundedProductPaise").asLong());
        }
        assertThat(summary.path("netSalesPaise").asLong()).isEqualTo(netSum);
        assertThat(summary.path("merchandiseTaxablePaise").asLong()).isEqualTo(taxableSum);
        assertThat(summary.path("grossSalesPaise").asLong()).isEqualTo(grossSum);
        assertThat(summary.path("recognizedProductRefundPaise").asLong()).isEqualTo(refundSum);
        assertThat(summary.path("eligibleOrderCount").asInt()).isEqualTo(orderCountSum);
    }

    private static void assertZeroPii(String body) {
        assertThat(body).doesNotContain(SECRET_CUSTOMER_NAME);
        assertThat(body).doesNotContain(SECRET_CUSTOMER_EMAIL);
        assertThat(body).doesNotContain("9999988888");
        assertThat(body).doesNotContain("560001");
        assertThat(body).doesNotContain("Secret Street");
    }

    private MerchantSessionFixture createStaffSession(
            MerchantSessionFixture owner,
            UUID tenantId,
            String email,
            SystemRole role,
            List<String> extraPermissions,
            boolean enrollMfa)
            throws Exception {
        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture staff = suite.registerAndVerifyMerchant(email, STAFF_PW, role.name() + " Staff");
        if (enrollMfa) {
            staff = suite.enrollMfa(staff);
        }
        suite.inviteAndAccept(owner, tenantId, email, role, extraPermissions, staff);
        if (enrollMfa) {
            staff = suite.stepUpMerchant(staff);
        }
        return staff;
    }

    private MockHttpServletRequestBuilder merchantGet(MerchantSessionFixture actor, UUID tenantId, String path) {
        return get(path)
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString())
                .cookie(actor.sessionCookie());
    }

    private SeededHandles seedKitroomAndLoomcraftFixtures(UUID kitId, UUID loomId, Instant t10, Instant t19)
            throws Exception {
        UUID orderA = UUID.randomUUID();
        UUID orderB = UUID.randomUUID();
        UUID pendingOrder = UUID.randomUUID();
        UUID testOrder = UUID.randomUUID();
        UUID repOrder = UUID.randomUUID();
        UUID loomOrder = UUID.randomUUID();

        UUID txA;
        UUID txB;
        UUID refundB;
        UUID loomTx;
        try (Connection mig =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            mig.setAutoCommit(false);
            bindTenant(mig, kitId);
            UUID pKit = insertProduct(
                    mig, kitId, "kit-p-" + UUID.randomUUID().toString().substring(0, 6));
            UUID vKit = insertVariant(
                    mig, kitId, pKit, "SKUK-" + UUID.randomUUID().toString().substring(0, 6));
            UUID cKit = insertConn(mig, kitId, "pconn_k_" + kitId.toString().substring(0, 8));

            insertOrder(
                    mig,
                    kitId,
                    orderA,
                    "ORD-2026-73001",
                    "CONFIRMED",
                    false,
                    100_000L,
                    10_000L,
                    76_271L,
                    13_729L,
                    90_000L,
                    t10,
                    null,
                    null);
            insertOrderItem(mig, kitId, orderA, pKit, vKit, 1, 90_000L, 76_271L, 13_729L, t10);
            txA = insertCapture(
                    mig, kitId, orderA, cKit, "pconn_k_" + kitId.toString().substring(0, 8), 90_000L, t10);

            insertOrder(
                    mig,
                    kitId,
                    orderB,
                    "ORD-2026-73002",
                    "CONFIRMED",
                    false,
                    60_000L,
                    0L,
                    50_847L,
                    9_153L,
                    60_000L,
                    t19,
                    null,
                    null);
            UUID itemB = insertOrderItem(mig, kitId, orderB, pKit, vKit, 2, 30_000L, 50_847L, 9_153L, t19);
            txB = insertCapture(
                    mig, kitId, orderB, cKit, "pconn_k_" + kitId.toString().substring(0, 8), 60_000L, t19);
            refundB = insertGatewayRefund(mig, kitId, orderB, txB, itemB, 30_000L, 1, t19);

            insertOrder(
                    mig,
                    kitId,
                    pendingOrder,
                    "ORD-2026-73003",
                    "PENDING_PAYMENT",
                    false,
                    40_000L,
                    0L,
                    33_898L,
                    6_102L,
                    40_000L,
                    t10,
                    null,
                    null);
            insertOrderItem(mig, kitId, pendingOrder, pKit, vKit, 1, 40_000L, 33_898L, 6_102L, t10);

            insertOrder(
                    mig,
                    kitId,
                    testOrder,
                    "ORD-2026-73004",
                    "CONFIRMED",
                    true,
                    50_000L,
                    0L,
                    42_373L,
                    7_627L,
                    50_000L,
                    t10,
                    null,
                    null);
            insertOrderItem(mig, kitId, testOrder, pKit, vKit, 1, 50_000L, 42_373L, 7_627L, t10);

            insertOrder(
                    mig,
                    kitId,
                    repOrder,
                    "ORD-2026-73005",
                    "CONFIRMED",
                    false,
                    30_000L,
                    0L,
                    25_424L,
                    4_576L,
                    30_000L,
                    t10,
                    UUID.randomUUID(),
                    orderB);
            insertOrderItem(mig, kitId, repOrder, pKit, vKit, 1, 30_000L, 25_424L, 4_576L, t10);

            loomTx = seedLoomcraftFixture(mig, loomId, loomOrder, t10);
            mig.commit();
        }

        ingestDualTenantClaims(
                kitId,
                loomId,
                List.of(orderA, orderB, pendingOrder, testOrder, repOrder),
                txA,
                txB,
                refundB,
                orderB,
                loomOrder,
                loomTx,
                t10,
                t19);
        return new SeededHandles(orderA, txA);
    }

    private UUID seedLoomcraftFixture(Connection mig, UUID loomId, UUID loomOrder, Instant t10) throws SQLException {
        bindTenant(mig, loomId);
        UUID pLoom = insertProduct(
                mig, loomId, "loom-p-" + UUID.randomUUID().toString().substring(0, 6));
        UUID vLoom = insertVariant(
                mig, loomId, pLoom, "SKUL-" + UUID.randomUUID().toString().substring(0, 6));
        UUID cLoom = insertConn(mig, loomId, "pconn_l_" + loomId.toString().substring(0, 8));
        insertOrder(
                mig,
                loomId,
                loomOrder,
                "ORD-2026-83001",
                "CONFIRMED",
                false,
                99_000L,
                0L,
                83_898L,
                15_102L,
                99_000L,
                t10,
                null,
                null);
        insertOrderItem(mig, loomId, loomOrder, pLoom, vLoom, 1, 99_000L, 83_898L, 15_102L, t10);
        return insertCapture(
                mig, loomId, loomOrder, cLoom, "pconn_l_" + loomId.toString().substring(0, 8), 99_000L, t10);
    }

    private void ingestDualTenantClaims(
            UUID kitId,
            UUID loomId,
            List<UUID> kitOrderIds,
            UUID txA,
            UUID txB,
            UUID refundB,
            UUID orderB,
            UUID loomOrder,
            UUID loomTx,
            Instant t10,
            Instant t19) {
        for (UUID oid : kitOrderIds) {
            ingestionService.ingestOutboxClaim(
                    claim(kitId, "orders.confirmed.v1", "{\"orderId\":\"" + oid + "\"}", t10));
        }
        ingestionService.ingestOutboxClaim(
                claim(kitId, "payments.captured.v1", "{\"paymentTransactionId\":\"" + txA + "\"}", t10));
        ingestionService.ingestOutboxClaim(
                claim(kitId, "payments.captured.v1", "{\"paymentTransactionId\":\"" + txB + "\"}", t19));
        ingestionService.ingestOutboxClaim(
                claim(kitId, "payments.refund_succeeded.v1", "{\"refundId\":\"" + refundB + "\"}", t19));
        ingestionService.ingestOutboxClaim(claim(
                kitId,
                "orders.credit_note_issued.v1",
                "{\"orderId\":\"" + orderB + "\",\"creditNoteId\":\"" + UUID.randomUUID() + "\"}",
                t19));
        ingestionService.ingestOutboxClaim(
                claim(loomId, "orders.confirmed.v1", "{\"orderId\":\"" + loomOrder + "\"}", t10));
        ingestionService.ingestOutboxClaim(
                claim(loomId, "payments.captured.v1", "{\"paymentTransactionId\":\"" + loomTx + "\"}", t10));
    }

    private UUID seedLateGatewayRefund(UUID tid, UUID oid, UUID txId, long amount, int qty, Instant at)
            throws Exception {
        try (Connection mig =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.MIGRATION_USER, MIGRATION_PW)) {
            mig.setAutoCommit(false);
            bindTenant(mig, tid);
            UUID itemId;
            try (PreparedStatement ps = mig.prepareStatement("SELECT id FROM public.order_items WHERE order_id = ?")) {
                ps.setObject(1, oid);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    itemId = rs.getObject(1, UUID.class);
                }
            }
            UUID refundId = insertGatewayRefund(mig, tid, oid, txId, itemId, amount, qty, at);
            mig.commit();
            return refundId;
        }
    }

    private static OutboxClaim claim(UUID tid, String type, String payload, Instant ts) {
        UUID outboxId = UUID.randomUUID();
        return new OutboxClaim(
                outboxId,
                OutboxScope.TENANT,
                tid,
                UUID.randomUUID(),
                "Analytics",
                outboxId.toString(),
                1L,
                type,
                1,
                payload,
                0,
                5,
                UUID.randomUUID(),
                ts.plusSeconds(30),
                "ALL");
    }

    private static void bindTenant(Connection c, UUID tid) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
            ps.setString(1, tid.toString());
            ps.execute();
        }
    }

    private static UUID insertProduct(Connection c, UUID tid, String slug) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.products (
                    id, tenant_id, title, slug, status, cod_allowed, published_at, version, created_at, updated_at
                ) VALUES (?, ?, 'Analytics Prod', ?, 'PUBLISHED', true, now(), 1, now(), now())
                """)) {
            ps.setObject(1, id);
            ps.setObject(2, tid);
            ps.setString(3, slug);
            ps.executeUpdate();
        }
        return id;
    }

    private static UUID insertVariant(Connection c, UUID tid, UUID pid, String sku) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.product_variants (
                    id, tenant_id, product_id, sku, option_signature, price_paise,
                    currency, active, weight_g, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'DEFAULT', 50000, 'INR', true, 200, 1, now(), now())
                """)) {
            ps.setObject(1, id);
            ps.setObject(2, tid);
            ps.setObject(3, pid);
            ps.setString(4, sku.toUpperCase(Locale.ROOT));
            ps.executeUpdate();
        }
        return id;
    }

    private static UUID insertConn(Connection c, UUID tid, String ref) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.payment_connections (
                    id, tenant_id, connection_ref, provider, mode, external_account_id,
                    key_id_masked, encrypted_credentials, encryption_key_id, credential_version,
                    status, validation_status, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, 'RAZORPAY', 'TEST', 'acc_7e3', 'rzp_test_****',
                    'env:v1:kek-v1:cipher', 'kek-v1', 1, 'ACTIVE', 'VERIFIED', 1, now(), now()
                )
                """)) {
            ps.setObject(1, id);
            ps.setObject(2, tid);
            ps.setString(3, ref);
            ps.executeUpdate();
        }
        return id;
    }

    private static void insertOrder(
            Connection c,
            UUID tid,
            UUID oid,
            String num,
            String status,
            boolean test,
            long sub,
            long disc,
            long taxable,
            long tax,
            long grand,
            Instant at,
            UUID exchangeId,
            UUID parentOrderId)
            throws SQLException {
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        String contact = "{\"recipientName\":\""
                + SECRET_CUSTOMER_NAME
                + "\",\"email\":\""
                + SECRET_CUSTOMER_EMAIL
                + "\",\"phone\":\"9999988888\"}";
        String address = "{\"line1\":\"Secret Street 12\",\"postalCode\":\"560001\",\"stateCode\":\"KA\"}";
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.orders (
                    id, tenant_id, display_number, parent_order_id, exchange_id, payment_method, is_test,
                    contact_snapshot, address_snapshot, policy_snapshot, currency,
                    subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise,
                    taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise,
                    status, confirmed_at, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, ?, 'PREPAID', ?, cast(? as jsonb), cast(? as jsonb), '{"ok":true}'::jsonb, 'INR',
                    ?, ?, 0, 0, 0, ?, 0, 0, 0, ?, ?, ?, ?, ?, 1, ?, ?
                )
                """)) {
            ps.setObject(1, oid);
            ps.setObject(2, tid);
            ps.setString(3, num);
            ps.setObject(4, parentOrderId);
            ps.setObject(5, exchangeId);
            ps.setBoolean(6, test);
            ps.setString(7, contact);
            ps.setString(8, address);
            ps.setLong(9, sub);
            ps.setLong(10, disc);
            ps.setLong(11, taxable);
            ps.setLong(12, tax);
            ps.setLong(13, tax);
            ps.setLong(14, grand);
            ps.setString(15, status);
            ps.setObject(16, "PENDING_PAYMENT".equals(status) ? null : ts);
            ps.setObject(17, ts);
            ps.setObject(18, ts);
            ps.executeUpdate();
        }
    }

    private static UUID insertOrderItem(
            Connection c,
            UUID tid,
            UUID oid,
            UUID pid,
            UUID vid,
            int qty,
            long unitPrice,
            long taxable,
            long tax,
            Instant at)
            throws SQLException {
        UUID itemId = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.order_items (
                    id, tenant_id, order_id, product_id, variant_id, cart_line_id, product_slug_snapshot,
                    sku_snapshot, title_snapshot, option_signature_snapshot, options_snapshot, tax_class,
                    gst_rate_bps, cod_allowed_snapshot, ordered_qty, unit_price_paise, addon_unit_total_paise,
                    configured_unit_price_paise, addon_total_paise, line_subtotal_paise, discount_paise,
                    taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise, shipping_paise,
                    line_total_paise, has_addons, created_at
                ) VALUES (
                    ?, ?, ?, ?, ?, ?, 'analytics-prod', 'SKU-7E3', 'Analytics Prod', 'default', '{}'::jsonb,
                    'STANDARD_GOODS', 1800, true, ?, ?, 0, ?, 0, ?, 0, ?, 0, 0, 0, ?, 0, ?, false, ?
                )
                """)) {
            ps.setObject(1, itemId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, pid);
            ps.setObject(5, vid);
            ps.setString(6, "line-" + oid.toString().substring(0, 8));
            ps.setInt(7, qty);
            ps.setLong(8, unitPrice);
            ps.setLong(9, unitPrice);
            ps.setLong(10, unitPrice * qty);
            ps.setLong(11, taxable);
            ps.setLong(12, tax);
            ps.setLong(13, taxable + tax);
            ps.setObject(14, ts);
            ps.executeUpdate();
        }
        return itemId;
    }

    private static UUID insertCapture(
            Connection c, UUID tid, UUID oid, UUID connId, String connRef, long amount, Instant at)
            throws SQLException {
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        UUID attemptId = UUID.randomUUID();
        UUID txId = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.payment_attempts (
                    id, tenant_id, order_id, connection_id, connection_ref, credential_version,
                    provider, mode, expected_external_account_id, attempt_number,
                    local_operation_key, request_hash, state, outcome_uncertainty,
                    expected_amount_paise, currency, expires_at, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, ?, 1, 'RAZORPAY', 'TEST', 'acc_7e3', 1, ?, repeat('a', 64),
                    'CAPTURED', 'NONE', ?, 'INR', ?, 1, ?, ?
                )
                """)) {
            ps.setObject(1, attemptId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, connId);
            ps.setString(5, connRef);
            ps.setString(6, "op_" + attemptId.toString().substring(0, 12));
            ps.setLong(7, amount);
            ps.setObject(8, ts.plusMinutes(15));
            ps.setObject(9, ts);
            ps.setObject(10, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.payment_transactions (
                    id, tenant_id, order_id, attempt_id, connection_id, expected_external_account_id,
                    mode, provider, provider_order_id, provider_payment_id, type, amount_paise,
                    currency, provider_state, signature_verified, authoritative_source,
                    commercial_status, occurred_at, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, ?, 'acc_7e3', 'TEST', 'RAZORPAY', ?, ?, 'CAPTURE', ?, 'INR',
                    'captured', true, 'WEBHOOK', 'CONFIRMED_ORDER', ?, 1, ?, ?
                )
                """)) {
            ps.setObject(1, txId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, attemptId);
            ps.setObject(5, connId);
            ps.setString(6, "order_" + oid.toString().substring(0, 8));
            ps.setString(7, "pay_" + txId.toString().substring(0, 8));
            ps.setLong(8, amount);
            ps.setObject(9, ts);
            ps.setObject(10, ts);
            ps.setObject(11, ts);
            ps.executeUpdate();
        }
        return txId;
    }

    private static UUID insertGatewayRefund(
            Connection c, UUID tid, UUID oid, UUID txId, UUID itemId, long amount, int qty, Instant at)
            throws SQLException {
        UUID refundId = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.refunds (
                    id, tenant_id, order_id, payment_transaction_id, refund_channel, refund_source_type,
                    operation_key, provider_refund_id, amount_paise, currency, status, execution_stage,
                    outcome_uncertainty, reason_code, reason, initiated_by, attempts, max_attempts,
                    resolved_at, version, created_at, updated_at
                ) VALUES (
                    ?, ?, ?, ?, 'GATEWAY', 'RETURN_OBLIGATION', ?, ?, ?, 'INR', 'SUCCEEDED',
                    'COMPLETED', 'NONE', 'RETURN', 'Analytics test', 'merchant:1', 1, 8, ?, 1, ?, ?
                )
                """)) {
            ps.setObject(1, refundId);
            ps.setObject(2, tid);
            ps.setObject(3, oid);
            ps.setObject(4, txId);
            ps.setString(5, "op_" + refundId);
            ps.setString(6, "rfnd_" + refundId.toString().substring(0, 12));
            ps.setLong(7, amount);
            ps.setObject(8, ts);
            ps.setObject(9, ts);
            ps.setObject(10, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO public.refund_items (
                    id, tenant_id, refund_id, order_id, order_item_id, component_type,
                    quantity, amount_paise, created_at
                ) VALUES (?, ?, ?, ?, ?, 'ITEM', ?, ?, ?)
                """)) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, tid);
            ps.setObject(3, refundId);
            ps.setObject(4, oid);
            ps.setObject(5, itemId);
            ps.setInt(6, qty);
            ps.setLong(7, amount);
            ps.setObject(8, ts);
            ps.executeUpdate();
        }
        return refundId;
    }

    private record SeededHandles(UUID orderAId, UUID txAId) {}
}
