package com.commerceos;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.internal.notification.AuthEmailDeliveryPort;
import com.commerceos.identity.internal.persistence.IdentityJdbcRepository;
import com.commerceos.identity.internal.security.TotpService;
import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.shared.security.TrustedTenantContextPort;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@ActiveProfiles("test")
@Import(AbstractAuthIntegrationTest.TestHarnessConfig.class)
abstract class AbstractAuthIntegrationTest {

    protected static final String MERCHANT_ORIGIN = "https://merchant.commerceos.test";
    protected static final String PLATFORM_ORIGIN = "https://platform.commerceos.test";
    protected static final String BOOTSTRAP_PW = "TestBootPw_2aQ9xM4v";
    protected static final String MIGRATION_PW = "TestMigPw_6nR3wL8k";
    protected static final String RUNTIME_PW = "TestAppPw_9zH1tB5y";
    protected static final String MFA_KEY_B64 = generateRandomAesKeyBase64();
    protected static final String CSRF_KEY_B64 = generateRandomAesKeyBase64();
    protected static final String INTERNAL_HMAC_KEY_B64 = generateRandomAesKeyBase64();
    protected static final String INTERNAL_CONTROL_TOKEN = generateRandomAesKeyBase64();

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
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_KEY_B64);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CONTROL_TOKEN);
    }

    @Autowired
    protected WebApplicationContext webApplicationContext;

    @Autowired
    protected JsonMapper jsonMapper;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected StringRedisTemplate redisTemplate;

    @Autowired
    protected IdentityJdbcRepository identityRepository;

    @Autowired
    protected TotpService totpService;

    @Autowired
    protected MutableTestClock testClock;

    @Autowired
    protected CapturingTestEmailDelivery emailCaptor;

    @Autowired
    protected SwitchableTestTenantContext testTenantContext;

    protected MockMvc mockMvc;

    @BeforeEach
    void resetAuthState() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .apply(springSecurity())
                .build();
        testClock.setInstant(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        emailCaptor.clear();
        testTenantContext.clear();
        Set<String> keys = redisTemplate.keys("cos:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    protected CsrfBundle fetchCsrf(String origin) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/auth/csrf").header("Origin", origin))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(result.getResponse().getContentAsString());
        Cookie csrfCookie = firstCookie(result);
        return new CsrfBundle(json.path("csrfToken").asString(), csrfCookie);
    }

    protected LoginResult registerAndVerifyMerchant(String email, String password, String displayName)
            throws Exception {
        CsrfBundle csrf = fetchCsrf(MERCHANT_ORIGIN);
        String body = jsonMapper.writeValueAsString(Map.of(
                "email", email,
                "password", password,
                "displayName", displayName));
        mockMvc.perform(post("/api/v1/auth/register")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted());

        AuthEmailDeliveryPort.AuthEmailMessage emailMsg = emailCaptor.lastFor(email);
        mockMvc.perform(post("/api/v1/auth/verify-email")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("token", emailMsg.rawToken()))))
                .andExpect(status().isOk());

        return login(MERCHANT_ORIGIN, "__Host-cos_merchant", email, password);
    }

    protected LoginResult login(String origin, String sessionCookieName, String email, String password)
            throws Exception {
        CsrfBundle csrf = fetchCsrf(origin);
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .header("Origin", origin)
                        .header("X-CSRF-Token", csrf.token())
                        .cookie(csrf.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        Cookie sessionCookie = res.getResponse().getCookie(sessionCookieName);
        List<String> setCookieHeaders = res.getResponse().getHeaders(HttpHeaders.SET_COOKIE);
        return new LoginResult(json, sessionCookie, json.path("csrfToken").asString(), setCookieHeaders);
    }

    private static Cookie firstCookie(MvcResult result) {
        Cookie[] cookies = result.getResponse().getCookies();
        return (cookies == null || cookies.length == 0) ? null : cookies[0];
    }

    private static String generateRandomAesKeyBase64() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    protected record CsrfBundle(String token, Cookie cookie) {}

    protected record LoginResult(
            JsonNode body, Cookie sessionCookie, String csrfToken, List<String> setCookieHeaders) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class TestHarnessConfig {

        @Bean
        @Primary
        MutableTestClock mutableTestClock() {
            return new MutableTestClock(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        }

        @Bean
        @Primary
        CapturingTestEmailDelivery capturingTestEmailDelivery() {
            return new CapturingTestEmailDelivery();
        }

        @Bean
        @Primary
        SwitchableTestTenantContext switchableTestTenantContext() {
            return new SwitchableTestTenantContext();
        }
    }

    static final class MutableTestClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableTestClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void setInstant(Instant instant) {
            this.current.set(instant);
        }

        void advance(Duration delta) {
            this.current.updateAndGet(now -> now.plus(delta));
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

    static final class CapturingTestEmailDelivery implements AuthEmailDeliveryPort {
        private final CopyOnWriteArrayList<AuthEmailMessage> messages = new CopyOnWriteArrayList<>();

        @Override
        public boolean dispatchAuthEmail(AuthEmailMessage message) {
            messages.add(message);
            return true;
        }

        List<AuthEmailMessage> all() {
            return List.copyOf(messages);
        }

        AuthEmailMessage lastFor(String email) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                AuthEmailMessage msg = messages.get(i);
                if (msg.recipientEmail().equalsIgnoreCase(email)) {
                    return msg;
                }
            }
            throw new IllegalStateException("No captured email for " + email);
        }

        void clear() {
            messages.clear();
        }
    }

    static final class SwitchableTestTenantContext implements TrustedTenantContextPort {
        private final Map<String, ResolvedTenantContext> byHost = new ConcurrentHashMap<>();

        void registerTrustedHost(String host, ResolvedTenantContext context) {
            byHost.put(host.toLowerCase(java.util.Locale.ROOT), context);
        }

        void clear() {
            byHost.clear();
        }

        @Override
        public Optional<ResolvedTenantContext> resolveTrustedStorefrontTenant(HttpServletRequest request) {
            String trustedHeader = request.getHeader("X-Test-Trusted-Storefront-Host");
            if (trustedHeader == null || trustedHeader.isBlank()) {
                return Optional.empty();
            }
            return Optional.ofNullable(byHost.get(trustedHeader.toLowerCase(java.util.Locale.ROOT)));
        }
    }
}
