package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.commerceos.inventory.application.WorkerReservationExpiryScheduler;
import com.commerceos.platformops.internal.analytics.WorkerAnalyticsAggregationScheduler;
import com.commerceos.platformops.internal.entitlement.FailClosedEntitlementChecker;
import com.commerceos.platformops.internal.exports.WorkerExportJobScheduler;
import com.commerceos.platformops.internal.notification.LoggingEmailProviderAdapter;
import com.commerceos.platformops.internal.outbox.WorkerOutboxScheduler;
import com.commerceos.platformops.internal.retention.WorkerRetentionScheduler;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.internal.config.ExecutionProfileGuard;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailProviderPort;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

@Testcontainers
class ExecutionProfileAndSpiTests {

    private static final String BOOTSTRAP_PW = "TestBootPw_5mQ2xP9v";
    private static final String MIGRATION_PW = "TestMigPw_8rN4wK7t";
    private static final String RUNTIME_PW = "TestAppPw_3bZ6yH9n";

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

    @Test
    void executionProfileGuardUnitMatrixEnforcesFailClosedSeparation() {
        assertGuardFails(new MockEnvironment());
        assertGuardFails(new MockEnvironment()
                .withProperty("commerceos.execution.mode", "api")
                .withProperty("commerceos.worker.scheduling-enabled", "false"));

        MockEnvironment bothProfiles = new MockEnvironment();
        bothProfiles.setActiveProfiles("api", "worker");
        assertGuardFails(bothProfiles);

        MockEnvironment prodLocal = new MockEnvironment();
        prodLocal.setActiveProfiles("prod", "local");
        assertGuardFails(prodLocal);

        MockEnvironment workerWithServlet = new MockEnvironment();
        workerWithServlet.setActiveProfiles("worker");
        workerWithServlet.setProperty("commerceos.execution.mode", "worker");
        workerWithServlet.setProperty("commerceos.worker.scheduling-enabled", "true");
        workerWithServlet.setProperty("spring.main.web-application-type", "servlet");
        assertGuardFails(workerWithServlet);

        MockEnvironment apiWithScheduling = new MockEnvironment();
        apiWithScheduling.setActiveProfiles("api");
        apiWithScheduling.setProperty("commerceos.execution.mode", "api");
        apiWithScheduling.setProperty("commerceos.worker.scheduling-enabled", "true");
        assertGuardFails(apiWithScheduling);

        MockEnvironment validApi = new MockEnvironment();
        validApi.setActiveProfiles("api");
        validApi.setProperty("commerceos.execution.mode", "api");
        validApi.setProperty("commerceos.worker.scheduling-enabled", "false");
        ExecutionProfileGuard.validate(validApi);

        MockEnvironment validWorker = new MockEnvironment();
        validWorker.setActiveProfiles("worker");
        validWorker.setProperty("commerceos.execution.mode", "worker");
        validWorker.setProperty("commerceos.worker.scheduling-enabled", "true");
        validWorker.setProperty("spring.main.web-application-type", "none");
        ExecutionProfileGuard.validate(validWorker);
    }

    @Test
    void apiProfileStartsWithoutWorkerSchedulerOrDevEmailAndCanExposeOpenApiOnlyWhenOptedIn() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(CommerceOsApplication.class)
                .profiles("api")
                .web(WebApplicationType.SERVLET)
                .run(
                        "--server.port=0",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=app_runtime",
                        "--spring.datasource.password=" + RUNTIME_PW,
                        "--spring.flyway.enabled=true",
                        "--spring.flyway.user=migration_owner",
                        "--spring.flyway.password=" + MIGRATION_PW,
                        "--springdoc.api-docs.enabled=true")) {
            assertThat(ctx.getBeansOfType(WorkerOutboxScheduler.class)).isEmpty();
            assertThat(ctx.getBeansOfType(WorkerRetentionScheduler.class)).isEmpty();
            assertThat(ctx.getBeansOfType(WorkerReservationExpiryScheduler.class))
                    .isEmpty();
            assertThat(ctx.getBeansOfType(WorkerAnalyticsAggregationScheduler.class))
                    .isEmpty();
            assertThat(ctx.getBeansOfType(WorkerExportJobScheduler.class)).isEmpty();
            assertThat(ctx.getBeansOfType(LoggingEmailProviderAdapter.class)).isEmpty();
            assertThat(ctx.getBeansOfType(SecurityFilterChain.class)).hasSize(1);

            MockMvc mockMvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) ctx)
                    .apply(springSecurity())
                    .build();
            mockMvc.perform(get("/v3/api-docs"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.openapi").exists())
                    .andExpect(jsonPath("$.info.title").value("CommerceOS Platform API"));
        }
    }

    @Test
    void workerProfileStartsHeadlesslyWithSchedulerAndZeroWebEndpoints() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(CommerceOsApplication.class)
                .profiles("worker")
                .run(
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=app_runtime",
                        "--spring.datasource.password=" + RUNTIME_PW,
                        "--spring.flyway.enabled=true",
                        "--spring.flyway.user=migration_owner",
                        "--spring.flyway.password=" + MIGRATION_PW)) {
            assertThat(ctx).isNotInstanceOf(WebApplicationContext.class);
            assertThat(ctx.getBeansOfType(WorkerOutboxScheduler.class)).hasSize(1);
            assertThat(ctx.getBeansOfType(WorkerRetentionScheduler.class)).hasSize(1);
            assertThat(ctx.getBeansOfType(WorkerReservationExpiryScheduler.class))
                    .hasSize(1);
            assertThat(ctx.getBeansOfType(WorkerAnalyticsAggregationScheduler.class))
                    .hasSize(1);
            assertThat(ctx.getBeansOfType(WorkerExportJobScheduler.class)).hasSize(1);
            assertThat(ctx.getBeansOfType(SecurityFilterChain.class)).isEmpty();
            assertThat(ctx.getBeansOfType(LoggingEmailProviderAdapter.class)).isEmpty();
        }
    }

    @Test
    void conflictingRuntimeProfilesFailClosedEvenWhenDatasourceIsValid() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(CommerceOsApplication.class)
                        .profiles("api", "worker")
                        .web(WebApplicationType.NONE)
                        .run(
                                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                                "--spring.datasource.username=app_runtime",
                                "--spring.datasource.password=" + RUNTIME_PW,
                                "--spring.flyway.enabled=false"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Ambiguous execution profile");

        assertThatThrownBy(() -> new SpringApplicationBuilder(CommerceOsApplication.class)
                        .profiles("prod", "local")
                        .web(WebApplicationType.NONE)
                        .run(
                                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                                "--spring.datasource.username=app_runtime",
                                "--spring.datasource.password=" + RUNTIME_PW,
                                "--spring.flyway.enabled=false"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unsafe execution profile");
    }

    @Test
    void loggingEmailAdapterIsRedactedAndRejectsProdWhileEntitlementCheckerFailsClosed() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-11-29T08:00:00Z"), ZoneOffset.UTC);

        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        assertThatThrownBy(() -> new LoggingEmailProviderAdapter(fixedClock, prodEnv))
                .isInstanceOf(IllegalStateException.class);

        MockEnvironment localEnv = new MockEnvironment();
        localEnv.setActiveProfiles("local");
        EmailProviderPort emailPort = new LoggingEmailProviderAdapter(fixedClock, localEnv);

        Logger adapterLogger = (Logger) LoggerFactory.getLogger(LoggingEmailProviderAdapter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        adapterLogger.addAppender(appender);
        try {
            String samplePass = "SuperSecret" + "Pass123";
            String sampleInvite = "tok_live_" + "98765";
            EmailDispatchResult result = emailPort.send(new EmailDispatchRequest(
                    "merchant.invite",
                    "alice.secretname@kitroom.example",
                    "reply-secret@kitroom.example",
                    "corr-email-01",
                    Map.of("password", samplePass, "inviteToken", sampleInvite, "storeName", "Kitroom")));

            assertThat(result.delivered()).isFalse();
            assertThat(result.providerName()).isEqualTo("logging-dev-noop");
            assertThat(result.acceptedAt()).isEqualTo(Instant.parse("2026-11-29T08:00:00Z"));
            assertThat(appender.list).hasSize(1);
            String formattedLog = appender.list.getFirst().getFormattedMessage();
            assertThat(formattedLog).contains("templateKey=merchant.invite");
            assertThat(formattedLog).contains("a***@kitroom.example");
            assertThat(formattedLog).doesNotContain("alice.secretname");
            assertThat(formattedLog).doesNotContain(samplePass);
            assertThat(formattedLog).doesNotContain(sampleInvite);
            assertThat(formattedLog).doesNotContain("reply-secret");
        } finally {
            adapterLogger.detachAppender(appender);
        }

        EntitlementChecker entitlementChecker = new FailClosedEntitlementChecker();
        UUID tenantId = UUID.randomUUID();
        assertThatThrownBy(() -> entitlementChecker.requireFeatureEnabled(tenantId, "CUSTOM_DOMAIN"))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.FORBIDDEN));

        assertThatThrownBy(() -> entitlementChecker.requireWithinLimit(tenantId, "PRODUCT_COUNT", 1))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(
                        ex -> assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> entitlementChecker.requireWithinLimit(tenantId, "PRODUCT_COUNT", -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertGuardFails(MockEnvironment environment) {
        assertThatThrownBy(() -> ExecutionProfileGuard.validate(environment)).isInstanceOf(IllegalStateException.class);
    }
}
