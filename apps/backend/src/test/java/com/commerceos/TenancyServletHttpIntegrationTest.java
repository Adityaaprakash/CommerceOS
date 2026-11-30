package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantResult;
import com.commerceos.tenancy.application.TenantProvisioningService;
import com.commerceos.tenancy.internal.security.InternalHostSignatureVerifier;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * Live embedded Tomcat HTTP verification proving {@link TenantHostResolver}, HMAC ingress headers,
 * spoofed {@code X-Tenant-Id} rejection, internal {@code /internal/domains/tls-eligible} security,
 * and OpenAPI internal route exclusion execute identically over real HTTP sockets.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"springdoc.api-docs.enabled=true"})
@Testcontainers
@ActiveProfiles("test")
class TenancyServletHttpIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_2mV8xP4r";
    private static final String MIGRATION_PW = "TestMigPw_9qL5cR7k";
    private static final String RUNTIME_PW = "TestAppPw_4bH6tN1y";
    private static final String MFA_KEY_B64 = randomSecretBase64();
    private static final String CSRF_KEY_B64 = randomSecretBase64();
    private static final String INTERNAL_HMAC_B64 = randomSecretBase64();
    private static final String INTERNAL_CONTROL_TOKEN = randomSecretBase64();

    @Container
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
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);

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

    @LocalServerPort
    private int port;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Test
    void liveHttpSocketEnforcesSignedIngressTlsOracleAndOpenApiExclusion() throws Exception {
        ProvisionTenantResult tenant = provisioningService.provisionTenant(new ProvisionTenantCommand(
                "http-sock-" + UUID.randomUUID(), "kora", "Kora Craft", "Asia/Kolkata", null, null));
        provisioningService.publishStorefront(tenant.tenantId(), "http:test");

        HttpClient client = HttpClient.newBuilder().build();
        String baseUrl = "http://127.0.0.1:" + port;
        long ts = Instant.now().getEpochSecond();
        String host = tenant.primaryHost();
        String sig = InternalHostSignatureVerifier.signHex(INTERNAL_HMAC_B64, "GET", "/api/v1/auth/csrf", ts, host);

        HttpResponse<String> validShopperCsrf = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/csrf"))
                        .header("Origin", "https://" + host)
                        .header("X-Internal-Tenant-Host", host)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(ts))
                        .header("X-Internal-Tenant-Signature", sig)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(validShopperCsrf.statusCode()).isEqualTo(200);
        assertThat(validShopperCsrf.body()).contains("\"audience\":\"SHOPPER\"");

        HttpResponse<String> spoofedTenantHeader = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/csrf"))
                        .header("Origin", "https://" + host)
                        .header("X-Internal-Tenant-Host", host)
                        .header("X-Internal-Tenant-Timestamp", Long.toString(ts))
                        .header("X-Internal-Tenant-Signature", sig)
                        .header("X-Tenant-Id", UUID.randomUUID().toString())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(spoofedTenantHeader.statusCode()).isEqualTo(403);
        assertThat(spoofedTenantHeader.body()).contains("\"code\":\"TENANCY_NOT_RESOLVED\"");

        HttpResponse<String> tlsUnauthorized = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/internal/domains/tls-eligible?domain=" + host))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(tlsUnauthorized.statusCode()).isEqualTo(401);

        HttpResponse<String> tlsAuthorized = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/internal/domains/tls-eligible?domain=" + host))
                        .header("X-Internal-Control-Token", INTERNAL_CONTROL_TOKEN)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(tlsAuthorized.statusCode()).isEqualTo(200);
        assertThat(tlsAuthorized.body()).contains("\"eligible\":true");

        HttpResponse<String> apiDocs = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/v3/api-docs"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(apiDocs.statusCode()).isEqualTo(200);
        assertThat(apiDocs.body()).doesNotContain("/internal/");
    }

    private static String randomSecretBase64() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
