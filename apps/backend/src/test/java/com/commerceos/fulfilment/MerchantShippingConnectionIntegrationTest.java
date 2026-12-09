package com.commerceos.fulfilment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.CommerceOsApplication;
import com.commerceos.fulfilment.application.ShippingCapabilities;
import com.commerceos.fulfilment.application.ShippingProviderPort;
import com.commerceos.fulfilment.application.ShippingProviderPort.ValidationOutcome;
import com.commerceos.fulfilment.domain.ShippingCredentialsPayload;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.internal.persistence.ShippingConnectionJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingConnectionJdbcRepository.ConnectionRoutingLookup;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.MerchantSessionFixture;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.SystemRole;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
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
 * Full-stack PostgreSQL + Redis Testcontainers integration tests for Phase 7B.1 merchant shipping
 * connection lifecycle, envelope encryption, webhook secret rotation grace window, step-up MFA,
 * RBAC, ETag preconditions, cross-tenant anti-IDOR, tenant status enforcement, and
 * {@code rls_lookup_owner} pre-tenant connection lookup.
 */
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    MerchantShippingConnectionIntegrationTest.StubShippingConfig.class
})
@Testcontainers(disabledWithoutDocker = true)
class MerchantShippingConnectionIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBoot7B1_4mK9x";
    private static final String MIGRATION_PW = "TestMig7B1_7qL2v";
    private static final String RUNTIME_PW = "TestApp7B1_9tR5w";
    private static final AtomicReference<ValidationOutcome> NEXT_VALIDATION_OUTCOME =
            new AtomicReference<>(new ValidationOutcome(true, null, "OK"));
    private static final AtomicReference<Runnable> DURING_VALIDATION_HOOK = new AtomicReference<>(() -> {});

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
        registry.add("commerceos.shipping.master-encryption-key", IsolationTestSupport::randomSecretBase64);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubShippingConfig {

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        ShippingProviderPort stubShiprocketPort() {
            return new ShippingProviderPort() {
                @Override
                public ShippingProvider provider() {
                    return ShippingProvider.SHIPROCKET;
                }

                @Override
                public ShippingCapabilities capabilities() {
                    return ShippingCapabilities.fullShiprocket();
                }

                @Override
                public ValidationOutcome validateCredentials(
                        UUID tenantId,
                        UUID connectionId,
                        long credentialVersion,
                        ShippingMode mode,
                        ShippingCredentialsPayload creds) {
                    DURING_VALIDATION_HOOK.get().run();
                    return NEXT_VALIDATION_OUTCOME.get();
                }

                @Override
                public ExternalShipmentResult createExternalShipment(
                        ShippingConnectionContext conn, CreateExternalShipmentRequest request) {
                    throw new UnsupportedOperationException("7B.2 only");
                }

                @Override
                public ExternalOrderLookupOutcome findExternalOrderByChannelOrderId(
                        ShippingConnectionContext conn, String channelOrderId) {
                    throw new UnsupportedOperationException("7B.2 only");
                }

                @Override
                public List<CourierOption> checkServiceability(
                        ShippingConnectionContext conn, ServiceabilityQuery query) {
                    throw new UnsupportedOperationException("7B.2 only");
                }

                @Override
                public AwbAssignmentResult assignAwb(ShippingConnectionContext conn, AssignAwbRequest request) {
                    throw new UnsupportedOperationException("7B.2 only");
                }

                @Override
                public PickupScheduleResult schedulePickup(
                        ShippingConnectionContext conn, SchedulePickupRequest request) {
                    throw new UnsupportedOperationException("7B.2 only");
                }

                @Override
                public TrackingSnapshotResult fetchTracking(
                        ShippingConnectionContext conn, TrackingLookupRequest request) {
                    throw new UnsupportedOperationException("7B.2/7B.3 only");
                }

                @Override
                public CancellationResult cancelExternalShipment(
                        ShippingConnectionContext conn, CancelExternalShipmentRequest request) {
                    throw new UnsupportedOperationException("7B.4 only");
                }
            };
        }
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private IsolationTestSupport.MutableIsolationClock clock;

    @Autowired
    private ShippingConnectionJdbcRepository connectionRepository;

    @Autowired
    private ShippingEnvelopeCryptoService cryptoService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    private final JsonMapper json = new JsonMapper();

    @BeforeEach
    void resetState() throws Exception {
        NEXT_VALIDATION_OUTCOME.set(new ValidationOutcome(true, null, "OK"));
        DURING_VALIDATION_HOOK.set(() -> {});
        suite.resetTransientHarnessState();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void lifecycleEncryptionRotationValidationDisableAndPreTenantLookup() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("ship.shopper1@kitroom.in");
        UUID tenantA = s.kitroom().tenantId();
        UUID tenantB = s.loomcraft().tenantId();
        MerchantSessionFixture ownerA = suite.stepUpMerchant(s.kitroomOwner());
        MerchantSessionFixture ownerB = suite.stepUpMerchant(s.loomcraftOwner());

        String passV1 = "synthetic-sr-pass-" + UUID.randomUUID();
        String webhookV1 = "synthetic-sr-wh-" + UUID.randomUUID();
        MvcResult createRes = suite.mockMvc()
                .perform(merchantPut(
                        "/api/v1/merchant/integrations/shipping",
                        ownerA,
                        tenantA,
                        null,
                        payload(
                                "TEST",
                                "sr_acct_kit_01",
                                "Bengaluru Main",
                                "Shipping.Ops@Kitroom.in",
                                passV1,
                                webhookV1)))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.emailMasked").value("sh****@kitroom.in"))
                .andExpect(jsonPath("$.pickupLocationName").value("Bengaluru Main"))
                .andExpect(jsonPath("$.webhookSecretConfigured").value(true))
                .andExpect(jsonPath("$.credentialVersion").value(1))
                .andExpect(jsonPath("$.validationStatus").value("UNVERIFIED"))
                .andReturn();

        String createBody = createRes.getResponse().getContentAsString();
        assertThat(createBody)
                .doesNotContain(passV1)
                .doesNotContain(webhookV1)
                .doesNotContain("Shipping.Ops@Kitroom.in");
        JsonNode created = json.readTree(createBody);
        UUID connId = UUID.fromString(created.get("id").asString());
        String connRef = created.get("connectionRef").asString();
        assertThat(connRef).startsWith("sconn_");

        ConnectionRoutingLookup routing =
                connectionRepository.resolveRoutingByConnectionRef(connRef).orElseThrow();
        assertThat(routing.tenantId()).isEqualTo(tenantA);
        assertThat(routing.connectionId()).isEqualTo(connId);
        assertThat(routing.provider()).isEqualTo(ShippingProvider.SHIPROCKET);
        assertThat(routing.mode()).isEqualTo(ShippingMode.TEST);

        suite.mockMvc()
                .perform(merchantPut(
                        "/api/v1/merchant/integrations/shipping",
                        ownerA,
                        tenantA,
                        null,
                        payload(
                                "LIVE",
                                "sr_acct_kit_live",
                                "Bengaluru Live",
                                "live.ops@kitroom.in",
                                "synthetic-live-pass-" + UUID.randomUUID(),
                                "synthetic-live-wh-" + UUID.randomUUID())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("LIVE"));

        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/integrations/shipping", ownerA, tenantA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connections.length()").value(2));

        String webhookV2 = "synthetic-sr-wh2-" + UUID.randomUUID();
        verifyRotationWithPrecondition(ownerA, tenantA, connId, passV1, webhookV1, webhookV2);
        verifyHealthCheckAndDisable(ownerA, tenantA, ownerB, tenantB, connId);
    }

    private void verifyRotationWithPrecondition(
            MerchantSessionFixture ownerA, UUID tenantA, UUID connId, String passV1, String webhookV1, String webhookV2)
            throws Exception {
        suite.mockMvc()
                .perform(merchantPut(
                        "/api/v1/merchant/integrations/shipping",
                        ownerA,
                        tenantA,
                        "\"99\"",
                        payload(
                                "TEST",
                                "sr_acct_kit_01",
                                "Bengaluru Main",
                                "Shipping.Ops@Kitroom.in",
                                "synthetic-sr-pass-2-" + UUID.randomUUID(),
                                "synthetic-sr-wh-2-" + UUID.randomUUID())))
                .andExpect(status().isPreconditionFailed());

        suite.mockMvc()
                .perform(merchantPut(
                        "/api/v1/merchant/integrations/shipping",
                        ownerA,
                        tenantA,
                        "\"1\"",
                        payload(
                                "TEST",
                                "sr_acct_kit_01",
                                "Bengaluru Warehouse 2",
                                "Shipping.Ops@Kitroom.in",
                                "synthetic-sr-pass-v2-" + UUID.randomUUID(),
                                webhookV2)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.credentialVersion").value(2));

        long leakCount = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantA, () -> {
            var rotatedConn = connectionRepository.findById(tenantA, connId).orElseThrow();
            assertThat(rotatedConn.webhookSecretVersion()).isEqualTo(2L);
            assertThat(rotatedConn.previousWebhookSecretVersion()).isEqualTo(1L);
            assertThat(rotatedConn.previousWebhookSecretExpiresAt()).isAfter(rotatedConn.updatedAt());
            var bundle = cryptoService.decryptWebhookSecrets(
                    tenantA,
                    connId,
                    ShippingMode.TEST,
                    rotatedConn.encryptedWebhookSecret(),
                    rotatedConn.webhookSecretVersion(),
                    rotatedConn.previousEncryptedWebhookSecret(),
                    rotatedConn.previousWebhookSecretVersion());
            assertThat(bundle.active().secret()).isEqualTo(webhookV2);
            assertThat(bundle.previous().secret()).isEqualTo(webhookV1);
            return jdbcClient
                    .sql("""
                            SELECT count(*)
                            FROM public.audit_logs
                            WHERE tenant_id = :tid
                              AND (safe_diff::text LIKE :p1 OR safe_diff::text LIKE :p2 OR safe_diff::text LIKE :wh1)
                            """)
                    .param("tid", tenantA)
                    .param("p1", "%" + passV1 + "%")
                    .param("p2", "%Shipping.Ops@Kitroom.in%")
                    .param("wh1", "%" + webhookV2 + "%")
                    .query(Long.class)
                    .single();
        });
        assertThat(leakCount).isZero();
    }

    private void verifyHealthCheckAndDisable(
            MerchantSessionFixture ownerA, UUID tenantA, MerchantSessionFixture ownerB, UUID tenantB, UUID connId)
            throws Exception {
        NEXT_VALIDATION_OUTCOME.set(new ValidationOutcome(true, null, "OK"));
        suite.mockMvc()
                .perform(merchantPost("/api/v1/merchant/integrations/shipping/test?mode=TEST", ownerA, tenantA, null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.validationStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.version").value(3));

        NEXT_VALIDATION_OUTCOME.set(new ValidationOutcome(false, "AUTH_FAILED", "Invalid Shiprocket credentials"));
        suite.mockMvc()
                .perform(merchantPost("/api/v1/merchant/integrations/shipping/test?mode=TEST", ownerA, tenantA, null))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.validationStatus").value("INVALID"))
                .andExpect(jsonPath("$.version").value(4));

        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/integrations/shipping/" + connId, ownerB, tenantB))
                .andExpect(status().isNotFound());
        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/integrations/shipping/" + connId + "/disable", ownerB, tenantB, "\"4\""))
                .andExpect(status().isNotFound());

        suite.mockMvc()
                .perform(merchantPost(
                        "/api/v1/merchant/integrations/shipping/" + connId + "/disable", ownerA, tenantA, "\"4\""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISABLED"))
                .andExpect(jsonPath("$.version").value(5));
    }

    @Test
    void rbacStepUpAndTenantStatusBoundaries() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("ship.shopper2@kitroom.in");
        UUID tenantA = s.kitroom().tenantId();
        MerchantSessionFixture ownerA = s.kitroomOwner();
        suite.clearRedisRateLimitKeys();
        MerchantSessionFixture managerA =
                suite.enrollMfa(suite.registerAndVerifyMerchant("ship.rbac.mgr@kitroom.in", "StaffPass!2026A", "Mgr"));
        suite.inviteAndAccept(ownerA, tenantA, "ship.rbac.mgr@kitroom.in", SystemRole.MANAGER, List.of(), managerA);

        Map<String, Object> body = payload(
                "TEST",
                "sr_acct_rbac",
                "Primary",
                "ops@kitroom.in",
                "synthetic-rbac-pass-" + UUID.randomUUID(),
                "synthetic-rbac-wh-" + UUID.randomUUID());

        // Aged step-up MFA -> 403 MFA_STEP_UP_REQUIRED.
        clock.advance(Duration.ofMinutes(20));
        suite.mockMvc()
                .perform(merchantPut("/api/v1/merchant/integrations/shipping", ownerA, tenantA, null, body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        // Non-OWNER staff & shopper denied.
        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/integrations/shipping", managerA, tenantA))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(merchantGet("/api/v1/merchant/integrations/shipping", s.kitroomSupport(), tenantA))
                .andExpect(status().isForbidden());
        suite.mockMvc()
                .perform(get("/api/v1/merchant/integrations/shipping")
                        .cookie(s.kitroomShopper().sessionCookie())
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUDIENCE_MISMATCH"));

        // RESTRICTED tenant retains continuity for integration configuration; SUSPENDED rejects.
        ownerA = suite.stepUpMerchant(ownerA);
        setTenantStatus(tenantA, "RESTRICTED");
        suite.mockMvc()
                .perform(merchantPut("/api/v1/merchant/integrations/shipping", ownerA, tenantA, null, body))
                .andExpect(status().isOk());

        setTenantStatus(tenantA, "SUSPENDED");
        suite.mockMvc()
                .perform(merchantPost("/api/v1/merchant/integrations/shipping/test?mode=TEST", ownerA, tenantA, null))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANT_SUSPENDED"));
    }

    private void setTenantStatus(UUID tenantId, String status) {
        jdbcClient
                .sql("UPDATE public.tenants SET status = :st, updated_at = now() WHERE id = :tid")
                .param("st", status)
                .param("tid", tenantId)
                .update();
    }

    private static Map<String, Object> payload(
            String mode, String externalAccountId, String pickup, String email, String pass, String webhookSecret) {
        return Map.of(
                "provider", "SHIPROCKET",
                "mode", mode,
                "externalAccountId", externalAccountId,
                "pickupLocationName", pickup,
                "apiEmail", email,
                "apiPassword", pass,
                "webhookSecret", webhookSecret);
    }

    private MockHttpServletRequestBuilder merchantGet(String path, MerchantSessionFixture session, UUID tenantId) {
        return get(path)
                .cookie(session.sessionCookie())
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-Tenant-Id", tenantId.toString());
    }

    private MockHttpServletRequestBuilder merchantPut(
            String path, MerchantSessionFixture session, UUID tenantId, String ifMatch, Object body) throws Exception {
        MockHttpServletRequestBuilder req = put(path)
                .cookie(session.sessionCookie())
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", session.csrfToken())
                .header("X-Tenant-Id", tenantId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body));
        if (ifMatch != null) {
            req.header("If-Match", ifMatch);
        }
        return req;
    }

    private MockHttpServletRequestBuilder merchantPost(
            String path, MerchantSessionFixture session, UUID tenantId, String ifMatch) {
        MockHttpServletRequestBuilder req = post(path)
                .cookie(session.sessionCookie())
                .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                .header("X-CSRF-Token", session.csrfToken())
                .header("X-Tenant-Id", tenantId.toString());
        if (ifMatch != null) {
            req.header("If-Match", ifMatch);
        }
        return req;
    }
}
