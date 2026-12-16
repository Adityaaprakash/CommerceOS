package com.commerceos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.isolation.TenantIsolationSuite;
import com.commerceos.isolation.TenantIsolationSuite.DualTenantScenario;
import com.commerceos.isolation.TenantIsolationSuite.PlatformSessionFixture;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.ReplayOutboxRequest;
import com.commerceos.platformops.application.PlatformOutboxReplayService;
import com.commerceos.platformops.internal.outbox.OutboxCoordinator;
import com.commerceos.platformops.internal.retention.NotificationAndOutboxRetentionService;
import com.commerceos.platformops.internal.retention.RetentionCoordinator;
import com.commerceos.platformops.internal.retention.RetentionCoordinator.RetentionCycleOutcome;
import com.commerceos.platformops.internal.retention.RetentionProperties;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailDispatchResult;
import com.commerceos.shared.notification.EmailProviderPort;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(classes = CommerceOsApplication.class)
@ActiveProfiles("test")
@Import({
    IsolationTestSupport.HarnessBeansConfig.class,
    TenantIsolationSuite.Config.class,
    NotificationOutboxPiiRedactionIntegrationTest.RedactionTestConfig.class
})
class NotificationOutboxPiiRedactionIntegrationTest {

    private static final String BOOTSTRAP_PW = "TestBootPw_7d5B8m4v";
    private static final String MIGRATION_PW = "TestMigPw_7d5R3q7t";
    private static final String RUNTIME_PW = "TestAppPw_7d5J6z2y";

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
        registry.add("commerceos.payments.master-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.shipping.master-encryption-key", IsolationTestSupport::randomSecretBase64);
        registry.add("commerceos.notifications.sender.from-address", () -> "noreply@platform.commerceos.in");
        registry.add("commerceos.notifications.sender.from-name", () -> "CommerceOS Mailer");
        registry.add("commerceos.notifications.sender.verified", () -> "true");
    }

    @Autowired
    private TenantIsolationSuite suite;

    @Autowired
    private RetentionCoordinator retentionCoordinator;

    @Autowired
    private NotificationAndOutboxRetentionService retentionService;

    @Autowired
    private RetentionProperties retentionProperties;

    @Autowired
    private OutboxCoordinator outboxCoordinator;

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private PlatformOutboxReplayService replayService;

    @Autowired
    private TenantTransactionExecutor tenantTxExecutor;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private StubEmailProvider emailProvider;

    @BeforeEach
    void resetAll() throws Exception {
        suite.resetTransientHarnessState(Instant.parse("2026-12-16T12:00:00Z"));
        emailProvider.reset();
        IsolationTestSupport.resetAllPhase1And2Tables(POSTGRES.getJdbcUrl(), MIGRATION_PW);
    }

    @Test
    void thirtyDayRedactionScrubsSettledNotificationLogsPreservesProtectionAndSurvivesDeduplication() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("notif.ret@commerceos.test");
        UUID tenantA = s.kitroom().tenantId();
        Instant now = suite.clock().instant();
        Instant cutoff = now.minus(retentionProperties.notificationPiiRetention());

        UUID ord1 = seedOrder(tenantA, "ORD-2026-91001", "asha.pii@kitroom.in", "Asha Rao", "CONFIRMED", null);
        UUID ord2 = seedOrder(tenantA, "ORD-2026-91002", "bobby@kitroom.in", "Bobby Sen", "CONFIRMED", null);
        UUID ord3 = seedOrder(tenantA, "ORD-2026-91003", "cara@kitroom.in", "Cara Roy", "CONFIRMED", null);

        // Live worker delivers ACCEPTED notification for ord1 30d+5s in the past via test clock.
        suite.clock().setInstant(cutoff.minusSeconds(5));
        UUID evt1 = UUID.randomUUID();
        UUID out1 = enqueueEvent(
                tenantA,
                evt1,
                "Order",
                ord1.toString(),
                "orders.confirmed.v1",
                1,
                Map.of("orderId", ord1.toString(), "grandTotalPaise", 10000L));
        assertThat(processTenantOutbox(tenantA, "w-7d5")).isEqualTo(1);
        suite.clock().setInstant(now);
        assertThat(emailProvider.sentRequests()).hasSize(1);
        UUID accLogId = findNotifIdByOutbox(tenantA, out1);
        String originalDedup = readNotifString(tenantA, accLogId, "dedup_key");
        String originalRef = readNotifString(tenantA, accLogId, "recipient_ref");
        String originalProvRef = readNotifString(tenantA, accLogId, "provider_ref");

        // Exact boundary (preserved), active PENDING/PROCESSING/AMBIGUOUS (preserved), and replayable DLQ (preserved).
        UUID exactLog = seedNotificationLog(tenantA, null, ord2, "ACCEPTED", "CONFIRMED_ACCEPTED", cutoff, null);
        UUID pendLog = seedNotificationLog(tenantA, null, ord2, "PENDING", "NONE", cutoff.minusSeconds(60), null);
        UUID ambigLog =
                seedNotificationLog(tenantA, null, ord2, "AMBIGUOUS", "AMBIGUOUS", cutoff.minusSeconds(60), null);

        UUID dlqReplayOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "Order",
                ord2.toString(),
                "orders.confirmed.v1",
                1,
                Map.of("orderId", ord2.toString()));
        UUID dlqReplayLog = seedNotificationLog(
                tenantA, dlqReplayOut, ord2, "DEAD_LETTER", "KNOWN_NOT_ACCEPTED", cutoff.minusSeconds(60), "SMTP_503");
        markOutboxState(tenantA, dlqReplayOut, "DEAD_LETTER", "SMTP_503", cutoff.minusSeconds(60));

        // Non-replayable DLQ >30d IS redacted while preserving last_error_code.
        UUID dlqPermOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "Order",
                ord3.toString(),
                "orders.confirmed.v1",
                1,
                Map.of("orderId", ord3.toString()));
        UUID dlqPermLog = seedNotificationLog(
                tenantA,
                dlqPermOut,
                ord3,
                "DEAD_LETTER",
                "KNOWN_NOT_ACCEPTED",
                cutoff.minusSeconds(60),
                "INVALID_RECIPIENT_DOMAIN");
        markOutboxState(tenantA, dlqPermOut, "DEAD_LETTER", "INVALID_RECIPIENT_DOMAIN", cutoff.minusSeconds(60));

        RetentionCycleOutcome outcome = retentionCoordinator.runBoundedCycle();
        assertThat(outcome.executed()).isTrue();
        assertThat(outcome.notificationsRedacted()).isEqualTo(2);

        // Eligible ACCEPTED & permanent DLQ scrubbed; immutable refs & dedup_key intact; trigger prevents tampering.
        assertThat(readNotifString(tenantA, accLogId, "recipient_hint")).isNull();
        assertThat(readNotifString(tenantA, accLogId, "last_error_summary")).isNull();
        assertThat(readNotifString(tenantA, accLogId, "pii_redaction_policy"))
                .isEqualTo("NOTIFICATION_PII_30D_REDACTED");
        assertThat(readNotifString(tenantA, accLogId, "dedup_key")).isEqualTo(originalDedup);
        assertThat(readNotifString(tenantA, accLogId, "recipient_ref")).isEqualTo(originalRef);
        assertThat(readNotifString(tenantA, accLogId, "provider_ref")).isEqualTo(originalProvRef);

        assertThat(readNotifString(tenantA, dlqPermLog, "recipient_hint")).isNull();
        assertThat(readNotifString(tenantA, dlqPermLog, "last_error_summary")).isNull();
        assertThat(readNotifString(tenantA, dlqPermLog, "last_error_code")).isEqualTo("INVALID_RECIPIENT_DOMAIN");

        assertThat(readNotifString(tenantA, exactLog, "pii_redaction_policy")).isNull();
        assertThat(readNotifString(tenantA, pendLog, "pii_redaction_policy")).isNull();
        assertThat(readNotifString(tenantA, ambigLog, "pii_redaction_policy")).isNull();
        assertThat(readNotifString(tenantA, dlqReplayLog, "pii_redaction_policy"))
                .isNull();

        // Immutability trigger blocks status/ref tampering or re-updating already redacted ACCEPTED row.
        assertThatThrownBy(() -> suite.executeInTrustedTenantTx(tenantA, () -> {
                    jdbcClient
                            .sql(
                                    "UPDATE public.notification_logs SET status = 'PENDING' WHERE tenant_id = :t AND id = :id")
                            .param("t", tenantA)
                            .param("id", accLogId)
                            .update();
                    return null;
                }))
                .isInstanceOf(RuntimeException.class);

        // Idempotent second run.
        RetentionCycleOutcome repeat = retentionCoordinator.runBoundedCycle();
        assertThat(repeat.notificationsRedacted()).isZero();

        // Duplicate capture event for same order after redaction MUST NOT resend email.
        enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "PaymentTransaction",
                UUID.randomUUID().toString(),
                "payments.captured.v1",
                1,
                Map.of("orderId", ord1.toString(), "amountPaise", 10000L));
        processTenantOutbox(tenantA, "w-7d5");
        assertThat(emailProvider.sentRequests()).hasSize(1);
    }

    @Test
    void outboxAllowlistRedactionAndPostRedactionReplayPreserveSafeFlowAndRejectUnsafeReplay() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("outbox.ret@commerceos.test");
        PlatformSessionFixture ops =
                suite.provisionPlatformOperator("ops.ret7d5@commerceos.test", "OpsRet7d5!Strong", "Ops 7D5");
        UUID tenantA = s.kitroom().tenantId();
        Instant now = suite.clock().instant();
        Instant cutoff = now.minus(retentionProperties.outboxPiiRetention());

        UUID ord1 = seedOrder(tenantA, "ORD-2026-91010", "replay@kitroom.in", "Replay Buyer", "CONFIRMED", null);
        UUID ord2 = seedOrder(tenantA, "ORD-2026-91011", "acc@kitroom.in", "Accepted Buyer", "CONFIRMED", null);

        // 1. Supported PUBLISHED outbox event with injected PII fields + independent low-stock consumer + unknown
        // schema.
        UUID shipId = UUID.randomUUID();
        UUID dirtyPubOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "SHIPMENT",
                shipId.toString(),
                "fulfilment.shipment.dispatched.v1",
                1,
                Map.of(
                        "shipmentId", shipId.toString(),
                        "orderId", ord1.toString(),
                        "carrier", "Delhivery",
                        "trackingNumber", "DLV-99",
                        "email", "leak@kitroom.in",
                        "signedUrl", "https://minio.local/doc?X-Amz-Signature=leak",
                        "reason", "Call 9999999999"));
        UUID lowStockOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "InventoryItem",
                UUID.randomUUID().toString(),
                "inventory.low_stock.v1",
                1,
                Map.of(
                        "inventoryId",
                        UUID.randomUUID().toString(),
                        "available",
                        2,
                        "threshold",
                        5,
                        "extraSecret",
                        "should-be-dropped"));
        UUID unknownOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "UnknownAgg",
                "u1",
                "custom.unknown.event.v9",
                1,
                Map.of("email", "unknown-pii@kitroom.in", "orderId", ord1.toString()));

        markOutboxState(tenantA, dirtyPubOut, "PUBLISHED", null, cutoff.minusSeconds(10));
        markOutboxState(tenantA, lowStockOut, "PUBLISHED", null, cutoff.minusSeconds(10));
        markOutboxState(tenantA, unknownOut, "DEAD_LETTER", "NO_OUTBOX_HANDLER", cutoff.minusSeconds(10));

        // 2. Allowlist-redacted DLQ event with valid orderId + retryable error remains replayable; accepted remains
        // blocked.
        suite.clock().setInstant(cutoff.minusSeconds(20));
        UUID accOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "Order",
                ord2.toString(),
                "orders.confirmed.v1",
                1,
                Map.of("orderId", ord2.toString(), "grandTotalPaise", 10000L));
        assertThat(processTenantOutbox(tenantA, "w-acc")).isEqualTo(1);
        suite.clock().setInstant(now);

        UUID redactedDlqOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "Order",
                ord1.toString(),
                "orders.confirmed.v1",
                1,
                Map.of("orderId", ord1.toString(), "grandTotalPaise", 10000L, "email", "dlq-leak@kitroom.in"));
        markOutboxState(tenantA, redactedDlqOut, "DEAD_LETTER", "SMTP_503", now.minusSeconds(120));
        seedNotificationLog(
                tenantA, redactedDlqOut, ord1, "DEAD_LETTER", "KNOWN_NOT_ACCEPTED", now.minusSeconds(120), "SMTP_503");

        RetentionCycleOutcome outcome = retentionCoordinator.runBoundedCycle();
        assertThat(outcome.outboxEventsRedacted()).isEqualTo(4); // dirtyPubOut, lowStockOut, unknownOut, accOut

        JsonNode cleanShip = readOutboxPayload(tenantA, dirtyPubOut);
        assertThat(cleanShip.path("carrier").asString()).isEqualTo("Delhivery");
        assertThat(cleanShip.path("trackingNumber").asString()).isEqualTo("DLV-99");
        assertThat(cleanShip.has("email")).isFalse();
        assertThat(cleanShip.has("signedUrl")).isFalse();
        assertThat(cleanShip.has("reason")).isFalse();

        JsonNode cleanUnknown = readOutboxPayload(tenantA, unknownOut);
        assertThat(cleanUnknown.path("_redacted").asBoolean()).isTrue();
        assertThat(readOutboxString(tenantA, unknownOut, "pii_redaction_policy"))
                .isEqualTo("OUTBOX_UNSUPPORTED_SCHEMA_REDACTED");

        // Replay unknown redacted DLQ -> 409 Conflict; replay redacted ACCEPTED notification outbox -> 409 Conflict!
        PlatformSessionFixture stepOps = suite.stepUpPlatform(ops);
        performPlatformReplay(stepOps, unknownOut, "Attempt unknown schema replay", "ALL")
                .andExpect(status().isConflict());

        // Inspect API response exposes zero PII.
        String detailJson = suite.mockMvc()
                .perform(get("/api/v1/platform/operations/outbox/" + unknownOut)
                        .header("Origin", TenantIsolationSuite.PLATFORM_ORIGIN)
                        .cookie(stepOps.sessionCookie()))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(detailJson).doesNotContain("unknown-pii@kitroom.in");

        performPlatformReplay(stepOps, accOut, "Attempt duplicate accepted replay", "NOTIFICATION")
                .andExpect(status().isConflict());

        // Redact allowlisted DLQ (e.g., manual retention window match) -> replay still works once via live Order
        // lookup!
        String cleanDlqPayload =
                jsonMapper.writeValueAsString(Map.of("orderId", ord1.toString(), "grandTotalPaise", 10000L));
        suite.executeInTrustedTenantTx(tenantA, () -> {
            jdbcClient
                    .sql("UPDATE public.outbox_events SET safe_payload = CAST(:p AS jsonb), "
                            + "pii_redacted_at = :ts, pii_redaction_policy = 'OUTBOX_ALLOWLIST_30D_REDACTED' "
                            + "WHERE id = :id")
                    .param("p", cleanDlqPayload)
                    .param("ts", utc(now))
                    .param("id", redactedDlqOut)
                    .update();
            return null;
        });

        int beforeReplayedCount = emailProvider.sentRequests().size();
        performPlatformReplay(stepOps, redactedDlqOut, "Safe replay after allowlist redaction", "NOTIFICATION")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.scheduledState").value("PENDING"));
        processTenantOutbox(tenantA, "w-replay");
        assertThat(emailProvider.sentRequests()).hasSize(beforeReplayedCount + 1);
        assertThat(readOutboxString(tenantA, redactedDlqOut, "state")).isEqualTo("PUBLISHED");
    }

    private org.springframework.test.web.servlet.ResultActions performPlatformReplay(
            PlatformSessionFixture stepOps, UUID outboxId, String reason, String targetConsumer) throws Exception {
        return suite.mockMvc()
                .perform(post("/api/v1/platform/operations/outbox/" + outboxId + "/replay")
                        .header("Origin", TenantIsolationSuite.PLATFORM_ORIGIN)
                        .header("X-CSRF-Token", stepOps.csrfToken())
                        .cookie(stepOps.sessionCookie())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("reason", reason, "targetConsumer", targetConsumer))));
    }

    private void forceDeadLetterNotification(UUID tenantId, UUID outboxId, UUID notifId, Instant ts) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.outbox_events SET state = 'DEAD_LETTER', dead_lettered_at = :ts, "
                            + "last_error_code = 'SMTP_503', last_error_summary = 'SMTP timeout' WHERE id = :id")
                    .param("ts", utc(ts))
                    .param("id", outboxId)
                    .update();
            jdbcClient
                    .sql(
                            "UPDATE public.notification_logs SET status = 'DEAD_LETTER', outcome_certainty = 'KNOWN_NOT_ACCEPTED', "
                                    + "accepted_at = NULL, provider_ref = NULL, dead_lettered_at = :ts, last_error_code = 'SMTP_503' "
                                    + "WHERE id = :id")
                    .param("ts", utc(ts))
                    .param("id", notifId)
                    .update();
            return null;
        });
    }

    @Test
    void customerPrivacyErasureRedactsNotificationAndOutboxWithoutBreakingFinancialsOrReintroducingPii()
            throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("dpdp.notif@kitroom.in");
        UUID tenantA = s.kitroom().tenantId();
        UUID customerId = suite.executeInTrustedTenantTx(
                tenantA,
                () -> jdbcClient
                        .sql("SELECT id FROM public.customers WHERE tenant_id = :t AND shopper_identity_id = :sid")
                        .param("t", tenantA)
                        .param("sid", s.kitroomShopper().userId())
                        .query(UUID.class)
                        .single());
        UUID ordId =
                seedOrder(tenantA, "ORD-2026-91020", "dpdp.notif@kitroom.in", "DPDP User", "CONFIRMED", customerId);

        // Deliver one notification & leave a second retryable DLQ event for the same customer.
        UUID pubOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "Order",
                ordId.toString(),
                "orders.confirmed.v1",
                1,
                Map.of("orderId", ordId.toString(), "email", "dpdp.notif@kitroom.in"));
        processTenantOutbox(tenantA, "w-dpdp");
        UUID notifId = findNotifIdByOutbox(tenantA, pubOut);
        assertThat(readNotifString(tenantA, notifId, "recipient_hint")).isEqualTo("d***@kitroom.in");

        UUID dlqOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "Shipment",
                ordId.toString(),
                "fulfilment.shipment.dispatched.v1",
                1,
                Map.of("shipmentId", UUID.randomUUID().toString(), "orderId", ordId.toString(), "carrier", "DTDC"));
        markOutboxState(
                tenantA,
                dlqOut,
                "DEAD_LETTER",
                "SMTP_503",
                suite.clock().instant().minusSeconds(60));

        // Shopper submits DELETE request and merchant completes DPDP erasure.
        var submitRes = suite.mockMvc()
                .perform(suite.signedStorefrontPost(
                        s.kitroom(),
                        "/api/v1/account/privacy-requests",
                        s.kitroomShopper(),
                        Map.of("type", "DELETE", "operationKey", "op-dpdp-7d5")))
                .andExpect(status().isCreated())
                .andReturn();
        UUID deleteId = UUID.fromString(jsonMapper
                .readTree(submitRes.getResponse().getContentAsString())
                .path("id")
                .asString());
        var owner = suite.stepUpMerchant(s.kitroomOwner());
        suite.mockMvc()
                .perform(post("/api/v1/merchant/privacy-requests/" + deleteId + "/process")
                        .header("Origin", TenantIsolationSuite.MERCHANT_ORIGIN)
                        .header("X-Tenant-Id", tenantA.toString())
                        .header("X-CSRF-Token", owner.csrfToken())
                        .cookie(owner.sessionCookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(
                                Map.of("action", "COMPLETE", "decisionReason", "Approved DPDP deletion"))))
                .andExpect(status().isOk());

        // Both ACCEPTED notification log and outbox rows scrubbed cleanly; financial order total stays 10000.
        assertThat(readNotifString(tenantA, notifId, "recipient_hint")).isNull();
        assertThat(readNotifString(tenantA, notifId, "status")).isEqualTo("ACCEPTED");
        assertThat(readNotifString(tenantA, notifId, "pii_redaction_policy"))
                .isEqualTo("NOTIFICATION_PRIVACY_ERASURE_REDACTED");
        assertThat(readOutboxString(tenantA, pubOut, "pii_redaction_policy"))
                .isEqualTo("OUTBOX_PRIVACY_ERASURE_REDACTED");
        assertThat(readOutboxPayload(tenantA, pubOut).has("email")).isFalse();
        assertThat(readOutboxString(tenantA, dlqOut, "replay_blocked_reason")).isEqualTo("CUSTOMER_ANONYMIZED");
        assertThat(readOrderTotal(tenantA, ordId)).isEqualTo(10000L);

        // Attempting platform replay after customer erasure must fail cleanly with 409 Conflict.
        PlatformSessionFixture ops =
                suite.provisionPlatformOperator("ops.dpdp@commerceos.test", "OpsDpdp!2026Strong", "Ops DPDP");
        assertThatThrownBy(() -> replayService.scheduleReplay(
                        platformActor(ops),
                        dlqOut,
                        new ReplayOutboxRequest("Attempt erased customer replay", null, "NOTIFICATION", 2)))
                .isInstanceOf(CommerceOsException.class);

        // Privacy completion outbox event acknowledged cleanly with requesterRefHash redacted on retention run.
        processTenantOutbox(tenantA, "w-priv-ack");
        assertThat(emailProvider.sentRequests()).hasSize(1);
    }

    @Test
    void concurrentRedactionWorkerReplayIsolationAndRollbackPreserveDatabaseInvariants() throws Exception {
        DualTenantScenario s = suite.provisionDualTenantScenario("conc.ret7d5@commerceos.test");
        UUID tenantA = s.kitroom().tenantId();
        UUID tenantB = s.loomcraft().tenantId();
        Instant now = suite.clock().instant();
        Instant cutoff = now.minus(retentionProperties.outboxPiiRetention());

        UUID ordA = seedOrder(tenantA, "ORD-2026-91030", "conc.a@kitroom.in", "Buyer A", "CONFIRMED", null);
        UUID ordB = seedOrder(tenantB, "ORD-2026-91031", "conc.b@loomcraft.in", "Buyer B", "CONFIRMED", null);

        // Seed 6 expired published outbox + notification rows in Tenant A and 2 in Tenant B.
        for (int i = 0; i < 6; i++) {
            UUID out = enqueueEvent(
                    tenantA,
                    UUID.randomUUID(),
                    "Order",
                    ordA.toString(),
                    "orders.confirmed.v1",
                    1,
                    Map.of("orderId", ordA.toString(), "email", "conc.a@kitroom.in"));
            markOutboxState(tenantA, out, "PUBLISHED", null, cutoff.minusSeconds(60 + i));
            seedNotificationLog(tenantA, out, ordA, "DEV_NOOP", "NONE", cutoff.minusSeconds(60 + i), null);
        }
        UUID outB = enqueueEvent(
                tenantB,
                UUID.randomUUID(),
                "Order",
                ordB.toString(),
                "orders.confirmed.v1",
                1,
                Map.of("orderId", ordB.toString(), "email", "conc.b@loomcraft.in"));
        markOutboxState(tenantB, outB, "PUBLISHED", null, cutoff.minusSeconds(60));
        UUID logB = seedNotificationLog(tenantB, outB, ordB, "DEV_NOOP", "NONE", cutoff.minusSeconds(60), null);

        // Active PROCESSING claim must never be corrupted by concurrent redaction.
        UUID procOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "Order",
                ordA.toString(),
                "orders.confirmed.v1",
                1,
                Map.of("orderId", ordA.toString(), "email", "active@kitroom.in"));
        suite.executeInTrustedTenantTx(tenantA, () -> {
            jdbcClient
                    .sql("UPDATE public.outbox_events SET state = 'PROCESSING', claim_token = gen_random_uuid(), "
                            + "claimed_by = 'w-active', lease_until = :lease, created_at = :oldTs WHERE id = :id")
                    .param("lease", utc(now.plusSeconds(300)))
                    .param("oldTs", utc(cutoff.minusSeconds(120)))
                    .param("id", procOut)
                    .update();
            return null;
        });

        // Concurrent redaction workers across Tenant A & cross-tenant isolation in Tenant B.
        List<Callable<Integer>> concurrentJobs = List.of(
                () -> retentionService.redactExpiredNotificationLogs(
                        tenantA, now, retentionProperties.notificationPiiRetention(), 10),
                () -> retentionService.redactExpiredNotificationLogs(
                        tenantA, now, retentionProperties.notificationPiiRetention(), 10),
                () -> retentionService.redactExpiredOutboxEvents(
                        tenantA, now, retentionProperties.outboxPiiRetention(), 10),
                () -> retentionService.redactExpiredOutboxEvents(
                        tenantA, now, retentionProperties.outboxPiiRetention(), 10),
                () -> retentionService.redactExpiredOutboxEvents(
                        tenantB, now, retentionProperties.outboxPiiRetention(), 10));
        List<Integer> counts = suite.runConcurrently(concurrentJobs, Duration.ofSeconds(15));
        assertThat(counts.get(0) + counts.get(1)).isEqualTo(6);
        assertThat(counts.get(2) + counts.get(3)).isEqualTo(6);
        assertThat(counts.get(4)).isEqualTo(1);
        assertThat(readOutboxString(tenantA, procOut, "pii_redaction_policy")).isNull();
        assertThat(readNotifString(tenantB, logB, "pii_redaction_policy")).isNull();

        // Replay vs concurrent redaction on a non-permanent DLQ event stays race-free and auditable.
        PlatformSessionFixture ops =
                suite.provisionPlatformOperator("ops.conc7d5@commerceos.test", "OpsConc7d5!Strong", "Ops Conc");
        UUID raceDlqOut = enqueueEvent(
                tenantA,
                UUID.randomUUID(),
                "Order",
                ordA.toString(),
                "orders.confirmed.v1",
                1,
                Map.of("orderId", ordA.toString(), "email", "race@kitroom.in"));
        markOutboxState(tenantA, raceDlqOut, "DEAD_LETTER", "SMTP_503", cutoff.minusSeconds(60));
        UUID raceDlqLog = seedNotificationLog(
                tenantA, raceDlqOut, ordA, "DEAD_LETTER", "KNOWN_NOT_ACCEPTED", cutoff.minusSeconds(60), "SMTP_503");
        List<Callable<Integer>> replayVsRedact = List.of(
                () -> retentionService.redactExpiredNotificationLogs(
                        tenantA, now, retentionProperties.notificationPiiRetention(), 10),
                () -> retentionService.redactExpiredOutboxEvents(
                        tenantA, now, retentionProperties.outboxPiiRetention(), 10),
                () -> {
                    replayService.scheduleReplay(
                            platformActor(ops),
                            raceDlqOut,
                            new ReplayOutboxRequest("Concurrent replay vs redact", null, "NOTIFICATION", 2));
                    return 1;
                });
        List<Integer> raceRes = suite.runConcurrently(replayVsRedact, Duration.ofSeconds(15));
        assertThat(raceRes.get(2)).isEqualTo(1);
        assertThat(readOutboxString(tenantA, raceDlqOut, "state")).isEqualTo("PENDING");
        assertThat(readNotifString(tenantA, raceDlqLog, "status")).isEqualTo("PENDING");

        // Rollback verification: throwing inside customer erasure TX leaves logB completely unredacted.
        assertThatThrownBy(() -> tenantTxExecutor.executeInTenantTransaction(tenantB, () -> {
                    var res = retentionService.redactForCustomerPrivacyErasure(
                            tenantB, UUID.randomUUID(), List.of(ordB), now);
                    assertThat(res.notificationLogsRedacted()).isEqualTo(1);
                    throw new IllegalStateException("Simulated rollback");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(readNotifString(tenantB, logB, "recipient_hint")).isEqualTo("u***@kitroom.in");
        assertThat(readNotifString(tenantB, logB, "pii_redaction_policy")).isNull();

        // Cross-tenant RLS & runtime privilege enforcement: app_runtime has zero DELETE on notification/outbox tables.
        try (Connection conn =
                DriverManager.getConnection(POSTGRES.getJdbcUrl(), IsolationTestSupport.RUNTIME_USER, RUNTIME_PW)) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                ps.setString(1, tenantA.toString());
                ps.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM public.notification_logs WHERE id = ?")) {
                ps.setObject(1, logB);
                assertThatThrownBy(ps::executeUpdate).isInstanceOf(Exception.class);
            }
            conn.rollback();
        }
        assertThat(TenantContextHolder.currentTenantId()).isEmpty();
    }

    private int processTenantOutbox(UUID tenantId, String workerId) {
        try (var scope = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
            return outboxCoordinator.processOnce(OutboxScope.TENANT, workerId);
        }
    }

    private UUID enqueueEvent(
            UUID tenantId,
            UUID eventId,
            String aggType,
            String aggId,
            String type,
            int schemaVer,
            Map<String, Object> payload) {
        return suite.executeInTrustedTenantTx(tenantId, () -> {
            try (var scope = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
                return outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                        tenantId,
                        eventId,
                        aggType,
                        aggId,
                        1L,
                        type,
                        schemaVer,
                        payload,
                        suite.clock().instant(),
                        5));
            }
        });
    }

    private UUID seedOrder(UUID tenantId, String num, String email, String name, String status, UUID customerId) {
        UUID id = UUID.randomUUID();
        String contactJson = jsonMapper.writeValueAsString(Map.of("email", email, "name", name));
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.orders (
                        id, tenant_id, customer_id, display_number, payment_method, contact_snapshot,
                        address_snapshot, policy_snapshot, currency, subtotal_paise, discount_paise,
                        shipping_paise, shipping_discount_paise, cod_fee_paise, taxable_paise, cgst_paise,
                        sgst_paise, utgst_paise, igst_paise, tax_paise, grand_total_paise, status,
                        version, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :cid, :num, 'PREPAID', CAST(:contact AS jsonb),
                        '{"postalCode":"560001"}'::jsonb, '{}'::jsonb, 'INR', 10000, 0, 0, 0, 0, 10000,
                        0, 0, 0, 0, 0, 10000, :status, 1, :now, :now
                    )
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("cid", customerId)
                    .param("num", num)
                    .param("contact", contactJson)
                    .param("status", status)
                    .param("now", utc(suite.clock().instant()))
                    .update();
            return null;
        });
        return id;
    }

    private UUID seedNotificationLog(
            UUID tenantId,
            UUID outboxId,
            UUID orderId,
            String status,
            String certainty,
            Instant createdAt,
            String errCode) {
        UUID id = UUID.randomUUID();
        UUID eventId = outboxId != null
                ? suite.executeInTrustedTenantTx(
                        tenantId,
                        () -> jdbcClient
                                .sql("SELECT event_id FROM public.outbox_events WHERE id = :id")
                                .param("id", outboxId)
                                .query(UUID.class)
                                .single())
                : UUID.randomUUID();
        String provRef = "ACCEPTED".equals(status) ? "msg-" + id : null;
        String errSummary = errCode != null ? "Provider sensitive trace u***@kitroom.in" : null;
        OffsetDateTime accAt = "ACCEPTED".equals(status) ? utc(createdAt) : null;
        OffsetDateTime dlqAt = "DEAD_LETTER".equals(status) ? utc(createdAt) : null;
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                    INSERT INTO public.notification_logs (
                        id, tenant_id, event_id, source_outbox_id, event_type, schema_version,
                        channel, template_key, template_version, dedup_key, recipient_ref, recipient_hint,
                        status, attempt_count, max_attempts, provider_name, provider_ref,
                        provider_idempotency_key, outcome_certainty, sent_from_address, reply_to_domain,
                        last_error_code, last_error_summary, accepted_at, dead_lettered_at,
                        correlation_id, created_at, updated_at
                    ) VALUES (
                        :id, :tid, :eid, :oid, 'orders.confirmed.v1', 1,
                        'EMAIL', 'order.confirmed', 1, :dedup, :rref, 'u***@kitroom.in',
                        :st, 1, 5, 'stub', :pref, :pikey, :cert,
                        'noreply@platform.commerceos.in', 'kitroom.in',
                        :ec, :esum, :accAt, :dlqAt, :corr, :ts, :ts
                    )
                    """)
                    .param("id", id)
                    .param("tid", tenantId)
                    .param("eid", eventId)
                    .param("oid", outboxId)
                    .param("dedup", "seed-dedup-" + id)
                    .param("rref", "email-hmac:" + id.toString().replace("-", ""))
                    .param("st", status)
                    .param("pref", provRef)
                    .param("pikey", "cos-notif:" + tenantId + ":" + id)
                    .param("cert", certainty)
                    .param("ec", errCode)
                    .param("esum", errSummary)
                    .param("accAt", accAt)
                    .param("dlqAt", dlqAt)
                    .param("corr", orderId.toString())
                    .param("ts", utc(createdAt))
                    .update();
            return null;
        });
        return id;
    }

    private void ageOutboxAndNotif(UUID tenantId, UUID outboxId, UUID notifId, Instant ts) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("UPDATE public.outbox_events SET created_at = :ts, published_at = :ts WHERE id = :id")
                    .param("ts", utc(ts))
                    .param("id", outboxId)
                    .update();
            jdbcClient
                    .sql("UPDATE public.notification_logs SET created_at = :ts, updated_at = :ts WHERE id = :id")
                    .param("ts", utc(ts))
                    .param("id", notifId)
                    .update();
            return null;
        });
    }

    private void markOutboxState(UUID tenantId, UUID outboxId, String state, String errCode, Instant ts) {
        String errSummary = errCode != null ? "Err " + errCode : null;
        OffsetDateTime pubAt = "PUBLISHED".equals(state) ? utc(ts) : null;
        OffsetDateTime dlqAt = "DEAD_LETTER".equals(state) ? utc(ts) : null;
        suite.executeInTrustedTenantTx(tenantId, () -> {
            jdbcClient
                    .sql("""
                    UPDATE public.outbox_events
                    SET state = :st,
                        last_error_code = :ec,
                        last_error_summary = :esum,
                        published_at = :pubAt,
                        dead_lettered_at = :dlqAt,
                        created_at = :ts
                    WHERE id = :id
                    """)
                    .param("st", state)
                    .param("ec", errCode)
                    .param("esum", errSummary)
                    .param("pubAt", pubAt)
                    .param("dlqAt", dlqAt)
                    .param("ts", utc(ts))
                    .param("id", outboxId)
                    .update();
            return null;
        });
    }

    private UUID findNotifIdByOutbox(UUID tenantId, UUID outboxId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT id FROM public.notification_logs WHERE tenant_id = :t AND source_outbox_id = :o")
                        .param("t", tenantId)
                        .param("o", outboxId)
                        .query(UUID.class)
                        .single());
    }

    private String readNotifString(UUID tenantId, UUID id, String col) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT " + col + " FROM public.notification_logs WHERE tenant_id = :t AND id = :id")
                        .param("t", tenantId)
                        .param("id", id)
                        .query(String.class)
                        .optional()
                        .orElse(null));
    }

    private String readOutboxString(UUID tenantId, UUID id, String col) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT " + col + " FROM public.outbox_events WHERE tenant_id = :t AND id = :id")
                        .param("t", tenantId)
                        .param("id", id)
                        .query(String.class)
                        .optional()
                        .orElse(null));
    }

    private JsonNode readOutboxPayload(UUID tenantId, UUID id) {
        String raw = suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT safe_payload::text FROM public.outbox_events WHERE tenant_id = :t AND id = :id")
                        .param("t", tenantId)
                        .param("id", id)
                        .query(String.class)
                        .single());
        return jsonMapper.readTree(raw);
    }

    private long readOrderTotal(UUID tenantId, UUID orderId) {
        return suite.executeInTrustedTenantTx(
                tenantId,
                () -> jdbcClient
                        .sql("SELECT grand_total_paise FROM public.orders WHERE tenant_id = :t AND id = :id")
                        .param("t", tenantId)
                        .param("id", orderId)
                        .query(Long.class)
                        .single());
    }

    private AuthenticatedActor platformActor(PlatformSessionFixture f) {
        return new AuthenticatedActor(
                f.userId(),
                AuthAudience.PLATFORM,
                AuthSessionState.AUTHENTICATED,
                null,
                UUID.randomUUID(),
                suite.clock().instant(),
                true);
    }

    private static OffsetDateTime utc(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RedactionTestConfig {

        @Bean
        @Primary
        SimpleMeterRegistry redactionTestMeterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        @Primary
        StubEmailProvider stubEmailProvider() {
            return new StubEmailProvider();
        }
    }

    static final class StubEmailProvider implements EmailProviderPort {

        private final List<EmailDispatchRequest> sent = new CopyOnWriteArrayList<>();
        private final Map<String, EmailDispatchResult> resultsByIdemKey = new ConcurrentHashMap<>();
        private final AtomicInteger seq = new AtomicInteger();

        void reset() {
            sent.clear();
            resultsByIdemKey.clear();
            seq.set(0);
        }

        List<EmailDispatchRequest> sentRequests() {
            return List.copyOf(sent);
        }

        @Override
        public EmailDispatchResult send(EmailDispatchRequest request) {
            sent.add(request);
            EmailDispatchResult res = new EmailDispatchResult(
                    "stub-redaction-mailer", "msg-" + seq.incrementAndGet(), Instant.now(), true);
            resultsByIdemKey.put(request.idempotencyKey(), res);
            return res;
        }

        @Override
        public Optional<EmailDispatchResult> reconcileByIdempotencyKey(String idempotencyKey) {
            return Optional.ofNullable(resultsByIdemKey.get(idempotencyKey));
        }
    }
}
