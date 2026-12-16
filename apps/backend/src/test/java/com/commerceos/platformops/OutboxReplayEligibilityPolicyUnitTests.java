package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.platformops.internal.notification.NotificationEventMappingPolicy;
import com.commerceos.platformops.internal.notification.NotificationLogRecord;
import com.commerceos.platformops.internal.notification.NotificationOutcomeCertainty;
import com.commerceos.platformops.internal.notification.NotificationStatus;
import com.commerceos.platformops.internal.outbox.OutboxReplayEligibilityPolicy;
import com.commerceos.platformops.internal.outbox.OutboxReplayEligibilityPolicy.LockedOutboxEvent;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class OutboxReplayEligibilityPolicyUnitTests {

    private static final Instant NOW = Instant.parse("2026-12-15T10:00:00Z");

    private final JsonMapper jsonMapper =
            JsonMapper.builder().findAndAddModules().build();
    private final OutboxReplayEligibilityPolicy policy =
            new OutboxReplayEligibilityPolicy(new NotificationEventMappingPolicy(jsonMapper), jsonMapper);

    @Test
    void allowsDeadLetterOutboxForActiveOrRestrictedTenantsWhenNotificationEligibleOrMissing() {
        LockedOutboxEvent outbox =
                outbox("DEAD_LETTER", "orders.confirmed.v1", 1, "{\"orderId\":\"o1\"}", "SMTP_503", 0);
        NotificationLogRecord failedNotif =
                notif(NotificationStatus.DEAD_LETTER, NotificationOutcomeCertainty.KNOWN_NOT_ACCEPTED, "SMTP_503");

        assertThatCode(() -> policy.validateEligible(TenantStatus.ACTIVE, outbox, failedNotif, "NOTIFICATION"))
                .doesNotThrowAnyException();
        assertThatCode(() -> policy.validateEligible(TenantStatus.RESTRICTED, outbox, failedNotif, "NOTIFICATION"))
                .doesNotThrowAnyException();
        assertThatCode(() -> policy.validateEligible(TenantStatus.ACTIVE, outbox, null, "NOTIFICATION"))
                .doesNotThrowAnyException();
        assertThatCode(() -> policy.validateEligible(TenantStatus.ACTIVE, outbox, failedNotif, "ALL"))
                .doesNotThrowAnyException();

        UUID validOrderId = UUID.randomUUID();
        LockedOutboxEvent redactedAllowlisted = new LockedOutboxEvent(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "Order",
                validOrderId.toString(),
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + validOrderId + "\",\"grandTotalPaise\":10000}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_503",
                "Redacted after retention (SMTP_503)",
                NOW,
                NOW.minusSeconds(3600),
                0,
                null,
                NOW.minusSeconds(60),
                "OUTBOX_ALLOWLIST_30D_REDACTED",
                null);
        assertThatCode(() ->
                        policy.validateEligible(TenantStatus.ACTIVE, redactedAllowlisted, failedNotif, "NOTIFICATION"))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsRedactedEventsWithBlockedReasonMarkerOrInsufficientPayload() {
        NotificationLogRecord dlqNotif =
                notif(NotificationStatus.DEAD_LETTER, NotificationOutcomeCertainty.KNOWN_NOT_ACCEPTED, "SMTP_503");

        LockedOutboxEvent blockedByPolicy = new LockedOutboxEvent(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "Order",
                UUID.randomUUID().toString(),
                "orders.confirmed.v1",
                1,
                "{\"orderId\":\"" + UUID.randomUUID() + "\"}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_503",
                "Redacted after retention (SMTP_503)",
                NOW,
                NOW.minusSeconds(3600),
                0,
                null,
                NOW.minusSeconds(60),
                "OUTBOX_PRIVACY_ERASURE_REDACTED",
                "CUSTOMER_ANONYMIZED");
        assertConflict(TenantStatus.ACTIVE, blockedByPolicy, dlqNotif, "NOTIFICATION");

        LockedOutboxEvent markerOnly = new LockedOutboxEvent(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "Custom",
                "x1",
                "orders.confirmed.v1",
                1,
                "{\"_redacted\":true,\"schemaKnown\":false}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_503",
                "summary",
                NOW,
                NOW.minusSeconds(3600),
                0,
                null,
                NOW.minusSeconds(60),
                "OUTBOX_ALLOWLIST_30D_REDACTED",
                null);
        assertConflict(TenantStatus.ACTIVE, markerOnly, dlqNotif, "NOTIFICATION");

        LockedOutboxEvent missingOrderRef = new LockedOutboxEvent(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "Order",
                "not-a-uuid",
                "orders.confirmed.v1",
                1,
                "{\"grandTotalPaise\":5000}",
                "DEAD_LETTER",
                5,
                5,
                "SMTP_503",
                "summary",
                NOW,
                NOW.minusSeconds(3600),
                0,
                null,
                NOW.minusSeconds(60),
                "OUTBOX_ALLOWLIST_30D_REDACTED",
                null);
        assertConflict(TenantStatus.ACTIVE, missingOrderRef, dlqNotif, "NOTIFICATION");
    }

    @Test
    void rejectsNonActiveTenantsNonDeadLetterStatesAndPendingReplays() {
        LockedOutboxEvent eligible =
                outbox("DEAD_LETTER", "orders.confirmed.v1", 1, "{\"orderId\":\"o1\"}", "SMTP_503", 0);
        NotificationLogRecord dlqNotif =
                notif(NotificationStatus.DEAD_LETTER, NotificationOutcomeCertainty.KNOWN_NOT_ACCEPTED, "SMTP_503");

        assertConflict(TenantStatus.SUSPENDED, eligible, dlqNotif, "NOTIFICATION");
        assertConflict(TenantStatus.ARCHIVED, eligible, dlqNotif, "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("PUBLISHED", "orders.confirmed.v1", 1, "{\"orderId\":\"o1\"}", null, 0),
                dlqNotif,
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("PROCESSING", "orders.confirmed.v1", 1, "{\"orderId\":\"o1\"}", null, 0),
                dlqNotif,
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("PENDING", "orders.confirmed.v1", 1, "{\"orderId\":\"o1\"}", null, 0),
                dlqNotif,
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("PENDING", "orders.confirmed.v1", 1, "{\"orderId\":\"o1\"}", null, 1),
                dlqNotif,
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("FAILED", "orders.confirmed.v1", 1, "{\"orderId\":\"o1\"}", "SMTP_503", 0),
                dlqNotif,
                "NOTIFICATION");
    }

    @Test
    void rejectsTerminalAndAmbiguousNotificationsPermanentErrorsAndMalformedPayloads() {
        LockedOutboxEvent eligible =
                outbox("DEAD_LETTER", "orders.confirmed.v1", 1, "{\"orderId\":\"o1\"}", "SMTP_503", 0);
        NotificationLogRecord dlqNotif =
                notif(NotificationStatus.DEAD_LETTER, NotificationOutcomeCertainty.KNOWN_NOT_ACCEPTED, "SMTP_503");

        assertConflict(
                TenantStatus.ACTIVE,
                eligible,
                notif(NotificationStatus.ACCEPTED, NotificationOutcomeCertainty.CONFIRMED_ACCEPTED, null),
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                eligible,
                notif(NotificationStatus.DEV_NOOP, NotificationOutcomeCertainty.NONE, null),
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                eligible,
                notif(NotificationStatus.SKIPPED, NotificationOutcomeCertainty.NONE, null),
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                eligible,
                notif(NotificationStatus.PROCESSING, NotificationOutcomeCertainty.NONE, null),
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                eligible,
                notif(NotificationStatus.PENDING, NotificationOutcomeCertainty.NONE, null),
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                eligible,
                notif(NotificationStatus.RETRY_PENDING, NotificationOutcomeCertainty.NONE, "SMTP_503"),
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                eligible,
                notif(NotificationStatus.AMBIGUOUS, NotificationOutcomeCertainty.AMBIGUOUS, "SMTP_TIMEOUT"),
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                eligible,
                notif(NotificationStatus.DEAD_LETTER, NotificationOutcomeCertainty.CONFIRMED_ACCEPTED, null),
                "NOTIFICATION");

        assertConflict(
                TenantStatus.ACTIVE,
                outbox("DEAD_LETTER", "orders.confirmed.v1", 1, "{\"orderId\":\"o1\"}", "INVALID_RECIPIENT_DOMAIN", 0),
                dlqNotif,
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                eligible,
                notif(
                        NotificationStatus.DEAD_LETTER,
                        NotificationOutcomeCertainty.KNOWN_NOT_ACCEPTED,
                        "PLATFORM_SENDER_UNVERIFIED"),
                "NOTIFICATION");

        assertConflict(
                TenantStatus.ACTIVE,
                outbox("DEAD_LETTER", "orders.unknown.v1", 1, "{\"orderId\":\"o1\"}", "SMTP_503", 0),
                dlqNotif,
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("DEAD_LETTER", "orders.confirmed.v1", 2, "{\"orderId\":\"o1\"}", "SMTP_503", 0),
                dlqNotif,
                "NOTIFICATION");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("DEAD_LETTER", "orders.confirmed.v1", 0, "{\"orderId\":\"o1\"}", "SMTP_503", 0),
                dlqNotif,
                "ALL");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("DEAD_LETTER", "orders.confirmed.v1", 1, " ", "SMTP_503", 0),
                dlqNotif,
                "ALL");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("DEAD_LETTER", "orders.confirmed.v1", 1, "{not-json", "SMTP_503", 0),
                dlqNotif,
                "ALL");
        assertConflict(
                TenantStatus.ACTIVE,
                outbox("DEAD_LETTER", "orders.confirmed.v1", 1, "[1,2,3]", "SMTP_503", 0),
                dlqNotif,
                "ALL");
    }

    private void assertConflict(
            TenantStatus tenantStatus, LockedOutboxEvent outbox, NotificationLogRecord notif, String targetConsumer) {
        assertThatThrownBy(() -> policy.validateEligible(tenantStatus, outbox, notif, targetConsumer))
                .isInstanceOf(CommerceOsException.class);
    }

    private static LockedOutboxEvent outbox(
            String state, String eventType, int schemaVersion, String payload, String errCode, int replayCount) {
        return new LockedOutboxEvent(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "Order",
                "ord-1",
                eventType,
                schemaVersion,
                payload,
                state,
                5,
                5,
                errCode,
                errCode == null ? null : "summary",
                NOW,
                NOW.minusSeconds(60),
                replayCount,
                replayCount > 0 ? NOW : null);
    }

    private static NotificationLogRecord notif(
            NotificationStatus status, NotificationOutcomeCertainty certainty, String errCode) {
        return new NotificationLogRecord(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "orders.confirmed.v1",
                1,
                "EMAIL",
                "order.confirmed",
                1,
                "dedup-1",
                "email-hmac:abc",
                "c***@example.org",
                status,
                5,
                5,
                null,
                null,
                null,
                null,
                "smtp-test",
                status == NotificationStatus.ACCEPTED ? "msg-1" : null,
                "idem-1",
                certainty,
                "noreply@platform.commerceos.in",
                "alpha.example",
                errCode,
                errCode == null ? null : "summary",
                status == NotificationStatus.ACCEPTED ? NOW : null,
                status == NotificationStatus.DEAD_LETTER ? NOW : null,
                "trace-1",
                NOW.minusSeconds(60),
                NOW);
    }
}
