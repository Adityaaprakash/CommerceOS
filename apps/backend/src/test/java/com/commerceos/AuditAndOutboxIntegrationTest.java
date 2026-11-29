package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.notification.NotificationPublisher;
import com.commerceos.shared.notification.NotificationRequest;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.outbox.PlatformOutboxEvent;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
class AuditAndOutboxIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_2wX7mN4k";
    private static final String MIGRATION_USER = "migration_owner";
    private static final String MIGRATION_PW = "TestMigPw_9pQ3rT8v";
    private static final String RUNTIME_PW = "TestAppPw_6dJ5zB1y";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16.15-alpine")
            .withDatabaseName("commerceos")
            .withUsername("commerceos_admin")
            .withPassword(BOOTSTRAP_PW)
            .withEnv("POSTGRES_INITDB_ARGS", "--encoding=UTF8 --locale=C.UTF-8")
            .withEnv("COMMERCEOS_MIGRATION_USER", MIGRATION_USER)
            .withEnv("COMMERCEOS_MIGRATION_PASSWORD", MIGRATION_PW)
            .withEnv("COMMERCEOS_RUNTIME_USER", "app_runtime")
            .withEnv("COMMERCEOS_RUNTIME_PASSWORD", RUNTIME_PW)
            .withEnv("COMMERCEOS_LOOKUP_USER", "rls_lookup_owner")
            .withCopyFileToContainer(
                    MountableFile.forHostPath(CommerceOsApplicationTests.resolveBootstrapScript(), 0755),
                    "/docker-entrypoint-initdb.d/01-init-roles.sh");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "app_runtime");
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
    }

    @Autowired
    private AuditRecorder auditRecorder;

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private NotificationPublisher notificationPublisher;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MutableClock testClock;

    @Autowired
    private ControllableOutboxHandler testOutboxHandler;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        testClock.setInstant(Instant.parse("2026-11-29T10:00:00Z"));
        testOutboxHandler.reset();
        try (Connection conn =
                        DriverManager.getConnection(
                                postgres.getJdbcUrl(), MIGRATION_USER, MIGRATION_PW);
                Statement st = conn.createStatement()) {
            st.execute(
                    "TRUNCATE TABLE public.audit_logs, public.platform_audit_logs, public.outbox_events, public.platform_outbox_events");
        }
    }

    @Test
    void auditRecorderPersistsTenantAndPlatformLogsWithRedactionAndRollbackAtomicity() {
        UUID tenantId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();

        auditRecorder.recordTenant(
                new TenantAuditEntry(
                        tenantId,
                        "merchant-1",
                        ActorType.MERCHANT_USER,
                        grantId,
                        "SETTINGS_UPDATED",
                        "tenant:settings",
                        AuditResult.SUCCESS,
                        Map.of(
                                "apiKey", "rzp_live_1234567890",
                                "password", "secret123",
                                "nested", Map.of("jwtToken", "eyJhbGciOiJIUzI1NiJ9.aaa.bbb"),
                                "note", "Bearer tok_abc.def updated store"),
                        null,
                        "corr-audit-1"));

        String storedDiff =
                jdbcClient
                        .sql("SELECT safe_diff::text FROM public.audit_logs WHERE tenant_id = :tenantId")
                        .param("tenantId", tenantId)
                        .query(String.class)
                        .single();
        assertThat(storedDiff).doesNotContain("rzp_live_1234567890");
        assertThat(storedDiff).doesNotContain("secret123");
        assertThat(storedDiff).doesNotContain("eyJhbGciOiJIUzI1NiJ9");
        assertThat(storedDiff).contains(SafeMetadataSanitizer.REDACTED);

        auditRecorder.recordPlatform(
                new PlatformAuditEntry(
                        "ops-1",
                        ActorType.PLATFORM_USER,
                        "TENANT_CREATED",
                        "tenant:" + tenantId,
                        tenantId,
                        AuditResult.SUCCESS,
                        Map.of("slug", "kitroom", "refreshToken", "raw-refresh-token"),
                        null,
                        "corr-plat-1"));

        String platformDiff =
                jdbcClient
                        .sql(
                                "SELECT safe_diff::text FROM public.platform_audit_logs WHERE target_tenant_id = :tenantId")
                        .param("tenantId", tenantId)
                        .query(String.class)
                        .single();
        assertThat(platformDiff).contains("kitroom");
        assertThat(platformDiff).doesNotContain("raw-refresh-token");

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        assertThatThrownBy(
                        () ->
                                txTemplate.executeWithoutResult(
                                        status -> {
                                            auditRecorder.recordTenant(
                                                    new TenantAuditEntry(
                                                            tenantId,
                                                            "merchant-1",
                                                            ActorType.MERCHANT_USER,
                                                            null,
                                                            "SHOULD_ROLL_BACK",
                                                            "order:1",
                                                            AuditResult.SUCCESS,
                                                            Map.of(),
                                                            null,
                                                            null));
                                            outboxPublisher.enqueueTenant(
                                                    new TenantOutboxEvent(
                                                            tenantId,
                                                            UUID.randomUUID(),
                                                            "Order",
                                                            "ord-rollback",
                                                            1L,
                                                            "test.event",
                                                            1,
                                                            Map.of("ok", true),
                                                            null,
                                                            null));
                                            throw new RuntimeException("Simulated business failure");
                                        }))
                .hasMessageContaining("Simulated business failure");

        Integer rolledBackAuditCount =
                jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.audit_logs WHERE action = 'SHOULD_ROLL_BACK'")
                        .query(Integer.class)
                        .single();
        Integer rolledBackOutboxCount =
                jdbcClient
                        .sql(
                                "SELECT count(*) FROM public.outbox_events WHERE aggregate_id = 'ord-rollback'")
                        .query(Integer.class)
                        .single();
        assertThat(rolledBackAuditCount).isZero();
        assertThat(rolledBackOutboxCount).isZero();
    }

    @Test
    void outboxPublisherRequiresActiveTransactionAndSupportsConcurrentSkipLockedClaiming()
            throws Exception {
        UUID tenantId = UUID.randomUUID();
        assertThatThrownBy(
                        () ->
                                outboxPublisher.enqueueTenant(
                                        new TenantOutboxEvent(
                                                tenantId,
                                                UUID.randomUUID(),
                                                "Order",
                                                "no-tx",
                                                0L,
                                                "test.event",
                                                1,
                                                Map.of(),
                                                null,
                                                null)))
                .isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.executeWithoutResult(
                status -> {
                    for (int i = 0; i < 6; i++) {
                        outboxPublisher.enqueuePlatform(
                                new PlatformOutboxEvent(
                                        UUID.randomUUID(),
                                        "Tenant",
                                        "ten-" + i,
                                        1L,
                                        "test.concurrent",
                                        1,
                                        Map.of("index", i),
                                        null,
                                        3));
                    }
                });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        try {
            Future<List<OutboxClaim>> w1 =
                    pool.submit(
                            () -> {
                                readyLatch.countDown();
                                startLatch.await(5, TimeUnit.SECONDS);
                                return outboxCoordinator.claimBatch(
                                        OutboxScope.PLATFORM,
                                        "worker-1",
                                        4,
                                        Duration.ofSeconds(30));
                            });
            Future<List<OutboxClaim>> w2 =
                    pool.submit(
                            () -> {
                                readyLatch.countDown();
                                startLatch.await(5, TimeUnit.SECONDS);
                                return outboxCoordinator.claimBatch(
                                        OutboxScope.PLATFORM,
                                        "worker-2",
                                        4,
                                        Duration.ofSeconds(30));
                            });

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            List<OutboxClaim> claims1 = w1.get(10, TimeUnit.SECONDS);
            List<OutboxClaim> claims2 = w2.get(10, TimeUnit.SECONDS);

            assertThat(claims1.size()).isLessThanOrEqualTo(4);
            assertThat(claims2.size()).isLessThanOrEqualTo(4);

            Set<UUID> ids1 = new HashSet<>();
            claims1.forEach(c -> ids1.add(c.id()));
            Set<UUID> ids2 = new HashSet<>();
            claims2.forEach(c -> ids2.add(c.id()));

            assertThat(ids1).doesNotContainAnyElementsOf(ids2);
            Set<UUID> union = new HashSet<>(ids1);
            union.addAll(ids2);
            assertThat(union).hasSize(6);

            claims1.forEach(
                    c -> {
                        assertThat(c.attempts()).isEqualTo(1);
                        assertThat(c.claimToken()).isNotNull();
                    });
            claims2.forEach(
                    c -> {
                        assertThat(c.attempts()).isEqualTo(1);
                        assertThat(c.claimToken()).isNotNull();
                    });
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void outboxExecutesHandlersLockFreeTransitionsBackoffDeadLetterAndFencesStaleWorkers() {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        UUID retryableRowId =
                txTemplate.execute(
                        status ->
                                outboxPublisher.enqueuePlatform(
                                        new PlatformOutboxEvent(
                                                UUID.randomUUID(),
                                                "Notification",
                                                "notif-retry",
                                                0L,
                                                "test.retryable",
                                                1,
                                                Map.of("msg", "hello"),
                                                null,
                                                2)));

        testOutboxHandler.setBehavior(
                claim -> {
                    throw new OutboxHandlingException(
                            "SMTP_TIMEOUT",
                            "Failed with header Bearer eyJaaa.bbb.ccc",
                            false);
                });

        int processed1 = outboxCoordinator.processOnce(OutboxScope.PLATFORM, "worker-retry", 10, Duration.ofSeconds(30));
        assertThat(processed1).isEqualTo(1);
        assertThat(testOutboxHandler.transactionActiveDuringHandle()).containsExactly(false);

        OutboxRowState afterFirstFail = fetchPlatformRowState(retryableRowId);
        assertThat(afterFirstFail.state()).isEqualTo("FAILED");
        assertThat(afterFirstFail.attempts()).isEqualTo(1);
        assertThat(afterFirstFail.lastErrorCode()).isEqualTo("SMTP_TIMEOUT");
        assertThat(afterFirstFail.lastErrorSummary()).contains(SafeMetadataSanitizer.REDACTED);
        assertThat(afterFirstFail.lastErrorSummary()).doesNotContain("eyJaaa.bbb.ccc");
        assertThat(afterFirstFail.availableAt())
                .isEqualTo(Instant.parse("2026-11-29T10:00:05Z"));

        // Must NOT reclaim before backoff elapses.
        assertThat(outboxCoordinator.processOnce(OutboxScope.PLATFORM, "worker-retry", 10, Duration.ofSeconds(30)))
                .isZero();

        // Advance clock past backoff -> 2nd attempt fails -> maxAttempts(2) reached -> DEAD_LETTER.
        testClock.advance(Duration.ofSeconds(6));
        outboxCoordinator.processOnce(OutboxScope.PLATFORM, "worker-retry", 10, Duration.ofSeconds(30));

        OutboxRowState afterMaxAttempts = fetchPlatformRowState(retryableRowId);
        assertThat(afterMaxAttempts.state()).isEqualTo("DEAD_LETTER");
        assertThat(afterMaxAttempts.attempts()).isEqualTo(2);
        assertThat(afterMaxAttempts.deadLetteredAt()).isNotNull();

        // Terminal failure moves to DEAD_LETTER on attempt 1 even when maxAttempts > 1.
        UUID terminalRowId =
                txTemplate.execute(
                        status ->
                                outboxPublisher.enqueuePlatform(
                                        new PlatformOutboxEvent(
                                                UUID.randomUUID(),
                                                "Webhook",
                                                "hook-term",
                                                0L,
                                                "test.terminal",
                                                1,
                                                Map.of(),
                                                null,
                                                5)));
        testOutboxHandler.setBehavior(
                claim -> {
                    throw new OutboxHandlingException("INVALID_PAYLOAD", "Malformed target", true);
                });
        outboxCoordinator.processOnce(OutboxScope.PLATFORM, "worker-term", 10, Duration.ofSeconds(30));
        assertThat(fetchPlatformRowState(terminalRowId).state()).isEqualTo("DEAD_LETTER");

        // Lease expiry recovery and stale claim token fencing.
        UUID leaseRowId =
                txTemplate.execute(
                        status ->
                                outboxPublisher.enqueuePlatform(
                                        new PlatformOutboxEvent(
                                                UUID.randomUUID(),
                                                "Job",
                                                "job-lease",
                                                0L,
                                                "test.fencing",
                                                1,
                                                Map.of(),
                                                null,
                                                4)));

        List<OutboxClaim> claimsA =
                outboxCoordinator.claimBatch(
                        OutboxScope.PLATFORM, "worker-A", 1, Duration.ofSeconds(30));
        assertThat(claimsA).hasSize(1);
        OutboxClaim claimA = claimsA.getFirst();

        testClock.advance(Duration.ofSeconds(31));
        List<OutboxClaim> claimsB =
                outboxCoordinator.claimBatch(
                        OutboxScope.PLATFORM, "worker-B", 1, Duration.ofSeconds(30));
        assertThat(claimsB).hasSize(1);
        OutboxClaim claimB = claimsB.getFirst();
        assertThat(claimB.claimToken()).isNotEqualTo(claimA.claimToken());
        assertThat(claimB.attempts()).isEqualTo(2);

        // Stale worker A completes AFTER worker B reclaimed -> fenced and rejected.
        assertThat(outboxCoordinator.completePublished(claimA)).isFalse();
        assertThat(outboxCoordinator.recordFailure(claimA, "LATE", "late", true)).isFalse();
        assertThat(fetchPlatformRowState(leaseRowId).state()).isEqualTo("PROCESSING");

        // Active worker B completes cleanly.
        assertThat(outboxCoordinator.completePublished(claimB)).isTrue();
        OutboxRowState publishedState = fetchPlatformRowState(leaseRowId);
        assertThat(publishedState.state()).isEqualTo("PUBLISHED");
        assertThat(publishedState.publishedAt()).isNotNull();
    }

    @Test
    void notificationPublisherEnqueuesRedactedOutboxEventsAndEnforcesIdempotencyKey() {
        UUID tenantId = UUID.randomUUID();
        UUID stableEventId = UUID.randomUUID();
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);

        UUID rowId =
                txTemplate.execute(
                        status ->
                                notificationPublisher.publishTenantNotification(
                                        new NotificationRequest(
                                                tenantId,
                                                stableEventId,
                                                "User",
                                                "usr-99",
                                                "order.dispatched",
                                                "shopper:usr-99",
                                                Map.of(
                                                        "resetToken", "plain-token-123",
                                                        "userPin", "9876",
                                                        "cardNumber", "4111-xxxx",
                                                        "panNumber", "ABCDE1234F",
                                                        "store", "Kitroom",
                                                        "companyName", "Kitroom Pvt",
                                                        "shippingMethod", "EXPRESS_COURIER",
                                                        "orderNumber", "ORD-2026-0001"))));
        assertThat(rowId).isNotNull();

        String safePayload =
                jdbcClient
                        .sql("SELECT safe_payload::text FROM public.outbox_events WHERE id = :id")
                        .param("id", rowId)
                        .query(String.class)
                        .single();
        assertThat(safePayload).contains("Kitroom");
        assertThat(safePayload).contains("Kitroom Pvt");
        assertThat(safePayload).contains("EXPRESS_COURIER");
        assertThat(safePayload).contains("ORD-2026-0001");
        assertThat(safePayload).contains("shopper:usr-99");
        assertThat(safePayload).doesNotContain("plain-token-123");
        assertThat(safePayload).doesNotContain("9876");
        assertThat(safePayload).doesNotContain("4111-xxxx");
        assertThat(safePayload).doesNotContain("ABCDE1234F");
        assertThat(safePayload).contains(SafeMetadataSanitizer.REDACTED);

        assertThatThrownBy(
                        () ->
                                txTemplate.executeWithoutResult(
                                        status ->
                                                notificationPublisher.publishTenantNotification(
                                                        new NotificationRequest(
                                                                tenantId,
                                                                stableEventId,
                                                                "User",
                                                                "usr-99",
                                                                "order.dispatched",
                                                                "shopper:usr-99",
                                                                Map.of()))))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private OutboxRowState fetchPlatformRowState(UUID id) {
        return jdbcClient
                .sql(
                        """
                        SELECT state, attempts, available_at, last_error_code, last_error_summary, published_at, dead_lettered_at
                        FROM public.platform_outbox_events
                        WHERE id = :id
                        """)
                .param("id", id)
                .query(
                        (rs, rowNum) -> {
                            OffsetDateTime published = rs.getObject("published_at", OffsetDateTime.class);
                            OffsetDateTime dead = rs.getObject("dead_lettered_at", OffsetDateTime.class);
                            return new OutboxRowState(
                                    rs.getString("state"),
                                    rs.getInt("attempts"),
                                    rs.getObject("available_at", OffsetDateTime.class).toInstant(),
                                    rs.getString("last_error_code"),
                                    rs.getString("last_error_summary"),
                                    published == null ? null : published.toInstant(),
                                    dead == null ? null : dead.toInstant());
                        })
                .single();
    }

    private record OutboxRowState(
            String state,
            int attempts,
            Instant availableAt,
            String lastErrorCode,
            String lastErrorSummary,
            Instant publishedAt,
            Instant deadLetteredAt) {}

    @TestConfiguration
    static class TestSupportConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-11-29T10:00:00Z"));
        }

        @Bean
        ControllableOutboxHandler controllableOutboxHandler() {
            return new ControllableOutboxHandler();
        }
    }

    static class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void setInstant(Instant instant) {
            this.current.set(instant);
        }

        void advance(Duration delta) {
            this.current.updateAndGet(i -> i.plus(delta));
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

    static class ControllableOutboxHandler implements OutboxEventHandler {
        private final List<Boolean> txActiveFlags = new CopyOnWriteArrayList<>();
        private final AtomicReference<Consumer<OutboxClaim>> behavior =
                new AtomicReference<>(claim -> {});

        @Override
        public boolean supports(OutboxClaim claim) {
            return claim.eventType().startsWith("test.");
        }

        @Override
        public void handle(OutboxClaim claim) {
            txActiveFlags.add(TransactionSynchronizationManager.isActualTransactionActive());
            behavior.get().accept(claim);
        }

        void setBehavior(Consumer<OutboxClaim> nextBehavior) {
            this.behavior.set(nextBehavior);
        }

        List<Boolean> transactionActiveDuringHandle() {
            return new ArrayList<>(txActiveFlags);
        }

        void reset() {
            this.txActiveFlags.clear();
            this.behavior.set(claim -> {});
        }
    }
}
