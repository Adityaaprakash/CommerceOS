package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.identity.application.PlatformAdminProvisioner;
import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.platformops.internal.notification.NotificationIdentityPolicy;
import com.commerceos.platformops.internal.notification.NotificationOutcomeCertainty;
import com.commerceos.platformops.internal.notification.NotificationStatus;
import com.commerceos.platformops.internal.notification.NotificationTemplateKey;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.shared.notification.EmailDeliveryException;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailFailureClassification;
import com.commerceos.shared.notification.EmailProviderPort;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.ProvisionTenantCommand;
import com.commerceos.tenancy.application.TenantProvisioningService;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@Import(PlatformOutboxReplayIntegrationTest.ReplayTestConfig.class)
class PlatformOutboxReplayIntegrationTest extends AbstractAuthIntegrationTest {

    @DynamicPropertySource
    static void registerReplayProperties(DynamicPropertyRegistry registry) {
        registry.add("commerceos.notifications.sender.from-address", () -> "noreply@platform.commerceos.in");
        registry.add("commerceos.notifications.sender.from-name", () -> "CommerceOS Mailer");
        registry.add("commerceos.notifications.sender.verified", () -> "true");
    }

    @Autowired
    private PlatformAdminProvisioner platformAdminProvisioner;

    @Autowired
    private TenantProvisioningService provisioningService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private NotificationIdentityPolicy identityPolicy;

    @Autowired
    private ControllableEmailProvider emailProvider;

    @Autowired
    private RecordingAnalyticsHandler analyticsHandler;

    @BeforeEach
    void resetAllState() throws Exception {
        testClock.setInstant(Instant.parse("2026-12-15T10:00:00Z"));
        emailProvider.reset(testClock);
        analyticsHandler.clear();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void deadLetterReplayLifecyclePreservesHistoryExcludesPiiAndHandlesSecondFailure() throws Exception {
        UUID tenantA = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "dlq-a", "dlqalpha", "DLQ Alpha", "Asia/Kolkata", "support@alpha.example", "Alpha Ltd"))
                .tenantId();
        PlatformSession ops = stepUpPlatform(provisionAndEnrollPlatform("ops1@cos.test", "OpsStrong!2026", "Ops 1"));

        UUID orderId = seedConfirmedOrder(tenantA, "ORD-2026-88001", "customer.replay@example.org", 149900L);
        Instant initialDlqAt = testClock.instant().minusSeconds(120);
        UUID outboxId = insertOutboxRow(
                tenantA,
                "Order",
                orderId,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + orderId + "\",\"secretLeakCheck\":\"raw-payload-marker\"}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_TIMEOUT",
                initialDlqAt);
        UUID notifId = insertNotificationRow(
                tenantA,
                outboxId,
                orderId,
                "orders.confirmed.v1",
                "customer.replay@example.org",
                NotificationStatus.DEAD_LETTER,
                NotificationOutcomeCertainty.KNOWN_NOT_ACCEPTED,
                5,
                5,
                "SMTP_TIMEOUT",
                initialDlqAt);

        MvcResult listRes = mockMvc.perform(get("/api/v1/platform/operations/outbox")
                        .header("Origin", PLATFORM_ORIGIN)
                        .cookie(ops.cookie())
                        .param("state", "DEAD_LETTER")
                        .param("tenantId", tenantA.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.items[0].id").value(outboxId.toString()))
                .andReturn();
        assertThat(listRes.getResponse().getContentAsString())
                .doesNotContain("customer.replay@example.org")
                .doesNotContain("raw-payload-marker");

        // 1st replay schedules PENDING with 1 additional attempt; worker hits transient failure -> returns to
        // DEAD_LETTER.
        emailProvider.setBehavior(req -> {
            throw new EmailDeliveryException(EmailFailureClassification.RETRYABLE, "SMTP_503", "Relay down");
        });
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxId + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops.csrf())
                        .cookie(ops.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Transient SMTP outage resolved", "OPS-701", "NOTIFICATION", 1)))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.priorState").value("DEAD_LETTER"))
                .andExpect(jsonPath("$.scheduledState").value("PENDING"))
                .andExpect(jsonPath("$.replayCount").value(1));

        assertThat(outboxCoordinator.processTenantOnce(tenantA, "w-replay-1", 10, Duration.ofSeconds(30)))
                .isEqualTo(1);
        assertOutboxState(tenantA, outboxId, "DEAD_LETTER", 1, initialDlqAt);
        assertNotifState(tenantA, notifId, NotificationStatus.DEAD_LETTER);

        // 2nd replay succeeds -> PUBLISHED / ACCEPTED, preserving initial dead_lettered_at and 2 history rows.
        emailProvider.reset(testClock);
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxId + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops.csrf())
                        .cookie(ops.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Relay recovered after maintenance", "OPS-702", "NOTIFICATION", 2)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.replayCount").value(2));

        assertThat(outboxCoordinator.processTenantOnce(tenantA, "w-replay-2", 10, Duration.ofSeconds(30)))
                .isEqualTo(1);
        assertOutboxState(tenantA, outboxId, "PUBLISHED", 2, initialDlqAt);
        assertNotifState(tenantA, notifId, NotificationStatus.ACCEPTED);

        assertThat(emailProvider.captured()).hasSize(1);
        assertThat(emailProvider.captured().get(0).fromAddress()).isEqualTo("noreply@platform.commerceos.in");
        assertThat(emailProvider.captured().get(0).replyToAddress()).isEqualTo("support@alpha.example");

        mockMvc.perform(get("/api/v1/platform/operations/outbox/" + outboxId)
                        .header("Origin", PLATFORM_ORIGIN)
                        .cookie(ops.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outbox.replayCount").value(2))
                .andExpect(jsonPath("$.notification.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.replayHistory.length()").value(2));

        assertDualAuditEntries(tenantA, outboxId, 2);
    }

    @Test
    void replayRejectsIneligibleStatesPermanentErrorsMalformedPayloadsAndValidationErrors() throws Exception {
        UUID tenantA = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "rej-a", "rejalpha", "Reject Alpha", "Asia/Kolkata", "support@rej.example", "Rej"))
                .tenantId();
        UUID restrictedTenant = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "rej-r", "rejrestr", "Reject Restricted", "Asia/Kolkata", "support@res.example", "Res"))
                .tenantId();
        UUID suspendedTenant = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "rej-s", "rejsusp", "Reject Suspended", "Asia/Kolkata", "support@susp.example", "Susp"))
                .tenantId();
        setTenantStatus(restrictedTenant, "RESTRICTED");
        setTenantStatus(suspendedTenant, "SUSPENDED");

        PlatformSession ops =
                stepUpPlatform(provisionAndEnrollPlatform("ops-rej@cos.test", "OpsStrong!2026", "Ops Rej"));
        UUID orderId = seedConfirmedOrder(tenantA, "ORD-2026-88002", "rej@example.org", 120000L);
        UUID restOrderId = seedConfirmedOrder(restrictedTenant, "ORD-2026-88003", "res@example.org", 120000L);
        String validPayload = "{\"orderId\":\"" + orderId + "\"}";

        // Missing ID & validation errors
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + UUID.randomUUID() + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops.csrf())
                        .cookie(ops.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Valid operational reason", null, "NOTIFICATION", 2)))
                .andExpect(status().isNotFound());
        UUID acceptedDlq = insertOutboxWithNotif(
                tenantA,
                orderId,
                "orders.confirmed.v1",
                1,
                validPayload,
                "DEAD_LETTER",
                null,
                NotificationStatus.ACCEPTED,
                NotificationOutcomeCertainty.CONFIRMED_ACCEPTED);
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + acceptedDlq + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops.csrf())
                        .cookie(ops.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("bad", null, "NOTIFICATION", 2)))
                .andExpect(status().isUnprocessableContent());

        // All 409 conflict scenarios
        List<UUID> conflictIds = buildConflictOutboxIds(tenantA, suspendedTenant, orderId, acceptedDlq, validPayload);

        for (UUID conflictId : conflictIds) {
            mockMvc.perform(post("/api/v1/platform/operations/outbox/" + conflictId + "/replay")
                            .header("Origin", PLATFORM_ORIGIN)
                            .header("X-CSRF-Token", ops.csrf())
                            .cookie(ops.cookie())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(replayBody("Investigated and ready for replay", null, "NOTIFICATION", 2)))
                    .andExpect(status().isConflict());
        }

        // RESTRICTED tenant continuity remains eligible
        UUID restrictedOutbox = insertOutboxRow(
                restrictedTenant,
                "Order",
                restOrderId,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + restOrderId + "\"}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_503",
                testClock.instant());
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + restrictedOutbox + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops.csrf())
                        .cookie(ops.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody(
                                "Restricted tenant continuity notification replay", null, "NOTIFICATION", 2)))
                .andExpect(status().isAccepted());
    }

    private List<UUID> buildConflictOutboxIds(
            UUID tenantA, UUID suspendedTenant, UUID orderId, UUID acceptedDlq, String validPayload) {
        return List.of(
                acceptedDlq,
                insertOutboxRow(
                        tenantA,
                        "Order",
                        orderId,
                        "orders.confirmed.v1",
                        1,
                        validPayload,
                        "PUBLISHED",
                        1,
                        5,
                        null,
                        null),
                insertOutboxRow(
                        tenantA,
                        "Order",
                        orderId,
                        "orders.confirmed.v1",
                        1,
                        validPayload,
                        "PROCESSING",
                        1,
                        5,
                        null,
                        null),
                insertOutboxWithNotif(
                        tenantA,
                        orderId,
                        "orders.confirmed.v1",
                        1,
                        validPayload,
                        "DEAD_LETTER",
                        "SMTP_TIMEOUT",
                        NotificationStatus.AMBIGUOUS,
                        NotificationOutcomeCertainty.AMBIGUOUS),
                insertOutboxWithNotif(
                        tenantA,
                        orderId,
                        "orders.confirmed.v1",
                        1,
                        validPayload,
                        "DEAD_LETTER",
                        "INVALID_RECIPIENT_DOMAIN",
                        NotificationStatus.DEAD_LETTER,
                        NotificationOutcomeCertainty.KNOWN_NOT_ACCEPTED),
                insertOutboxRow(
                        tenantA,
                        "Order",
                        orderId,
                        "orders.unknown.v1",
                        1,
                        validPayload,
                        "DEAD_LETTER",
                        5,
                        5,
                        "NO_OUTBOX_HANDLER",
                        testClock.instant()),
                insertOutboxRow(
                        tenantA,
                        "Order",
                        orderId,
                        "orders.confirmed.v1",
                        2,
                        validPayload,
                        "DEAD_LETTER",
                        5,
                        5,
                        "SMTP_503",
                        testClock.instant()),
                insertOutboxRow(
                        tenantA,
                        "Order",
                        orderId,
                        "orders.confirmed.v1",
                        1,
                        "[]",
                        "DEAD_LETTER",
                        5,
                        5,
                        "SMTP_503",
                        testClock.instant()),
                insertPendingReplayedRow(tenantA, orderId, validPayload),
                insertOutboxRow(
                        suspendedTenant,
                        "Order",
                        UUID.randomUUID(),
                        "orders.confirmed.v1",
                        1,
                        validPayload,
                        "DEAD_LETTER",
                        5,
                        5,
                        "SMTP_503",
                        testClock.instant()));
    }

    @Test
    void authorizationBoundariesEnforceAudienceMfaStepUpCsrfAndTenantIsolation() throws Exception {
        UUID tenantA = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "auth-a", "authalpha", "Auth Alpha", "Asia/Kolkata", "a@example.com", "Auth A"))
                .tenantId();
        UUID tenantB = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "auth-b", "authbeta", "Auth Beta", "Asia/Kolkata", "b@example.com", "Auth B"))
                .tenantId();

        UUID orderA = seedConfirmedOrder(tenantA, "ORD-2026-88010", "a.shopper@example.org", 100000L);
        UUID orderB = seedConfirmedOrder(tenantB, "ORD-2026-88011", "b.shopper@example.org", 100000L);
        UUID outboxA = insertOutboxRow(
                tenantA,
                "Order",
                orderA,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + orderA + "\"}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_503",
                testClock.instant());
        UUID outboxB = insertOutboxRow(
                tenantB,
                "Order",
                orderB,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + orderB + "\"}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_503",
                testClock.instant());

        // Unauthenticated -> 401
        mockMvc.perform(get("/api/v1/platform/operations/outbox").header("Origin", PLATFORM_ORIGIN))
                .andExpect(status().isUnauthorized());

        // Merchant session -> 403 AUDIENCE_MISMATCH
        LoginResult merchant = registerAndVerifyMerchant("m@authalpha.test", "MerchStrong!2026", "Merchant Owner");
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxA + "/replay")
                        .header("Origin", MERCHANT_ORIGIN)
                        .header("X-CSRF-Token", merchant.csrfToken())
                        .cookie(merchant.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Unauthorized merchant replay attempt", null, "NOTIFICATION", 2)))
                .andExpect(status().isForbidden());

        // Unenrolled platform admin -> 403 MFA_ENROLL_REQUIRED
        platformAdminProvisioner.provisionPlatformAdmin("no-mfa@cos.test", "NoMfaStrong!2026", "No MFA");
        LoginResult unenrolled = login(PLATFORM_ORIGIN, "__Host-cos_platform", "no-mfa@cos.test", "NoMfaStrong!2026");
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxA + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", unenrolled.csrfToken())
                        .cookie(unenrolled.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Unenrolled MFA replay attempt", null, "NOTIFICATION", 2)))
                .andExpect(status().isForbidden());

        // Enrolled platform admin with expired step-up -> 403 MFA_STEP_UP_REQUIRED, and CSRF check
        PlatformSession enrolled =
                stepUpPlatform(provisionAndEnrollPlatform("ops-auth@cos.test", "OpsStrong!2026", "Ops"));
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxA + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", "invalid-csrf-token")
                        .cookie(enrolled.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Bad CSRF token check", null, "NOTIFICATION", 2)))
                .andExpect(status().isForbidden());

        testClock.advance(Duration.ofMinutes(11));
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxA + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", enrolled.csrf())
                        .cookie(enrolled.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Stale step-up replay attempt", null, "NOTIFICATION", 2)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MFA_STEP_UP_REQUIRED"));

        // Fresh step-up succeeds on Tenant A and leaves Tenant B untouched; app_runtime UPDATE/DELETE denied on history
        PlatformSession fresh = stepUpPlatform(enrolled);
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxA + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", fresh.csrf())
                        .cookie(fresh.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Authorized Tenant A replay", "OPS-799", "NOTIFICATION", 2)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.tenantId").value(tenantA.toString()));

        assertOutboxState(tenantB, outboxB, "DEAD_LETTER", 0, null);
        assertHistoryAppendOnlyForAppRuntime(tenantA);
    }

    @Test
    void concurrentReplayWorkerRaceAndAcceptedFinalizationStayConsistentOnPostgres() throws Exception {
        UUID tenantA = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "conc-a", "concalpha", "Conc Alpha", "Asia/Kolkata", "conc@example.com", "Conc A"))
                .tenantId();
        UUID orderId = seedConfirmedOrder(tenantA, "ORD-2026-88020", "conc.shopper@example.org", 150000L);
        UUID outboxId = insertOutboxRow(
                tenantA,
                "Order",
                orderId,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + orderId + "\"}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_503",
                testClock.instant());
        PlatformSession ops1 = stepUpPlatform(provisionAndEnrollPlatform("cops1@cos.test", "OpsStrong!2026", "C1"));
        PlatformSession ops2 = stepUpPlatform(provisionAndEnrollPlatform("cops2@cos.test", "OpsStrong!2026", "C2"));

        CountDownLatch barrier = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> r1 = pool.submit(() -> submitReplayAsync(barrier, ops1, outboxId, "Concurrent replay 1"));
            Future<Integer> r2 = pool.submit(() -> submitReplayAsync(barrier, ops2, outboxId, "Concurrent replay 2"));
            List<Integer> statuses = List.of(r1.get(15, TimeUnit.SECONDS), r2.get(15, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(202, 409);
        } finally {
            pool.shutdownNow();
        }
        assertHistoryCount(tenantA, outboxId, 1);

        // Deliver cleanly -> ACCEPTED, then race replay vs already-finalized state -> 409 and history stays 1
        assertThat(outboxCoordinator.processTenantOnce(tenantA, "w-conc", 10, Duration.ofSeconds(30)))
                .isEqualTo(1);
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxId + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops1.csrf())
                        .cookie(ops1.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Replay after ACCEPTED finalization", null, "NOTIFICATION", 2)))
                .andExpect(status().isConflict());
        assertHistoryCount(tenantA, outboxId, 1);
    }

    @Test
    void replayIsolatesTargetConsumerAndPreservesCommerceAndRollbackAtomicity() throws Exception {
        UUID tenantA = provisioningService
                .provisionTenant(new ProvisionTenantCommand(
                        "iso-a", "isoalpha", "Iso Alpha", "Asia/Kolkata", "iso@example.com", "Iso A"))
                .tenantId();
        UUID orderId = seedConfirmedOrder(tenantA, "ORD-2026-88030", "iso.shopper@example.org", 200000L);
        UUID outboxId = insertOutboxRow(
                tenantA,
                "Order",
                orderId,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + orderId + "\"}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_503",
                testClock.instant());
        PlatformSession ops =
                stepUpPlatform(provisionAndEnrollPlatform("ops-iso@cos.test", "OpsStrong!2026", "Ops Iso"));

        // Rollback atomicity: failed conflict does not leave partial replay history or audit rows.
        UUID nonDlq = insertOutboxRow(
                tenantA,
                "Order",
                orderId,
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + orderId + "\"}",
                "PUBLISHED",
                1,
                5,
                null,
                null);
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + nonDlq + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops.csrf())
                        .cookie(ops.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Should roll back or reject cleanly", null, "NOTIFICATION", 2)))
                .andExpect(status().isConflict());
        assertHistoryCount(tenantA, nonDlq, 0);

        // Multi-consumer isolation: targetConsumer = NOTIFICATION skips ANALYTICS handler & preserves commerce counts.
        mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxId + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops.csrf())
                        .cookie(ops.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody("Target only NOTIFICATION consumer", null, "NOTIFICATION", 2)))
                .andExpect(status().isAccepted());
        assertThat(outboxCoordinator.processTenantOnce(tenantA, "w-iso", 10, Duration.ofSeconds(30)))
                .isEqualTo(1);
        assertThat(emailProvider.captured()).hasSize(1);
        assertThat(analyticsHandler.handledEventIds()).isEmpty();
        assertCommerceRowsIntact(tenantA);
    }

    private int submitReplayAsync(CountDownLatch barrier, PlatformSession ops, UUID outboxId, String reason)
            throws Exception {
        barrier.countDown();
        barrier.await(5, TimeUnit.SECONDS);
        MvcResult res = mockMvc.perform(post("/api/v1/platform/operations/outbox/" + outboxId + "/replay")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", ops.csrf())
                        .cookie(ops.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(replayBody(reason, null, "NOTIFICATION", 2)))
                .andReturn();
        return res.getResponse().getStatus();
    }

    private String replayBody(String reason, String ticketRef, String targetConsumer, int additionalAttempts)
            throws Exception {
        var map = new java.util.LinkedHashMap<String, Object>();
        map.put("reason", reason);
        if (ticketRef != null) {
            map.put("ticketRef", ticketRef);
        }
        map.put("targetConsumer", targetConsumer);
        map.put("additionalAttempts", additionalAttempts);
        return jsonMapper.writeValueAsString(map);
    }

    private PlatformSession provisionAndEnrollPlatform(String email, String password, String displayName)
            throws Exception {
        platformAdminProvisioner.provisionPlatformAdmin(email, password, displayName);
        LoginResult login = login(PLATFORM_ORIGIN, "__Host-cos_platform", email, password);
        MvcResult initRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn();
        byte[] secret = decodeBase32(jsonMapper
                .readTree(initRes.getResponse().getContentAsString())
                .path("manualEntrySecret")
                .asString());
        String code = totpService.formatCodeForInstant(secret, testClock.instant());
        MvcResult confirmRes = mockMvc.perform(post("/api/v1/auth/mfa/enroll/confirm")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", login.csrfToken())
                        .cookie(login.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
                .andExpect(status().isOk())
                .andReturn();
        return new PlatformSession(
                confirmRes.getResponse().getCookie("__Host-cos_platform"),
                jsonMapper
                        .readTree(confirmRes.getResponse().getContentAsString())
                        .path("csrfToken")
                        .asString(),
                secret);
    }

    private PlatformSession stepUpPlatform(PlatformSession current) throws Exception {
        testClock.advance(Duration.ofSeconds(31));
        String code = totpService.formatCodeForInstant(current.secret(), testClock.instant());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/mfa/step-up")
                        .header("Origin", PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", current.csrf())
                        .cookie(current.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(Map.of("code", code))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = jsonMapper.readTree(res.getResponse().getContentAsString());
        return new PlatformSession(
                res.getResponse().getCookie("__Host-cos_platform"),
                json.path("csrfToken").asString(),
                current.secret());
    }

    private UUID insertOutboxWithNotif(
            UUID tenantId,
            UUID orderId,
            String evtType,
            int ver,
            String payload,
            String outboxState,
            String errCode,
            NotificationStatus notifStatus,
            NotificationOutcomeCertainty certainty) {
        Instant dlqAt = "DEAD_LETTER".equals(outboxState) ? testClock.instant() : null;
        UUID outboxId =
                insertOutboxRow(tenantId, "Order", orderId, evtType, ver, payload, outboxState, 5, 5, errCode, dlqAt);
        insertNotificationRow(
                tenantId, outboxId, null, evtType, "rej@example.org", notifStatus, certainty, 5, 5, errCode, dlqAt);
        return outboxId;
    }

    private UUID insertPendingReplayedRow(UUID tenantId, UUID orderId, String payload) {
        UUID id = insertOutboxRow(
                tenantId,
                "Order",
                orderId,
                "orders.confirmed.v1",
                1,
                payload,
                "PENDING",
                5,
                8,
                null,
                testClock.instant());
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.outbox_events SET replay_count = 1 WHERE tenant_id = :t AND id = :id")
                    .param("t", tenantId)
                    .param("id", id)
                    .update();
            return null;
        });
        return id;
    }

    private UUID insertOutboxRow(
            UUID tenantId,
            String aggType,
            UUID aggId,
            String evtType,
            int schemaVer,
            String payload,
            String state,
            int attempts,
            int maxAttempts,
            String errCode,
            Instant dlqAt) {
        UUID id = UUID.randomUUID();
        OffsetDateTime nowTs = testClock.instant().atOffset(ZoneOffset.UTC);
        OffsetDateTime dlqTs = dlqAt == null ? null : dlqAt.atOffset(ZoneOffset.UTC);
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.outbox_events (
                        id, tenant_id, event_id, aggregate_type, aggregate_id, aggregate_version,
                        type, schema_version, safe_payload, created_at, available_at, state,
                        attempts, max_attempts, last_error_code, last_error_summary, dead_lettered_at
                    ) VALUES (
                        :id, :tid, :eid, :aggType, :aggId, 1, :evtType, :ver, CAST(:payload AS jsonb),
                        :nowTs, :nowTs, :state, :attempts, :maxAttempts, :errCode, :errSummary, :dlqTs
                    )
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("eid", UUID.randomUUID())
                    .param("aggType", aggType)
                    .param("aggId", aggId.toString())
                    .param("evtType", evtType)
                    .param("ver", schemaVer)
                    .param("payload", payload)
                    .param("nowTs", nowTs)
                    .param("state", state)
                    .param("attempts", attempts)
                    .param("maxAttempts", maxAttempts)
                    .param("errCode", errCode)
                    .param("errSummary", errCode == null ? null : "Test failure")
                    .param("dlqTs", dlqTs)
                    .update();
            return null;
        });
        return id;
    }

    private UUID insertNotificationRow(
            UUID tenantId,
            UUID outboxId,
            UUID orderIdForDedup,
            String evtType,
            String recipientEmail,
            NotificationStatus status,
            NotificationOutcomeCertainty certainty,
            int attemptCount,
            int maxAttempts,
            String errCode,
            Instant dlqAt) {
        UUID id = UUID.randomUUID();
        UUID evtId = tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT event_id FROM public.outbox_events WHERE tenant_id = :t AND id = :id")
                        .param("t", tenantId)
                        .param("id", outboxId)
                        .query(UUID.class)
                        .single());
        var rcpt = identityPolicy.deriveEmailRecipient(tenantId, recipientEmail);
        String dedupKey = orderIdForDedup == null
                ? "dlq-" + id
                : identityPolicy.buildDedupKey(
                        NotificationTemplateKey.ORDER_CONFIRMED,
                        "ORDER",
                        orderIdForDedup.toString(),
                        rcpt.recipientRef());
        OffsetDateTime nowTs = testClock.instant().atOffset(ZoneOffset.UTC);
        OffsetDateTime dlqTs = dlqAt == null ? null : dlqAt.atOffset(ZoneOffset.UTC);
        OffsetDateTime accTs = status == NotificationStatus.ACCEPTED ? nowTs : null;
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.notification_logs (
                        id, tenant_id, event_id, source_outbox_id, event_type, schema_version, channel,
                        template_key, template_version, dedup_key, recipient_ref, recipient_hint, status,
                        attempt_count, max_attempts, outcome_certainty, last_error_code, accepted_at,
                        dead_lettered_at, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :eid, :outboxId, :evtType, 1, 'EMAIL', 'order.confirmed', 1, :dedup,
                        :rcptRef, :hint, :status, :att, :maxAtt, :cert, :errCode, :accTs, :dlqTs, :nowTs, :nowTs
                    )
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("eid", evtId)
                    .param("outboxId", outboxId)
                    .param("evtType", evtType)
                    .param("dedup", dedupKey)
                    .param("rcptRef", rcpt.recipientRef())
                    .param("hint", rcpt.maskedHint())
                    .param("status", status.name())
                    .param("att", attemptCount)
                    .param("maxAtt", maxAttempts)
                    .param("cert", certainty.name())
                    .param("errCode", errCode)
                    .param("accTs", accTs)
                    .param("dlqTs", dlqTs)
                    .param("nowTs", nowTs)
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedConfirmedOrder(UUID tenantId, String displayNum, String email, long amtPaise) {
        UUID orderId = UUID.randomUUID();
        UUID prodId = UUID.randomUUID();
        UUID varId = UUID.randomUUID();
        String contact = "{\"email\":\"" + email + "\",\"name\":\"Replay Shopper\"}";
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            jdbcClient
                    .sql(
                            "INSERT INTO public.products (id, tenant_id, title, slug, status, cod_allowed, published_at, version, created_at, updated_at) VALUES (:pid, :tid, 'Prod', :slug, 'PUBLISHED', false, now(), 1, now(), now())")
                    .param("pid", prodId)
                    .param("tid", tenantId)
                    .param("slug", "slug-" + prodId.toString().substring(0, 8))
                    .update();
            jdbcClient
                    .sql(
                            "INSERT INTO public.product_variants (id, tenant_id, product_id, sku, option_signature, price_paise, currency, active, weight_g, version, created_at, updated_at) VALUES (:vid, :tid, :pid, :sku, 'DEFAULT', :amt, 'INR', true, 100, 1, now(), now())")
                    .param("vid", varId)
                    .param("tid", tenantId)
                    .param("pid", prodId)
                    .param("sku", "SKU-" + varId.toString().substring(0, 8).toUpperCase(Locale.ROOT))
                    .param("amt", amtPaise)
                    .update();
            jdbcClient
                    .sql("""
                    INSERT INTO public.orders (
                        id, tenant_id, display_number, customer_id, quote_id, cart_id, payment_method,
                        contact_snapshot, address_snapshot, policy_snapshot, currency, subtotal_paise,
                        discount_paise, shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise,
                        cgst_paise, sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise,
                        status, version, created_at, updated_at
                    ) VALUES (
                        :oid, :tid, :num, NULL, NULL, NULL, 'PREPAID', CAST(:contact AS jsonb),
                        '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR', :amt, 0, 0, 0, 0, :amt,
                        0, 0, 0, 0, 0, :amt, 'CONFIRMED', 2, now(), now()
                    )
                    """)
                    .param("oid", orderId)
                    .param("tid", tenantId)
                    .param("num", displayNum)
                    .param("contact", contact)
                    .param("amt", amtPaise)
                    .update();
            return null;
        });
        return orderId;
    }

    private void setTenantStatus(UUID tenantId, String status) throws SQLException {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW);
                PreparedStatement ps = c.prepareStatement("UPDATE public.tenants SET status = ? WHERE id = ?")) {
            ps.setString(1, status);
            ps.setObject(2, tenantId);
            ps.executeUpdate();
        }
    }

    private void assertOutboxState(
            UUID tenantId, UUID outboxId, String expectedState, int expectedReplayCount, Instant expectedDlqAt) {
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            var row = jdbcClient
                    .sql(
                            "SELECT state, replay_count, dead_lettered_at FROM public.outbox_events WHERE tenant_id = :t AND id = :id")
                    .param("t", tenantId)
                    .param("id", outboxId)
                    .query()
                    .singleRow();
            assertThat(row.get("state")).isEqualTo(expectedState);
            assertThat(((Number) row.get("replay_count")).intValue()).isEqualTo(expectedReplayCount);
            if (expectedDlqAt != null) {
                assertThat(row.get("dead_lettered_at")).isNotNull();
            }
            return null;
        });
    }

    private void assertNotifState(UUID tenantId, UUID notifId, NotificationStatus expected) {
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            String status = jdbcClient
                    .sql("SELECT status FROM public.notification_logs WHERE tenant_id = :t AND id = :id")
                    .param("t", tenantId)
                    .param("id", notifId)
                    .query(String.class)
                    .single();
            assertThat(status).isEqualTo(expected.name());
            return null;
        });
    }

    private void assertHistoryCount(UUID tenantId, UUID outboxId, int expected) {
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Integer cnt = jdbcClient
                    .sql(
                            "SELECT count(*) FROM public.outbox_replay_history WHERE tenant_id = :t AND outbox_event_id = :id")
                    .param("t", tenantId)
                    .param("id", outboxId)
                    .query(Integer.class)
                    .single();
            assertThat(cnt).isEqualTo(expected);
            return null;
        });
    }

    private void assertDualAuditEntries(UUID tenantId, UUID outboxId, int expectedCount) throws SQLException {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "migration_owner", MIGRATION_PW)) {
            int platCount = countAudit(c, "platform_audit_logs", outboxId);
            assertThat(platCount).isEqualTo(expectedCount);
        }
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Integer tenantCnt = jdbcClient
                    .sql(
                            "SELECT count(*) FROM public.audit_logs WHERE tenant_id = :t AND resource = :res AND action = 'OUTBOX_REPLAY_SCHEDULED'")
                    .param("t", tenantId)
                    .param("res", "outbox_event:" + outboxId)
                    .query(Integer.class)
                    .single();
            assertThat(tenantCnt).isEqualTo(expectedCount);
            return null;
        });
    }

    private static int countAudit(Connection c, String table, UUID outboxId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM public." + table
                + " WHERE resource = ? AND action = 'OUTBOX_REPLAY_SCHEDULED'")) {
            ps.setString(1, "outbox_event:" + outboxId);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private void assertHistoryAppendOnlyForAppRuntime(UUID tenantId) throws SQLException {
        try (Connection appConn = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "app_runtime", RUNTIME_PW)) {
            appConn.setAutoCommit(false);
            try (PreparedStatement setTenant =
                    appConn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
            }
            assertThatThrownBy(() -> {
                        try (var st = appConn.createStatement()) {
                            st.executeUpdate("UPDATE public.outbox_replay_history SET reason = 'mutated'");
                        }
                    })
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
            try (PreparedStatement setTenant =
                    appConn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                setTenant.setString(1, tenantId.toString());
                setTenant.execute();
            }
            assertThatThrownBy(() -> {
                        try (var st = appConn.createStatement()) {
                            st.executeUpdate("DELETE FROM public.outbox_replay_history");
                        }
                    })
                    .isInstanceOf(SQLException.class);
            appConn.rollback();
        }
    }

    private void assertCommerceRowsIntact(UUID tenantId) {
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.orders WHERE tenant_id = :t")
                            .param("t", tenantId)
                            .query(Integer.class)
                            .single())
                    .isEqualTo(1);
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.payment_transactions WHERE tenant_id = :t")
                            .param("t", tenantId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            assertThat(jdbcClient
                            .sql("SELECT count(*) FROM public.invoices WHERE tenant_id = :t")
                            .param("t", tenantId)
                            .query(Integer.class)
                            .single())
                    .isZero();
            return null;
        });
    }

    private static byte[] decodeBase32(String base32) {
        String clean = base32.replace("=", "").toUpperCase(Locale.ROOT);
        int buffer = 0;
        int bitsLeft = 0;
        byte[] out = new byte[(clean.length() * 5) / 8];
        int idx = 0;
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        for (int i = 0; i < clean.length(); i++) {
            buffer = (buffer << 5) | alphabet.indexOf(clean.charAt(i));
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out[idx++] = (byte) ((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out;
    }

    private record PlatformSession(Cookie cookie, String csrf, byte[] secret) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class ReplayTestConfig {

        @Bean
        @Primary
        ControllableEmailProvider replayEmailProvider(MutableTestClock clock) {
            return new ControllableEmailProvider(clock);
        }

        @Bean
        RecordingAnalyticsHandler analyticsReplayTestHandler() {
            return new RecordingAnalyticsHandler();
        }
    }

    static final class RecordingAnalyticsHandler implements OutboxEventHandler {
        private final List<UUID> eventIds = new CopyOnWriteArrayList<>();

        @Override
        public boolean supports(OutboxClaim claim) {
            return "orders.confirmed.v1".equals(claim.eventType());
        }

        @Override
        public void handle(OutboxClaim claim) {
            eventIds.add(claim.eventId());
        }

        @Override
        public String consumerGroup() {
            return "ANALYTICS";
        }

        List<UUID> handledEventIds() {
            return new ArrayList<>(eventIds);
        }

        void clear() {
            eventIds.clear();
        }
    }

    static final class ControllableEmailProvider implements EmailProviderPort {
        private final CopyOnWriteArrayList<EmailDispatchRequest> captured = new CopyOnWriteArrayList<>();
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
            return Optional.empty();
        }

        void setBehavior(Function<EmailDispatchRequest, EmailDispatchResult> fn) {
            behavior.set(fn);
        }

        List<EmailDispatchRequest> captured() {
            return List.copyOf(captured);
        }

        void reset(Clock clock) {
            captured.clear();
            counter.set(0);
            behavior.set(req ->
                    new EmailDispatchResult("msg-" + counter.incrementAndGet(), "test-smtp", clock.instant(), true));
        }
    }
}
