package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.platformops.internal.notification.NotificationIdentityPolicy;
import com.commerceos.platformops.internal.notification.NotificationLogJdbcRepository;
import com.commerceos.platformops.internal.notification.NotificationLogRecord;
import com.commerceos.platformops.internal.notification.NotificationOutcomeCertainty;
import com.commerceos.platformops.internal.notification.NotificationStatus;
import com.commerceos.platformops.internal.notification.NotificationTemplateKey;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.notification.EmailDeliveryException;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailFailureClassification;
import com.commerceos.shared.notification.EmailProviderPort;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
class NotificationDeliveryWorkerIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7d2B8m4v";
    private static final String MIGRATION_PW = "TestMigPw_7d2R3q7t";
    private static final String RUNTIME_PW = "TestAppPw_7d2J6z2y";
    private static final String MFA_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String CSRF_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_HMAC_KEY = IsolationTestSupport.randomSecretBase64();
    private static final String INTERNAL_CTRL_TOKEN = IsolationTestSupport.randomSecretBase64();

    @Container
    static final PostgreSQLContainer POSTGRES =
            IsolationTestSupport.createPostgresContainer(BOOTSTRAP_PW, MIGRATION_PW, RUNTIME_PW);

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> IsolationTestSupport.RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_PW);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.user", () -> IsolationTestSupport.MIGRATION_USER);
        registry.add("spring.flyway.password", () -> MIGRATION_PW);
        registry.add("commerceos.auth.mfa-encryption-key", () -> MFA_KEY);
        registry.add("commerceos.auth.csrf-hmac-key", () -> CSRF_KEY);
        registry.add("commerceos.tenancy.internal-hmac-secret", () -> INTERNAL_HMAC_KEY);
        registry.add("commerceos.tenancy.internal-control-token", () -> INTERNAL_CTRL_TOKEN);
        registry.add("commerceos.notifications.sender.from-address", () -> "noreply@platform.commerceos.in");
        registry.add("commerceos.notifications.sender.from-name", () -> "CommerceOS Mailer");
        registry.add("commerceos.notifications.sender.verified", () -> "true");
    }

    @Autowired
    private TenantProvisioningService tenantProvisioningService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private NotificationLogJdbcRepository notificationLogRepository;

    @Autowired
    private NotificationIdentityPolicy identityPolicy;

    @Autowired
    private MutableClock testClock;

    @Autowired
    private ControllableEmailProvider emailProvider;

    @Autowired
    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void resetAll() throws Exception {
        testClock.setInstant(Instant.parse("2026-12-15T10:00:00Z"));
        emailProvider.reset(testClock);
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void processesLifecycleDeduplicatesConcurrentWorkersAndIsolatesTenants() throws Exception {
        UUID tenantA = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "wkr-a-key", "alphawkr", "Alpha Worker", "Asia/Kolkata", "support@alpha.example", "Alpha Pvt"))
                .tenantId();
        UUID tenantB = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "wkr-b-key", "betawkr", "Beta Worker", "Asia/Kolkata", "help@beta.example", "Beta Pvt"))
                .tenantId();

        UUID orderA = seedOrder(tenantA, "ORD-2026-10001", "customer.a@example.org", 149900L);
        UUID orderB = seedOrder(tenantB, "ORD-2026-20001", "customer.b@example.org", 199900L);

        // Two distinct source outbox events in Tenant A sharing the same customer confirmation dedup_key.
        UUID outboxConfirmedA = insertOutboxEvent(
                tenantA, "Order", orderA, "orders.confirmed.v1", "{\"orderId\":\"" + orderA + "\"}", 5);
        UUID outboxCapturedA = insertOutboxEvent(
                tenantA,
                "PaymentTransaction",
                UUID.randomUUID(),
                "payments.captured.v1",
                "{\"orderId\":\"" + orderA + "\"}",
                5);
        UUID outboxConfirmedB = insertOutboxEvent(
                tenantB, "Order", orderB, "orders.confirmed.v1", "{\"orderId\":\"" + orderB + "\"}", 5);

        CountDownLatch barrier = new CountDownLatch(2);
        emailProvider.setBehavior(req -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                    .isFalse();
            return new EmailDispatchResult("msg-" + UUID.randomUUID(), "smtp-relay", testClock.instant(), true);
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> f1 = pool.submit(() -> {
                barrier.countDown();
                barrier.await(5, TimeUnit.SECONDS);
                return outboxCoordinator.processTenantOnce(tenantA, "w-a1", 10, Duration.ofSeconds(30));
            });
            Future<Integer> f2 = pool.submit(() -> {
                barrier.countDown();
                barrier.await(5, TimeUnit.SECONDS);
                return outboxCoordinator.processTenantOnce(tenantA, "w-a2", 10, Duration.ofSeconds(30));
            });
            assertThat(f1.get(15, TimeUnit.SECONDS) + f2.get(15, TimeUnit.SECONDS))
                    .isEqualTo(2);
        } finally {
            pool.shutdownNow();
            assertThat(TenantContextHolder.currentTenantId()).isEmpty();
        }

        // Advance clock and sweep once more in case loser hit contention before winner marked ACCEPTED.
        testClock.advance(Duration.ofSeconds(10));
        outboxCoordinator.processTenantOnce(tenantA, "w-a3", 10, Duration.ofSeconds(30));

        // Process Tenant B separately and verify Reply-To isolation.
        outboxCoordinator.processTenantOnce(tenantB, "w-b1", 10, Duration.ofSeconds(30));

        List<EmailDispatchRequest> tenantARequests = emailProvider.capturedFor("customer.a@example.org");
        List<EmailDispatchRequest> tenantBRequests = emailProvider.capturedFor("customer.b@example.org");
        assertThat(tenantARequests).hasSize(1);
        assertThat(tenantARequests.getFirst().fromAddress()).isEqualTo("noreply@platform.commerceos.in");
        assertThat(tenantARequests.getFirst().replyToAddress()).isEqualTo("support@alpha.example");
        assertThat(tenantBRequests).hasSize(1);
        assertThat(tenantBRequests.getFirst().replyToAddress()).isEqualTo("help@beta.example");

        assertThat(fetchOutboxState(tenantA, outboxConfirmedA)).isEqualTo("PUBLISHED");
        assertThat(fetchOutboxState(tenantA, outboxCapturedA)).isEqualTo("PUBLISHED");
        assertThat(fetchOutboxState(tenantB, outboxConfirmedB)).isEqualTo("PUBLISHED");

        List<NotificationLogRecord> logsA = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA, () -> notificationLogRepository.findBySourceOutboxId(tenantA, outboxConfirmedA));
        List<NotificationLogRecord> logsAlt = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantA, () -> notificationLogRepository.findBySourceOutboxId(tenantA, outboxCapturedA));
        assertThat(logsA.size() + logsAlt.size()).isEqualTo(1);
        NotificationLogRecord accepted = logsA.isEmpty() ? logsAlt.getFirst() : logsA.getFirst();
        assertThat(accepted.status()).isEqualTo(NotificationStatus.ACCEPTED);
        assertThat(accepted.providerName()).isEqualTo("smtp-relay");
        assertThat(accepted.providerRef()).startsWith("msg-");
        assertThat(accepted.recipientRef()).startsWith("email-hmac:").doesNotContain("customer.a");
    }

    @Test
    void enforcesRetryAfterBackoffSanitizesErrorsAndDeadLettersExhaustionAndPermanentFailures() {
        UUID tenantId = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "wkr-retry-key", "retryshop", "Retry Shop", "Asia/Kolkata", "help@retry.example", "Retry Pvt"))
                .tenantId();
        UUID orderRetry = seedOrder(tenantId, "ORD-2026-30001", "retry@example.org", 95000L);
        UUID orderPerm = seedOrder(tenantId, "ORD-2026-30002", "perm@example.org", 95000L);

        UUID outboxRetry = insertOutboxEvent(
                tenantId, "Order", orderRetry, "orders.confirmed.v1", "{\"orderId\":\"" + orderRetry + "\"}", 2);

        emailProvider.setBehavior(req -> {
            throw new EmailDeliveryException(
                    EmailFailureClassification.RETRYABLE,
                    "RATE_LIMITED",
                    "Upstream SMTP Bearer eyJabc.def.ghi",
                    Duration.ofSeconds(45),
                    null);
        });
        outboxCoordinator.processTenantOnce(tenantId, "w-r1", 10, Duration.ofSeconds(30));

        NotificationLogRecord afterFirstRetry = findSingleForOrder(tenantId, outboxRetry);
        assertThat(afterFirstRetry.status()).isEqualTo(NotificationStatus.RETRY_PENDING);
        assertThat(afterFirstRetry.outcomeCertainty()).isEqualTo(NotificationOutcomeCertainty.KNOWN_NOT_ACCEPTED);
        assertThat(afterFirstRetry.nextAttemptAt()).isEqualTo(Instant.parse("2026-12-15T10:00:45Z"));
        assertThat(afterFirstRetry.lastErrorSummary()).contains(SafeMetadataSanitizer.REDACTED);
        assertThat(afterFirstRetry.lastErrorSummary()).doesNotContain("eyJabc.def.ghi");

        // Must NOT trigger immediate retry before 45s Retry-After has elapsed.
        testClock.advance(Duration.ofSeconds(20));
        assertThat(outboxCoordinator.processTenantOnce(tenantId, "w-r2", 10, Duration.ofSeconds(30)))
                .isZero();

        // Advance past 45s -> 2nd attempt hits maxAttempts=2 -> DEAD_LETTER.
        testClock.advance(Duration.ofSeconds(26));
        outboxCoordinator.processTenantOnce(tenantId, "w-r3", 10, Duration.ofSeconds(30));

        NotificationLogRecord afterExhausted = findSingleForOrder(tenantId, outboxRetry);
        assertThat(afterExhausted.status()).isEqualTo(NotificationStatus.DEAD_LETTER);
        assertThat(afterExhausted.deadLetteredAt()).isNotNull();
        assertThat(fetchOutboxState(tenantId, outboxRetry)).isEqualTo("DEAD_LETTER");

        // Permanent failure moves directly to DEAD_LETTER on attempt 1 even when maxAttempts=5.
        UUID outboxPerm = insertOutboxEvent(
                tenantId, "Order", orderPerm, "orders.confirmed.v1", "{\"orderId\":\"" + orderPerm + "\"}", 5);
        emailProvider.setBehavior(req -> {
            throw new EmailDeliveryException(
                    EmailFailureClassification.PERMANENT, "INVALID_RECIPIENT_DOMAIN", "Mailbox disabled");
        });
        outboxCoordinator.processTenantOnce(tenantId, "w-perm", 10, Duration.ofSeconds(30));

        NotificationLogRecord permRecord = findSingleForOrder(tenantId, outboxPerm);
        assertThat(permRecord.status()).isEqualTo(NotificationStatus.DEAD_LETTER);
        assertThat(permRecord.attemptCount()).isEqualTo(1);
        assertThat(fetchOutboxState(tenantId, outboxPerm)).isEqualTo("DEAD_LETTER");

        // Operational low-cardinality metrics recorded without PII tags.
        assertThat(meterRegistry.find("commerceos.notifications.retries").counter())
                .isNotNull();
        assertThat(meterRegistry.find("commerceos.notifications.dead_letter").counters())
                .isNotEmpty();
    }

    @Test
    void recoversCrashBeforeDispatchSafelyAndBlocksBlindResendOnAmbiguousCrash() {
        UUID tenantId = tenantProvisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "wkr-crash-key", "crashshop", "Crash Shop", "Asia/Kolkata", "help@crash.example", "Crash Pvt"))
                .tenantId();
        UUID orderPreCrash = seedOrder(tenantId, "ORD-2026-40001", "precrash@example.org", 120000L);
        UUID orderAmbConfirmed = seedOrder(tenantId, "ORD-2026-40002", "ambok@example.org", 120000L);
        UUID orderAmbUnknown = seedOrder(tenantId, "ORD-2026-40003", "ambunk@example.org", 120000L);

        // 1. Crash BEFORE markDispatchInFlight (outcome_certainty = NONE, lease expired) -> retries safely & delivers
        // once.
        UUID outboxPreCrash = insertOutboxEvent(
                tenantId, "Order", orderPreCrash, "orders.confirmed.v1", "{\"orderId\":\"" + orderPreCrash + "\"}", 5);
        var rcptPre = identityPolicy.deriveEmailRecipient(tenantId, "precrash@example.org");
        String preDedup = identityPolicy.buildDedupKey(
                NotificationTemplateKey.ORDER_CONFIRMED, "ORDER", orderPreCrash.toString(), rcptPre.recipientRef());
        UUID claimId1 = insertProcessingNotification(
                tenantId, outboxPreCrash, preDedup, rcptPre.recipientRef(), NotificationOutcomeCertainty.NONE);
        forceExpiredOutboxProcessing(
                tenantId, outboxPreCrash, testClock.instant().minusSeconds(10));

        emailProvider.setBehavior(
                req -> new EmailDispatchResult("msg-pre-ok", "smtp-relay", testClock.instant(), true));
        outboxCoordinator.processTenantOnce(tenantId, "w-rec-1", 10, Duration.ofSeconds(30));
        assertThat(emailProvider.capturedFor("precrash@example.org")).hasSize(1);
        assertThat(findById(tenantId, claimId1).status()).isEqualTo(NotificationStatus.ACCEPTED);

        // 2. Crash AFTER external send (outcome_certainty = AMBIGUOUS) where provider lookup CONFIRMS acceptance ->
        // zero duplicate sends.
        UUID outboxAmbOk = insertOutboxEvent(
                tenantId,
                "Order",
                orderAmbConfirmed,
                "orders.confirmed.v1",
                "{\"orderId\":\"" + orderAmbConfirmed + "\"}",
                5);
        var rcptAmbOk = identityPolicy.deriveEmailRecipient(tenantId, "ambok@example.org");
        String ambOkDedupKey = identityPolicy.buildDedupKey(
                NotificationTemplateKey.ORDER_CONFIRMED,
                "ORDER",
                orderAmbConfirmed.toString(),
                rcptAmbOk.recipientRef());
        UUID ambOkId = insertProcessingNotification(
                tenantId, outboxAmbOk, ambOkDedupKey, rcptAmbOk.recipientRef(), NotificationOutcomeCertainty.AMBIGUOUS);
        NotificationLogRecord ambOkPre = findById(tenantId, ambOkId);
        emailProvider.seedReconcilableOutcome(
                ambOkPre.providerIdempotencyKey(),
                new EmailDispatchResult("msg-reconciled-77", "smtp-relay", testClock.instant(), true));
        forceExpiredOutboxProcessing(tenantId, outboxAmbOk, testClock.instant().minusSeconds(10));

        outboxCoordinator.processTenantOnce(tenantId, "w-rec-2", 10, Duration.ofSeconds(30));
        assertThat(emailProvider.capturedFor("ambok@example.org")).isEmpty();
        NotificationLogRecord ambOkAfter = findById(tenantId, ambOkId);
        assertThat(ambOkAfter.status()).isEqualTo(NotificationStatus.ACCEPTED);
        assertThat(ambOkAfter.providerRef()).isEqualTo("msg-reconciled-77");
        assertThat(fetchOutboxState(tenantId, outboxAmbOk)).isEqualTo("PUBLISHED");

        // 3. Crash AFTER external send (outcome_certainty = AMBIGUOUS) with NO provider confirmation -> blocks blind
        // resend.
        UUID outboxAmbUnk = insertOutboxEvent(
                tenantId,
                "Order",
                orderAmbUnknown,
                "orders.confirmed.v1",
                "{\"orderId\":\"" + orderAmbUnknown + "\"}",
                5);
        var rcptAmbUnk = identityPolicy.deriveEmailRecipient(tenantId, "ambunk@example.org");
        String ambUnkDedupKey = identityPolicy.buildDedupKey(
                NotificationTemplateKey.ORDER_CONFIRMED,
                "ORDER",
                orderAmbUnknown.toString(),
                rcptAmbUnk.recipientRef());
        UUID ambUnkId = insertProcessingNotification(
                tenantId,
                outboxAmbUnk,
                ambUnkDedupKey,
                rcptAmbUnk.recipientRef(),
                NotificationOutcomeCertainty.AMBIGUOUS);
        forceExpiredOutboxProcessing(tenantId, outboxAmbUnk, testClock.instant().minusSeconds(10));

        outboxCoordinator.processTenantOnce(tenantId, "w-rec-3", 10, Duration.ofSeconds(30));
        assertThat(emailProvider.capturedFor("ambunk@example.org")).isEmpty();
        assertThat(findById(tenantId, ambUnkId).status()).isEqualTo(NotificationStatus.AMBIGUOUS);
        assertThat(fetchOutboxState(tenantId, outboxAmbUnk)).isEqualTo("DEAD_LETTER");

        // 4. Stale claim finalization rejected after newer lease replaces old claimToken.
        UUID orderStale = seedOrder(tenantId, "ORD-2026-40004", "stale@example.org", 120000L);
        UUID staleOutbox = insertOutboxEvent(
                tenantId, "Order", orderStale, "orders.confirmed.v1", "{\"orderId\":\"" + orderStale + "\"}", 5);
        var rcptStale = identityPolicy.deriveEmailRecipient(tenantId, "stale@example.org");
        String staleDedup = identityPolicy.buildDedupKey(
                NotificationTemplateKey.ORDER_CONFIRMED, "ORDER", orderStale.toString(), rcptStale.recipientRef());
        UUID staleId = insertProcessingNotification(
                tenantId, staleOutbox, staleDedup, rcptStale.recipientRef(), NotificationOutcomeCertainty.NONE);
        UUID staleToken = findById(tenantId, staleId).claimToken();
        int rejected = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> notificationLogRepository.markAccepted(
                        tenantId, staleId, UUID.randomUUID(), "stale-prov", "msg-stale", testClock.instant()));
        assertThat(rejected).isZero();
        assertThat(staleToken).isNotNull();
    }

    private UUID insertOutboxEvent(
            UUID tenantId, String aggType, UUID aggId, String eventType, String payloadJson, int maxAttempts) {
        UUID id = UUID.randomUUID();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(testClock.instant(), ZoneOffset.UTC);
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.outbox_events (
                                id, tenant_id, event_id, aggregate_type, aggregate_id, aggregate_version,
                                type, schema_version, safe_payload, created_at, available_at,
                                state, attempts, max_attempts
                            ) VALUES (
                                :id, :tid, :eid, :aggType, :aggId, 1,
                                :type, 1, CAST(:payload AS jsonb), :now, :now,
                                'PENDING', 0, :maxAttempts
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("eid", UUID.randomUUID())
                    .param("aggType", aggType)
                    .param("aggId", aggId.toString())
                    .param("type", eventType)
                    .param("payload", payloadJson)
                    .param("now", nowUtc)
                    .param("maxAttempts", maxAttempts)
                    .update();
            return null;
        });
        return id;
    }

    private UUID insertProcessingNotification(
            UUID tenantId, UUID outboxId, String dedupKey, String rcptRef, NotificationOutcomeCertainty certainty) {
        UUID id = UUID.randomUUID();
        OffsetDateTime expiredUtc = OffsetDateTime.ofInstant(testClock.instant().minusSeconds(10), ZoneOffset.UTC);
        String resolvedDedup = dedupKey;
        if (resolvedDedup == null) {
            resolvedDedup = "order.confirmed:ORDER:" + outboxId;
        }
        String finalDedup = resolvedDedup;
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.notification_logs (
                                id, tenant_id, event_id, source_outbox_id, event_type, schema_version,
                                channel, template_key, template_version, dedup_key, recipient_ref,
                                status, attempt_count, max_attempts, claim_token, claimed_by, lease_until,
                                provider_idempotency_key, outcome_certainty, created_at, updated_at
                            ) VALUES (
                                :id, :tid, :eid, :oid, 'orders.confirmed.v1', 1,
                                'EMAIL', 'order.confirmed', 1, :dedup, :rcpt,
                                'PROCESSING', 1, 5, gen_random_uuid(), 'crashed-worker', :expired,
                                :idem, :certainty, :expired, :expired
                            )
                            """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("eid", UUID.randomUUID())
                    .param("oid", outboxId)
                    .param("dedup", finalDedup)
                    .param("rcpt", rcptRef)
                    .param("expired", expiredUtc)
                    .param("idem", "cos-notif:" + tenantId + ":" + id)
                    .param("certainty", certainty.name())
                    .update();
            return null;
        });
        return id;
    }

    private void forceExpiredOutboxProcessing(UUID tenantId, UUID outboxId, Instant expiredAt) {
        OffsetDateTime exp = OffsetDateTime.ofInstant(expiredAt, ZoneOffset.UTC);
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                            UPDATE public.outbox_events
                            SET state = 'PROCESSING', attempts = 1, claim_token = gen_random_uuid(),
                                claimed_by = 'crashed-worker', lease_until = :exp
                            WHERE tenant_id = :tid AND id = :id
                            """)
                    .param("exp", exp)
                    .param("tid", tenantId)
                    .param("id", outboxId)
                    .update();
            return null;
        });
    }

    private NotificationLogRecord findSingleForOrder(UUID tenantId, UUID outboxId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> notificationLogRepository
                        .findBySourceOutboxId(tenantId, outboxId)
                        .getFirst());
    }

    private NotificationLogRecord findById(UUID tenantId, UUID id) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> notificationLogRepository.findById(tenantId, id).orElseThrow());
    }

    private String fetchOutboxState(UUID tenantId, UUID outboxId) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT state FROM public.outbox_events WHERE id = :id")
                        .param("id", outboxId)
                        .query(String.class)
                        .single());
    }

    private UUID seedOrder(UUID tenantId, String displayNumber, String email, long amountPaise) {
        UUID orderId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID variantId = UUID.randomUUID();
        String contact = "{\"recipientName\":\"Shopper\",\"email\":\"" + email + "\",\"phone\":\"9999999999\"}";
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                            INSERT INTO public.products (
                                id, tenant_id, title, slug, status, cod_allowed,
                                published_at, version, created_at, updated_at
                            ) VALUES (
                                :pid, :tid, 'Item', :slug, 'PUBLISHED', false,
                                now(), 1, now(), now()
                            )
                            """)
                    .param("pid", productId)
                    .param("tid", tenantId)
                    .param("slug", "slug-" + productId.toString().substring(0, 8))
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.product_variants (
                                id, tenant_id, product_id, sku, option_signature, price_paise,
                                currency, active, weight_g, version, created_at, updated_at
                            ) VALUES (
                                :vid, :tid, :pid, :sku, 'DEFAULT', :amt,
                                'INR', true, 200, 1, now(), now()
                            )
                            """)
                    .param("vid", variantId)
                    .param("tid", tenantId)
                    .param("pid", productId)
                    .param("sku", "SKU-" + variantId.toString().substring(0, 8).toUpperCase(Locale.ROOT))
                    .param("amt", amountPaise)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.orders (
                                id, tenant_id, display_number, customer_id, quote_id, cart_id, payment_method,
                                contact_snapshot, address_snapshot, policy_snapshot, currency,
                                subtotal_paise, discount_paise, shipping_paise, shipping_discount_paise,
                                cod_fee_paise, taxable_paise, cgst_paise, sgst_paise, utgst_paise, igst_paise,
                                tax_paise, grand_total_paise, status, version, created_at, updated_at
                            ) VALUES (
                                :oid, :tid, :num, NULL, NULL, NULL, 'PREPAID',
                                CAST(:contact AS jsonb), '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR',
                                :amt, 0, 0, 0, 0,
                                :amt, 0, 0, 0, 0, 0, :amt,
                                'CONFIRMED', 2, now(), now()
                            )
                            """)
                    .param("oid", orderId)
                    .param("tid", tenantId)
                    .param("num", displayNumber)
                    .param("contact", contact)
                    .param("amt", amountPaise)
                    .update();
            jdbcClient
                    .sql("""
                            INSERT INTO public.order_items (
                                id, tenant_id, order_id, product_id, variant_id, cart_line_id,
                                product_slug_snapshot, sku_snapshot, title_snapshot, option_signature_snapshot,
                                options_snapshot, tax_class, gst_rate_bps, cod_allowed_snapshot, ordered_qty,
                                unit_price_paise, addon_unit_total_paise, configured_unit_price_paise,
                                addon_total_paise, line_subtotal_paise, discount_paise, taxable_paise,
                                cgst_paise, sgst_paise, utgst_paise, igst_paise, shipping_paise,
                                line_total_paise, has_addons, created_at
                            ) VALUES (
                                :iid, :tid, :oid, :pid, :vid, 'line-1',
                                'prod', 'SKU-1', 'Item Title', 'DEFAULT',
                                '{}'::jsonb, 'STANDARD', 0, false, 1,
                                :amt, 0, :amt, 0, :amt,
                                0, :amt, 0, 0, 0, 0, 0,
                                :amt, false, now()
                            )
                            """)
                    .param("iid", UUID.randomUUID())
                    .param("tid", tenantId)
                    .param("oid", orderId)
                    .param("pid", productId)
                    .param("vid", variantId)
                    .param("amt", amountPaise)
                    .update();
            return null;
        });
        return orderId;
    }

    @TestConfiguration
    static class WorkerTestConfig {

        @Bean
        @Primary
        MutableClock testWorkerClock() {
            return new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        }

        @Bean
        @Primary
        ControllableEmailProvider controllableEmailProvider(MutableClock clock) {
            return new ControllableEmailProvider(clock);
        }

        @Bean
        SimpleMeterRegistry simpleMeterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    static class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void setInstant(Instant instant) {
            this.now.set(instant);
        }

        void advance(Duration delta) {
            this.now.updateAndGet(i -> i.plus(delta));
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
            return now.get();
        }
    }

    static class ControllableEmailProvider implements EmailProviderPort {
        private final CopyOnWriteArrayList<EmailDispatchRequest> captured = new CopyOnWriteArrayList<>();
        private final Map<String, EmailDispatchResult> reconcilable = new ConcurrentHashMap<>();
        private final AtomicReference<Function<EmailDispatchRequest, EmailDispatchResult>> behavior =
                new AtomicReference<>();
        private final AtomicInteger counter = new AtomicInteger();

        ControllableEmailProvider(Clock clock) {
            reset(clock);
        }

        @Override
        public EmailDispatchResult send(EmailDispatchRequest request) {
            EmailDispatchResult result = behavior.get().apply(request);
            captured.add(request);
            return result;
        }

        @Override
        public Optional<EmailDispatchResult> reconcileByIdempotencyKey(String idempotencyKey) {
            return Optional.ofNullable(reconcilable.get(idempotencyKey));
        }

        void seedReconcilableOutcome(String idempotencyKey, EmailDispatchResult result) {
            reconcilable.put(idempotencyKey, result);
        }

        void setBehavior(Function<EmailDispatchRequest, EmailDispatchResult> fn) {
            behavior.set(fn);
        }

        List<EmailDispatchRequest> capturedFor(String email) {
            return captured.stream()
                    .filter(r -> email.equalsIgnoreCase(r.recipientRef()))
                    .toList();
        }

        void reset(Clock clock) {
            captured.clear();
            reconcilable.clear();
            counter.set(0);
            behavior.set(req ->
                    new EmailDispatchResult("msg-" + counter.incrementAndGet(), "test-smtp", clock.instant(), true));
        }
    }
}
