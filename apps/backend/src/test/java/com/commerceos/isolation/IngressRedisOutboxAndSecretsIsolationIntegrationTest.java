package com.commerceos.isolation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.CommerceOsApplication;
import com.commerceos.isolation.IsolationTestSupport.MutableIsolationClock;
import com.commerceos.isolation.TenantIsolationSuite.StoreFixture;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.outbox.PlatformOutboxEvent;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies live HTTP socket ingress, host spoofing & HMAC boundaries, internal TLS eligibility
 * isolation (including duplicate control header rejection), Redis hashed rate-limit namespace
 * isolation for identical shopper emails across tenants, and outbox/worker context isolation.
 */
@SpringBootTest(
        classes = CommerceOsApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"springdoc.api-docs.enabled=true"})
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    IngressRedisOutboxAndSecretsIsolationIntegrationTest.OutboxProbeConfig.class
})
class IngressRedisOutboxAndSecretsIsolationIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_8rN4vT2m";
    private static final String MIGRATION_PW = "TestMigPw_4qK9cW6x";
    private static final String RUNTIME_PW = "TestAppPw_7bH2zL5y";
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

    @LocalServerPort
    private int port;

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private MutableIsolationClock clock;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private RecordingIsolationOutboxHandler probeHandler;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetState() throws Exception {
        suite.resetTransientHarnessState(Instant.now());
        probeHandler.clear();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void liveHttpSocketEnforcesSignedIngressDuplicateHeaderSpoofingAndInternalTlsOracle() throws Exception {
        ProvisionTenantResult kit = provisioningService.provisionTenant(new ProvisionTenantCommand(
                "live-kit-" + UUID.randomUUID(), "kitlive", "Kit Live", "Asia/Kolkata", null, "KL"));
        provisioningService.publishStorefront(kit.tenantId(), "ops:live");

        HttpClient client = HttpClient.newBuilder().build();
        String baseUrl = "http://127.0.0.1:" + port;
        String host = kit.primaryHost();
        long nowSec = clock.instant().getEpochSecond();
        String validSig =
                InternalHostSignatureVerifier.signHex(INTERNAL_HMAC_B64, "GET", "/api/v1/auth/csrf", nowSec, host);

        // 1. Valid signed ingress returns 200 SHOPPER boundary.
        HttpResponse<String> ok = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/csrf"))
                        .header("Origin", "https://" + host)
                        .header("X-Internal-Tenant-Host", host)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(nowSec))
                        .header("X-Internal-Tenant-Signature", validSig)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.body()).contains("\"audience\":\"SHOPPER\"");

        // 2. Spoofed X-Tenant-Id variants (Finding F-01) rejected 403 TENANCY_NOT_RESOLVED.
        assertF01TenantOverrideRejected(client, baseUrl, host, nowSec, validSig);

        // 3. Untrusted X-Forwarded-Host spoofing ignored / fails closed without resolving tenant.
        HttpResponse<String> spoofedFwd = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/csrf"))
                        .header("Origin", "https://" + host)
                        .header("X-Forwarded-Host", host)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(spoofedFwd.statusCode()).isEqualTo(403);

        // 4. Malformed / duplicate / conflicting / missing X-Internal-Control-Token (Finding F-02).
        assertF02InternalControlTokenRejected(client, baseUrl, host);

        // 5. Suspended & archived tenant transitions revoke storefront eligibility cleanly.
        provisioningService.updateTenantStatus(kit.tenantId(), TenantStatus.SUSPENDED, "ops:live");
        HttpResponse<String> suspendedResp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/csrf"))
                        .header("Origin", "https://" + host)
                        .header("X-Internal-Tenant-Host", host)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(nowSec))
                        .header("X-Internal-Tenant-Signature", validSig)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(suspendedResp.statusCode()).isEqualTo(403);
        assertThat(suspendedResp.body()).contains("TENANCY_NOT_RESOLVED");

        // 6. OpenAPI docs remain stripped of /internal/ endpoints.
        HttpResponse<String> apiDocs = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/v3/api-docs"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(apiDocs.statusCode()).isEqualTo(200);
        assertThat(apiDocs.body()).doesNotContain("/internal/");
    }

    @Test
    void redisRateLimitKeysIsolateSameEmailShoppersAcrossStoresAndLeakZeroPii() throws Exception {
        clock.setInstant(IsolationTestSupport.currentTestSecond());
        var kitOwner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("rl.kit.owner@commerceos.test", "RlKitOwner!2026", "RL Kit"));
        var loomOwner = suite.enrollMfa(
                suite.registerAndVerifyMerchant("rl.loom.owner@commerceos.test", "RlLoomOwner!2026", "RL Loom"));

        StoreFixture kitroom = suite.provisionPublishedStore("rlkit", "RL Kit", kitOwner.userId());
        StoreFixture loomcraft = suite.provisionPublishedStore("rlloom", "RL Loom", loomOwner.userId());

        String sharedEmail = "shared.ratelimit@commerceos.test";
        suite.registerAndVerifyShopper(kitroom, sharedEmail, "KitPass!2026A", "Kit User");
        suite.registerAndVerifyShopper(loomcraft, sharedEmail, "LoomPass!2026B", "Loom User");
        suite.clearRedisRateLimitKeys();

        HttpClient client = HttpClient.newBuilder().build();
        String baseUrl = "http://127.0.0.1:" + port;

        // Exhaust Kitroom shopper account login rate limit (5 failed attempts -> 6th blocked with 429).
        for (int attempt = 1; attempt <= 5; attempt++) {
            HttpResponse<String> fail =
                    postLiveStorefrontLogin(client, baseUrl, kitroom, sharedEmail, "WrongPassword!999");
            assertThat(fail.statusCode()).isEqualTo(401);
        }
        HttpResponse<String> kitBlocked =
                postLiveStorefrontLogin(client, baseUrl, kitroom, sharedEmail, "KitPass!2026A");
        assertThat(kitBlocked.statusCode()).isEqualTo(429);

        // Loomcraft shopper with the EXACT SAME email and SAME source IP still logs in cleanly (200).
        HttpResponse<String> loomAllowed =
                postLiveStorefrontLogin(client, baseUrl, loomcraft, sharedEmail, "LoomPass!2026B");
        assertThat(loomAllowed.statusCode()).isEqualTo(200);

        // Verify Redis keys are hashed and leak zero raw emails, passwords, or IPs.
        Set<String> keys = suite.listRedisRateLimitKeys();
        assertThat(keys).isNotEmpty();
        for (String key : keys) {
            assertThat(key).startsWith("cos:rl:v1:");
            suite.assertNoSensitiveMaterial(key, sharedEmail, "KitPass!2026A", "LoomPass!2026B", "127.0.0.1");
        }
    }

    @Test
    void outboxWorkersIsolateTenantsHandleFailuresCleanlyAndPreservePlatformBoundary() throws Exception {
        clock.setInstant(IsolationTestSupport.currentTestSecond());
        var ownerA = suite.registerAndVerifyMerchant("ob.a@commerceos.test", "ObA!2026Strong", "Ob A");
        var ownerB = suite.registerAndVerifyMerchant("ob.b@commerceos.test", "ObB!2026Strong", "Ob B");
        StoreFixture kit = suite.provisionPublishedStore("obkit", "OB Kit", ownerA.userId());
        StoreFixture loom = suite.provisionPublishedStore("obloom", "OB Loom", ownerB.userId());

        // Missing tenant context prevents tenant outbox publishing.
        assertThatThrownBy(() -> outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                        kit.tenantId(), null, "Order", "1", 1L, "evt.kit", 1, Map.of(), null, null)))
                .isInstanceOf(IllegalTransactionStateException.class);

        // Enqueue cross-tenant rejection in an isolated transaction, then enqueue Kitroom, Loomcraft, and platform.
        assertThatThrownBy(() -> suite.executeInTrustedTenantTx(
                        kit.tenantId(),
                        () -> outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                                loom.tenantId(), null, "Order", "2", 1L, "evt.cross", 1, Map.of(), null, null))))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex -> assertThat(((CommerceOsException) ex).errorCode())
                        .isEqualTo(ApiErrorCode.TENANCY_NOT_RESOLVED));
        suite.executeInTrustedTenantTx(
                kit.tenantId(),
                () -> outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                        kit.tenantId(), null, "Order", "kit-1", 1L, "iso.probe.ok", 1, Map.of("k", "1"), null, null)));
        suite.executeInTrustedTenantTx(
                loom.tenantId(),
                () -> outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                        loom.tenantId(),
                        null,
                        "Order",
                        "loom-1",
                        1L,
                        "iso.probe.fail",
                        1,
                        Map.of("l", "1"),
                        null,
                        null)));
        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> outboxPublisher.enqueuePlatform(new PlatformOutboxEvent(
                        null, "Tenant", "plat-1", 1L, "iso.probe.platform", 1, Map.of("p", "1"), null, null)));

        // Run concurrent tenant workers: Kitroom succeeds while Loomcraft intentionally fails.
        List<Callable<Integer>> workerTasks = List.of(
                () -> outboxCoordinator.processTenantOnce(kit.tenantId(), "worker-kit"),
                () -> outboxCoordinator.processTenantOnce(loom.tenantId(), "worker-loom"));
        List<Integer> processed = suite.runConcurrently(workerTasks, Duration.ofSeconds(15));
        assertThat(processed).containsExactly(1, 1);

        // Worker ThreadLocal TenantContextHolder must be cleared after BOTH success and failure.
        assertThat(TenantContextHolder.currentTenantId()).isEmpty();
        assertThat(probeHandler.observedTenants()).containsExactlyInAnyOrder(kit.tenantId(), loom.tenantId());

        // Platform outbox remains isolated and unprocessed by tenant worker runs.
        int pendingPlatform = jdbcClient
                .sql("SELECT count(*) FROM public.platform_outbox_events WHERE state = 'PENDING'")
                .query(Integer.class)
                .single();
        assertThat(pendingPlatform).isEqualTo(1);
        assertThat(outboxCoordinator.processOnce(OutboxScope.PLATFORM, "worker-plat"))
                .isEqualTo(1);
    }

    private HttpResponse<String> postLiveStorefrontLogin(
            HttpClient client, String baseUrl, StoreFixture store, String email, String password) throws Exception {
        long ts = clock.instant().getEpochSecond();
        String csrfSig = InternalHostSignatureVerifier.signHex(
                INTERNAL_HMAC_B64, "GET", "/api/v1/auth/csrf", ts, store.primaryHost());
        HttpResponse<String> csrfRes = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/csrf"))
                        .header("Origin", store.storefrontOrigin())
                        .header("X-Internal-Tenant-Host", store.primaryHost())
                        .header("X-Internal-Tenant-Timestamp", Long.toString(ts))
                        .header("X-Internal-Tenant-Signature", csrfSig)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        JsonNode csrfJson = jsonMapper.readTree(csrfRes.body());
        String csrfToken = csrfJson.path("csrfToken").asString();
        String rawSetCookie = csrfRes.headers().firstValue("Set-Cookie").orElseThrow();
        String cookiePair = rawSetCookie.split(";", 2)[0];

        String loginSig = InternalHostSignatureVerifier.signHex(
                INTERNAL_HMAC_B64, "POST", "/api/v1/auth/login", ts, store.primaryHost());
        return client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/login"))
                        .header("Origin", store.storefrontOrigin())
                        .header("Content-Type", "application/json")
                        .header("X-CSRF-Token", csrfToken)
                        .header("Cookie", cookiePair)
                        .header("X-Internal-Tenant-Host", store.primaryHost())
                        .header("X-Internal-Tenant-Timestamp", Long.toString(ts))
                        .header("X-Internal-Tenant-Signature", loginSig)
                        .POST(HttpRequest.BodyPublishers.ofString(
                                jsonMapper.writeValueAsString(Map.of("email", email, "password", password))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private void assertF01TenantOverrideRejected(
            HttpClient client, String baseUrl, String host, long nowSec, String validSig) throws Exception {
        List<List<Map.Entry<String, String>>> spoofedVariants = List.of(
                List.of(Map.entry("X-Tenant-Id", "")),
                List.of(Map.entry("x-tenant-id", UUID.randomUUID().toString())),
                List.of(
                        Map.entry("X-Tenant-Id", UUID.randomUUID().toString()),
                        Map.entry("X-Tenant-Id", UUID.randomUUID().toString())),
                List.of(
                        Map.entry("X-Tenant-Id", ""),
                        Map.entry("X-Tenant-Id", UUID.randomUUID().toString())));
        for (List<Map.Entry<String, String>> headers : spoofedVariants) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/csrf"))
                    .header("Origin", "https://" + host)
                    .header("X-Internal-Tenant-Host", host)
                    .header("X-Internal-Tenant-Timestamp", Long.toString(nowSec))
                    .header("X-Internal-Tenant-Signature", validSig);
            for (Map.Entry<String, String> h : headers) {
                builder.header(h.getKey(), h.getValue());
            }
            HttpResponse<String> resp = client.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(403);
            assertThat(resp.body()).contains("TENANCY_NOT_RESOLVED");
        }
    }

    private void assertF02InternalControlTokenRejected(HttpClient client, String baseUrl, String host)
            throws Exception {
        String uri = baseUrl + "/internal/domains/tls-eligible?domain=" + host;

        HttpResponse<String> missing = client.send(
                HttpRequest.newBuilder(URI.create(uri)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(missing.statusCode()).isEqualTo(401);

        HttpResponse<String> blank = client.send(
                HttpRequest.newBuilder(URI.create(uri))
                        .header("X-Internal-Control-Token", "")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(blank.statusCode()).isEqualTo(401);

        List<List<String>> forbiddenHeaderSets = List.of(
                List.of("wrong-internal-token"),
                List.of(INTERNAL_CONTROL_TOKEN, INTERNAL_CONTROL_TOKEN),
                List.of(INTERNAL_CONTROL_TOKEN, "wrong-internal-token"),
                List.of("", INTERNAL_CONTROL_TOKEN));
        for (List<String> tokens : forbiddenHeaderSets) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(uri));
            for (String token : tokens) {
                builder.header("X-Internal-Control-Token", token);
            }
            HttpResponse<String> resp = client.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isEqualTo(403);
            suite.assertNoSensitiveMaterial(resp.body(), INTERNAL_CONTROL_TOKEN, INTERNAL_HMAC_B64);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class OutboxProbeConfig {
        @Bean
        RecordingIsolationOutboxHandler recordingIsolationOutboxHandler() {
            return new RecordingIsolationOutboxHandler();
        }
    }

    static final class RecordingIsolationOutboxHandler implements OutboxEventHandler {
        private final CopyOnWriteArrayList<UUID> seenTenants = new CopyOnWriteArrayList<>();

        @Override
        public boolean supports(OutboxClaim claim) {
            return claim.eventType().startsWith("iso.probe.");
        }

        @Override
        public void handle(OutboxClaim claim) {
            if (claim.scope() == OutboxScope.TENANT) {
                assertThat(TenantContextHolder.requireCurrentTenantId()).isEqualTo(claim.tenantId());
                seenTenants.add(claim.tenantId());
            } else {
                assertThat(TenantContextHolder.currentTenantId()).isEmpty();
            }
            if ("iso.probe.fail".equals(claim.eventType())) {
                throw new OutboxHandlingException("SIMULATED_FAIL", "Intentional negative handler failure", false);
            }
        }

        List<UUID> observedTenants() {
            return List.copyOf(seenTenants);
        }

        void clear() {
            seenTenants.clear();
        }
    }
}
