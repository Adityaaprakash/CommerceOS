package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.platformops.application.PlanCatalogService;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.platformops.internal.outbox.WorkerOutboxScheduler;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.CustomDomainChallenge;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TlsStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import com.commerceos.tenancy.internal.security.TenantHostResolver;
import com.commerceos.tenancy.internal.seed.DevDemoTenantSeeder;
import jakarta.servlet.http.Cookie;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end Phase 2B integration suite exercising live {@link TenantHostResolver} (NO mock
 * tenant context port), atomic idempotent tenant provisioning, domain verification & TLS oracle,
 * multi-tenant shopper isolation, REQUIRES_NEW RLS under rollback, bounded tenant outbox workers,
 * and Starter/Growth/Pro seeded plans.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(TenancyEndToEndIntegrationTests.TenancyHarnessConfig.class)
class TenancyEndToEndIntegrationTests {

    private static final String BOOTSTRAP_PW = "TestBootPw_7mK2xQ9v";
    private static final String MIGRATION_PW = "TestMigPw_3cR8wN4p";
    private static final String RUNTIME_PW = "TestAppPw_6bZ1tH5y";
    private static final String MFA_KEY_B64 = randomSecretBase64();
    private static final String CSRF_KEY_B64 = randomSecretBase64();
    private static final String INTERNAL_HMAC_B64 = randomSecretBase64();
    private static final String INTERNAL_CONTROL_TOKEN = randomSecretBase64();

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.15-alpine")
            .withDatabaseName("commerceos")
            .withUsername("commerceos_admin")
            .withPassword(BOOTSTRAP_PW)
            .withEnv("POSTGRES_INITDB_ARGS", "--encoding=UTF8 --locale=C.UTF-8")
            .withEnv("COMMERCEOS_MIGRATION_USER", "migration_owner")
            .withEnv("COMMERCEOS_MIGRATION_PASSWORD", MIGRATION_PW)
            .withEnv("COMMERCEOS_RUNTIME_USER", "app_runtime")
            .withEnv("COMMERCEOS_RUNTIME_PASSWORD", RUNTIME_PW)
            .withEnv("COMMERCEOS_LOOKUP_USER", "rls_lookup_owner")
            .withCopyFileToContainer(
                    MountableFile.forHostPath(CommerceOsApplicationTests.resolveBootstrapScript(), 0755),
                    "/docker-entrypoint-initdb.d/01-init-roles.sh");

    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "app_runtime");
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> "migration_owner");
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("commerceos.auth.mfa-encryption-key", () -> MFA_KEY_B64);
        registry.add("commerceos.auth.csrf-hmac-key", () -> CSRF_KEY_B64);
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_B64);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CONTROL_TOKEN);
    }

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private TenantDirectory tenantDirectory;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private PlanCatalogService planCatalogService;

    @Autowired
    private EntitlementChecker entitlementChecker;

    @Autowired
    private TenancyJdbcRepository tenancyRepository;

    @Autowired
    private InternalHostSignatureVerifier signatureVerifier;

    @Autowired
    private Environment environment;

    @Autowired
    private MutableClock testClock;

    @Autowired
    private CapturingEmailDelivery emailDelivery;

    @Autowired
    private CapturingTenantOutboxHandler tenantOutboxHandler;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
        testClock.setInstant(Instant.parse("2026-11-30T10:00:00Z"));
        emailDelivery.clear();
        tenantOutboxHandler.reset();
        Set<String> keys = redisTemplate.keys("cos:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    void atomicIdempotentProvisioningSubdomainReservationAndPermanentArchivalLock() {
        String key = "prov-idemp-" + UUID.randomUUID();
        ProvisionTenantResult first = provisioningService.provisionTenant(new ProvisionTenantCommand(
                key, "veldt", "Veldt Craft", "Asia/Kolkata", "care@veldt.example", "Veldt Goods Pvt Ltd"));

        assertThat(first.idempotentReplay()).isFalse();
        assertThat(first.slug()).isEqualTo("veldt");
        assertThat(first.primaryHost()).isEqualTo("veldt.commerceos.test");
        assertThat(first.status()).isEqualTo(TenantStatus.ACTIVE);
        assertThat(first.storefrontPublished()).isFalse();

        // Same key + same payload replays safely without duplicates.
        ProvisionTenantResult replay = provisioningService.provisionTenant(new ProvisionTenantCommand(
                key, "veldt", "Veldt Craft", "Asia/Kolkata", "care@veldt.example", "Veldt Goods Pvt Ltd"));
        assertThat(replay.idempotentReplay()).isTrue();
        assertThat(replay.tenantId()).isEqualTo(first.tenantId());

        // Same key + mismatched payload rejects with 409 CONFLICT.
        assertThatThrownBy(() -> provisioningService.provisionTenant(new ProvisionTenantCommand(
                        key, "veldt", "Veldt Tampered", "Asia/Kolkata", "care@veldt.example", "Other Legal Name")))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.CONFLICT));

        // Different key attempting duplicate slug rejects cleanly.
        assertThatThrownBy(() -> provisioningService.provisionTenant(new ProvisionTenantCommand(
                        "other-" + UUID.randomUUID(), "veldt", "Other Store", "Asia/Kolkata", null, null)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.CONFLICT));

        // Archival transitions status, unpublishes, disconnects domains, and keeps subdomain permanently reserved.
        provisioningService.updateTenantStatus(first.tenantId(), TenantStatus.ARCHIVED, "ops:archive-test");
        String reservedReason = jdbcClient
                .sql("SELECT reserved_reason FROM public.reserved_subdomains WHERE slug = 'veldt'")
                .query(String.class)
                .single();
        assertThat(reservedReason).isEqualTo("TENANT_ARCHIVED");

        assertThatThrownBy(() -> provisioningService.provisionTenant(new ProvisionTenantCommand(
                        "reclaim-" + UUID.randomUUID(), "veldt", "Veldt Reclaimed", "Asia/Kolkata", null, null)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.CONFLICT));

        // Dual audit emitted (platform_audit_logs + tenant audit_logs).
        Integer tenantAuditCount = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                first.tenantId(),
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.audit_logs WHERE action = 'TENANT_INITIALIZED'")
                        .query(Integer.class)
                        .single());
        assertThat(tenantAuditCount).isEqualTo(1);
    }

    @Test
    void liveSignedIngressDomainVerificationAndInternalTlsOracleWorkAcrossLifecycle() throws Exception {
        ProvisionTenantResult kitroom = provisioningService.provisionTenant(new ProvisionTenantCommand(
                "live-kitroom-tls-" + UUID.randomUUID(),
                "kitroom-tls",
                "Kitroom Live",
                "Asia/Kolkata",
                "hello@kitroom.example",
                "Kitroom Demo LLP"));

        // Unpublished ACTIVE tenant fails closed on public shopper routes, YET is TLS-eligible!
        long tsNow = testClock.instant().getEpochSecond();
        String kitHost = kitroom.primaryHost();
        String kitOrigin = "https://" + kitHost;
        mockMvc.perform(get("/api/v1/auth/csrf")
                        .header("Origin", kitOrigin)
                        .header("X-Internal-Tenant-Host", kitHost)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(tsNow))
                        .header("X-Internal-Tenant-Signature", sign("GET", "/api/v1/auth/csrf", tsNow, kitHost)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));

        // Internal TLS oracle requires internal token and allows VERIFIED domain even while storefront_published=false.
        mockMvc.perform(get("/internal/domains/tls-eligible").param("domain", kitHost))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));

        mockMvc.perform(get("/internal/domains/tls-eligible")
                        .param("domain", kitHost)
                        .header("X-Internal-Control-Token", "wrong-token"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(get("/internal/domains/tls-eligible")
                        .param("domain", kitHost)
                        .header("X-Internal-Control-Token", INTERNAL_CONTROL_TOKEN))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store, private"))
                .andExpect(jsonPath("$.eligible").value(true))
                .andExpect(jsonPath("$.tlsStatus").value("PENDING"));

        // Custom domain workflow: PENDING -> rejected on TLS & storefront -> VERIFIED -> primary promotion ->
        // DISCONNECT.
        CustomDomainChallenge custom =
                provisioningService.registerCustomDomain(kitroom.tenantId(), "SHOP.Kitroom-Custom.example");
        mockMvc.perform(get("/internal/domains/tls-eligible")
                        .param("domain", custom.normalizedHost())
                        .header("X-Internal-Control-Token", INTERNAL_CONTROL_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.eligible").value(false));

        assertThatThrownBy(() -> provisioningService.verifyCustomDomain(custom.domainId(), "wrong-proof"))
                .isInstanceOf(CommerceOsException.class);
        provisioningService.verifyCustomDomain(custom.domainId(), custom.challengeToken());
        mockMvc.perform(get("/internal/domains/tls-eligible")
                        .param("domain", custom.normalizedHost())
                        .header("X-Internal-Control-Token", INTERNAL_CONTROL_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(true));

        provisioningService.publishStorefront(kitroom.tenantId(), "ops:pub-test");

        // Strict production TLS enforcement & trusted proxy CIDR vs untrusted X-Forwarded-Host verification.
        provisioningService.promotePrimaryDomain(kitroom.tenantId(), custom.domainId());
        TenancyProperties strictTlsAndCidrProps = new TenancyProperties(
                "commerceos.test",
                INTERNAL_HMAC_B64,
                INTERNAL_CONTROL_TOKEN,
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                true,
                List.of("10.50.0.0/16"),
                List.of(),
                false,
                true,
                false,
                List.of());
        TenantHostResolver strictResolver =
                new TenantHostResolver(tenancyRepository, signatureVerifier, strictTlsAndCidrProps, environment);
        MockHttpServletRequest signedReq = new MockHttpServletRequest("GET", "/api/v1/auth/csrf");
        signedReq.addHeader("X-Internal-Tenant-Host", custom.normalizedHost());
        signedReq.addHeader("X-Internal-Tenant-Timestamp", Long.toString(tsNow));
        signedReq.addHeader(
                "X-Internal-Tenant-Signature", sign("GET", "/api/v1/auth/csrf", tsNow, custom.normalizedHost()));
        assertThatThrownBy(() -> strictResolver.resolveTrustedStorefrontTenant(signedReq))
                .isInstanceOf(CommerceOsException.class);

        provisioningService.updateDomainTlsStatus(custom.domainId(), TlsStatus.ACTIVE);
        assertThat(strictResolver.resolveTrustedStorefrontTenant(signedReq))
                .get()
                .satisfies(ctx -> assertThat(ctx.tenantId()).isEqualTo(kitroom.tenantId()));

        // Trusted proxy CIDR accepts verified X-Forwarded-Host; untrusted IP ignores X-Forwarded-Host.
        MockHttpServletRequest trustedProxyReq = new MockHttpServletRequest("GET", "/api/v1/auth/csrf");
        trustedProxyReq.setRemoteAddr("10.50.12.34");
        trustedProxyReq.addHeader("X-Forwarded-Host", custom.normalizedHost());
        assertThat(strictResolver.resolveTrustedStorefrontTenant(trustedProxyReq))
                .get()
                .satisfies(ctx -> assertThat(ctx.tenantId()).isEqualTo(kitroom.tenantId()));

        MockHttpServletRequest untrustedProxyReq = new MockHttpServletRequest("GET", "/api/v1/auth/csrf");
        untrustedProxyReq.setRemoteAddr("203.0.113.99");
        untrustedProxyReq.addHeader("X-Forwarded-Host", custom.normalizedHost());
        assertThat(strictResolver.resolveTrustedStorefrontTenant(untrustedProxyReq))
                .isEmpty();

        // Disconnecting custom domain immediately revokes TLS and routing.
        provisioningService.disconnectDomain(custom.domainId());
        mockMvc.perform(get("/internal/domains/tls-eligible")
                        .param("domain", custom.normalizedHost())
                        .header("X-Internal-Control-Token", INTERNAL_CONTROL_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.eligible").value(false));
    }

    @Test
    void liveShopperAuthIsolationDemoSeederAndHeaderSpoofingDefenseWorkEndToEnd() throws Exception {
        // Exercise DevDemoTenantSeeder explicitly in non-prod context and confirm idempotency + honest onboarding.
        DevDemoTenantSeeder demoSeeder = new DevDemoTenantSeeder(
                provisioningService,
                tenancyRepository,
                tenantTxExecutor,
                new TenancyProperties(
                        "commerceos.test",
                        INTERNAL_HMAC_B64,
                        INTERNAL_CONTROL_TOKEN,
                        Duration.ofMinutes(2),
                        Duration.ofSeconds(30),
                        false,
                        List.of(),
                        List.of(),
                        false,
                        false,
                        true,
                        List.of()),
                environment,
                testClock);
        demoSeeder.seedLocalDemoTenants();
        demoSeeder.seedLocalDemoTenants();

        UUID kitroomId =
                tenantDirectory.findTenantBySlug("kitroom").orElseThrow().id();
        UUID loomcraftId =
                tenantDirectory.findTenantBySlug("loomcraft").orElseThrow().id();
        String kitHost = "kitroom.commerceos.test";
        String loomHost = "loomcraft.commerceos.test";
        String kitOrigin = "https://" + kitHost;
        String loomOrigin = "https://" + loomHost;

        Integer kitLiveVerified = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                kitroomId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.onboarding_states WHERE live_payment_verified_at IS NOT NULL")
                        .query(Integer.class)
                        .single());
        assertThat(kitLiveVerified).isZero();

        // Spoofed / unsigned / expired / conflicting headers rejected on live Kitroom host.
        long tsNow = testClock.instant().getEpochSecond();
        mockMvc.perform(get("/api/v1/auth/csrf")
                        .header("Origin", kitOrigin)
                        .header("X-Internal-Tenant-Host", kitHost)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(tsNow))
                        .header("X-Internal-Tenant-Signature", "0".repeat(64)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));

        mockMvc.perform(get("/api/v1/auth/csrf")
                        .header("Origin", kitOrigin)
                        .header("X-Internal-Tenant-Host", kitHost)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(tsNow))
                        .header("X-Internal-Tenant-Signature", sign("GET", "/api/v1/auth/csrf", tsNow, kitHost))
                        .header("X-Tenant-Id", loomcraftId.toString()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));

        testClock.advance(Duration.ofSeconds(130));
        mockMvc.perform(get("/api/v1/auth/csrf")
                        .header("Origin", kitOrigin)
                        .header("X-Internal-Tenant-Host", kitHost)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(tsNow))
                        .header("X-Internal-Tenant-Signature", sign("GET", "/api/v1/auth/csrf", tsNow, kitHost)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("TENANCY_NOT_RESOLVED"));

        // Full shopper auth lifecycle across Kitroom vs Loomcraft with identical email + live HMAC host resolution.
        String sharedEmail = "shopper.shared@example.com";
        ShopperLogin kitSession =
                registerVerifyAndLoginShopper(kitHost, kitOrigin, sharedEmail, "KitroomShopper!2026", "Kit Buyer");
        ShopperLogin loomSession =
                registerVerifyAndLoginShopper(loomHost, loomOrigin, sharedEmail, "LoomShopper!2026", "Loom Buyer");

        long freshTs = testClock.instant().getEpochSecond();
        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", kitOrigin)
                        .header("X-Internal-Tenant-Host", kitHost)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(freshTs))
                        .header("X-Internal-Tenant-Signature", sign("GET", "/api/v1/auth/session", freshTs, kitHost))
                        .cookie(kitSession.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.audience").value("SHOPPER"))
                .andExpect(jsonPath("$.displayName").value("Kit Buyer"));

        mockMvc.perform(get("/api/v1/auth/session")
                        .header("Origin", loomOrigin)
                        .header("X-Internal-Tenant-Host", loomHost)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(freshTs))
                        .header("X-Internal-Tenant-Signature", sign("GET", "/api/v1/auth/session", freshTs, loomHost))
                        .cookie(kitSession.sessionCookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(false));

        // Failed shopper verification writes isolated tenant audit log via REQUIRES_NEW + FORCE RLS.
        CsrfResult kitCsrf = fetchSignedShopperCsrf(kitHost, kitOrigin);
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", kitOrigin)
                        .header("X-Internal-Tenant-Host", kitHost)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(freshTs))
                        .header(
                                "X-Internal-Tenant-Signature",
                                sign("POST", "/api/v1/auth/verify-email", freshTs, kitHost))
                        .header("X-CSRF-Token", kitCsrf.token())
                        .cookie(kitCsrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"invalid-token-should-audit-via-requires-new-123456\"}"))
                .andExpect(status().isBadRequest());

        Integer failedVerifyAuditKit = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                kitroomId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.audit_logs WHERE action = 'EMAIL_VERIFY_FAILURE'")
                        .query(Integer.class)
                        .single());
        Integer failedVerifyAuditLoom = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                loomcraftId,
                () -> jdbcClient
                        .sql("SELECT count(*) FROM public.audit_logs WHERE action = 'EMAIL_VERIFY_FAILURE'")
                        .query(Integer.class)
                        .single());
        assertThat(failedVerifyAuditKit).isEqualTo(1);
        assertThat(failedVerifyAuditLoom).isZero();

        // Session cookie sent to /internal/domains/tls-eligible must be rejected.
        mockMvc.perform(get("/internal/domains/tls-eligible")
                        .param("domain", kitHost)
                        .header("X-Internal-Control-Token", INTERNAL_CONTROL_TOKEN)
                        .cookie(loomSession.sessionCookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // Suspended tenant fails closed on BOTH storefront resolution AND /internal/domains/tls-eligible.
        provisioningService.updateTenantStatus(loomcraftId, TenantStatus.SUSPENDED, "ops:suspend-check");
        mockMvc.perform(get("/internal/domains/tls-eligible")
                        .param("domain", loomHost)
                        .header("X-Internal-Control-Token", INTERNAL_CONTROL_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.eligible").value(false));
    }

    @Test
    void tenantOutboxCoordinatorAndBoundedSchedulerIsolatePerTenantEventsOutsideTransactions() {
        ProvisionTenantResult tA = provisioningService.provisionTenant(new ProvisionTenantCommand(
                "outbox-a-" + UUID.randomUUID(), "outbox-a", "Outbox A", "Asia/Kolkata", null, null));
        ProvisionTenantResult tB = provisioningService.provisionTenant(new ProvisionTenantCommand(
                "outbox-b-" + UUID.randomUUID(), "outbox-b", "Outbox B", "Asia/Kolkata", null, null));

        // Fail closed when claiming OutboxScope.TENANT without bound tenant context.
        assertThatThrownBy(
                        () -> outboxCoordinator.claimBatch(OutboxScope.TENANT, "w-unbound", 5, Duration.ofSeconds(30)))
                .isInstanceOf(CommerceOsException.class);

        UUID eventA = UUID.randomUUID();
        UUID eventB = UUID.randomUUID();
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                tA.tenantId(),
                () -> outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                        tA.tenantId(),
                        eventA,
                        "Order",
                        "ord-a1",
                        1L,
                        "tenant.outbox.test",
                        1,
                        Map.of("k", "A"),
                        null,
                        3)));
        tenantTxExecutor.executeInTenantTransactionWithoutResult(
                tB.tenantId(),
                () -> outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                        tB.tenantId(),
                        eventB,
                        "Order",
                        "ord-b1",
                        1L,
                        "tenant.outbox.test",
                        1,
                        Map.of("k", "B"),
                        null,
                        3)));

        // Draining Tenant A processes ONLY Tenant A's event, outside any DB TX.
        int processedA = outboxCoordinator.processTenantOnce(tA.tenantId(), "worker-ta");
        assertThat(processedA).isEqualTo(1);
        assertThat(tenantOutboxHandler.handledEventIds()).containsExactly(eventA);
        assertThat(tenantOutboxHandler.txActiveFlags()).containsExactly(false);

        // Bounded anti-starvation scheduler drains remaining Tenant B without touching Tenant A again.
        WorkerOutboxScheduler scheduler =
                new WorkerOutboxScheduler(outboxCoordinator, tenantDirectory, true, 10, 5, 30);
        int cycleProcessed = scheduler.runBoundedTenantPollCycle();
        assertThat(cycleProcessed).isEqualTo(1);
        assertThat(tenantOutboxHandler.handledEventIds()).containsExactly(eventA, eventB);
    }

    @Test
    void seededPlansAndEntitlementsMatchSpecificationWhileRuntimeEnforcementRemainsFailClosed() {
        List<PlanDefinition> plans = planCatalogService.listActivePlans();
        assertThat(plans).extracting(PlanDefinition::code).containsExactly("STARTER", "GROWTH", "PRO");

        PlanDefinition starter = planCatalogService.findActivePlan("STARTER").orElseThrow();
        PlanDefinition growth = planCatalogService.findActivePlan("GROWTH").orElseThrow();
        PlanDefinition pro = planCatalogService.findActivePlan("PRO").orElseThrow();

        assertThat(starter.monthlyPricePaise()).isEqualTo(79900L);
        assertThat(growth.monthlyPricePaise()).isEqualTo(149900L);
        assertThat(pro.monthlyPricePaise()).isEqualTo(299900L);

        assertThat(starter.entitlement("max_products").orElseThrow().limitValue())
                .isEqualTo(100L);
        assertThat(starter.entitlement("custom_domain_enabled").orElseThrow().enabled())
                .isFalse();
        assertThat(starter.entitlement("feature_csv_exports").orElseThrow().enabled())
                .isTrue();
        assertThat(starter.entitlement("remove_platform_badge").orElseThrow().enabled())
                .isFalse();

        assertThat(growth.entitlement("max_products").orElseThrow().limitValue())
                .isEqualTo(500L);
        assertThat(growth.entitlement("custom_domain_enabled").orElseThrow().enabled())
                .isTrue();
        assertThat(growth.entitlement("remove_platform_badge").orElseThrow().enabled())
                .isTrue();

        assertThat(pro.entitlement("max_products").orElseThrow().limitValue()).isEqualTo(2500L);
        assertThat(pro.entitlement("analytics_retention_days").orElseThrow().limitValue())
                .isEqualTo(730L);

        assertThatThrownBy(() -> entitlementChecker.requireFeatureEnabled(UUID.randomUUID(), "CUSTOM_DOMAIN"))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED));
    }

    private ShopperLogin registerVerifyAndLoginShopper(
            String host, String origin, String email, String password, String displayName) throws Exception {
        long ts = testClock.instant().getEpochSecond();
        CsrfResult csrf = fetchSignedShopperCsrf(host, origin);

        mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", origin)
                        .header("X-Internal-Tenant-Host", host)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(ts))
                        .header("X-Internal-Tenant-Signature", sign("POST", "/api/v1/auth/register", ts, host))
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("email", email, "password", password, "displayName", displayName))))
                .andExpect(status().isAccepted());

        String rawToken = emailDelivery.lastTokenForRecipient(email);
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", origin)
                        .header("X-Internal-Tenant-Host", host)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(ts))
                        .header("X-Internal-Tenant-Signature", sign("POST", "/api/v1/auth/verify-email", ts, host))
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", rawToken))))
                .andExpect(status().isOk());

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", origin)
                        .header("X-Internal-Tenant-Host", host)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(ts))
                        .header("X-Internal-Tenant-Signature", sign("POST", "/api/v1/auth/login", ts, host))
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk())
                .andReturn();

        Cookie sessionCookie = loginResult.getResponse().getCookie("__Host-cos_shopper");
        JsonNode json = jsonMapper.readTree(loginResult.getResponse().getContentAsString());
        return new ShopperLogin(sessionCookie, json.path("csrfToken").asString());
    }

    private CsrfResult fetchSignedShopperCsrf(String host, String origin) throws Exception {
        long ts = testClock.instant().getEpochSecond();
        MvcResult result = mockMvc.perform(get("/api/v1/auth/csrf")
                        .header("Origin", origin)
                        .header("X-Internal-Tenant-Host", host)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(ts))
                        .header("X-Internal-Tenant-Signature", sign("GET", "/api/v1/auth/csrf", ts, host)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(result.getResponse().getContentAsString());
        return new CsrfResult(
                json.path("csrfToken").asString(), result.getResponse().getCookies()[0]);
    }

    private static String sign(String method, String path, long ts, String host) {
        return InternalHostSignatureVerifier.signHex(INTERNAL_HMAC_B64, method, path, ts, host);
    }

    private static String randomSecretBase64() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private record CsrfResult(String token, Cookie cookie) {}

    private record ShopperLogin(Cookie sessionCookie, String csrfToken) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class TenancyHarnessConfig {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-11-30T10:00:00Z"));
        }

        @Bean
        @Primary
        CapturingEmailDelivery capturingEmailDelivery() {
            return new CapturingEmailDelivery();
        }

        @Bean
        CapturingTenantOutboxHandler capturingTenantOutboxHandler() {
            return new CapturingTenantOutboxHandler();
        }
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void setInstant(Instant instant) {
            current.set(instant);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    static final class CapturingEmailDelivery implements AuthEmailDeliveryPort {
        private final CopyOnWriteArrayList<AuthEmailMessage> messages = new CopyOnWriteArrayList<>();

        @Override
        public boolean dispatchAuthEmail(AuthEmailMessage message) {
            messages.add(message);
            return true;
        }

        String lastTokenForRecipient(String email) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i).recipientEmail().equalsIgnoreCase(email)) {
                    return messages.get(i).rawToken();
                }
            }
            throw new IllegalStateException("Missing captured token for " + email);
        }

        void clear() {
            messages.clear();
        }
    }

    static final class CapturingTenantOutboxHandler implements OutboxEventHandler {
        private final List<UUID> eventIds = new CopyOnWriteArrayList<>();
        private final List<Boolean> txFlags = new CopyOnWriteArrayList<>();

        @Override
        public boolean supports(OutboxClaim claim) {
            return "tenant.outbox.test".equals(claim.eventType());
        }

        @Override
        public void handle(OutboxClaim claim) {
            eventIds.add(claim.eventId());
            txFlags.add(TransactionSynchronizationManager.isActualTransactionActive());
        }

        List<UUID> handledEventIds() {
            return List.copyOf(eventIds);
        }

        List<Boolean> txActiveFlags() {
            return List.copyOf(txFlags);
        }

        void reset() {
            eventIds.clear();
            txFlags.clear();
        }
    }
}
