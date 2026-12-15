package com.commerceos.platformops.internal.outbox;

import com.commerceos.platformops.internal.notification.NotificationEventMappingPolicy;
import com.commerceos.platformops.internal.notification.NotificationLogRecord;
import com.commerceos.platformops.internal.notification.NotificationOutcomeCertainty;
import com.commerceos.platformops.internal.notification.NotificationStatus;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure domain eligibility guard enforcing safe DLQ replay invariants: rejects non-dead-lettered rows,
 * active leases, duplicate pending replays, already accepted notifications, ambiguous provider outcomes,
 * permanent non-replayable errors, malformed payloads, unsupported event versions, and disallowed tenants.
 */
@Component
public class OutboxReplayEligibilityPolicy {

    private static final Set<String> NON_REPLAYABLE_ERROR_CODES = Set.of(
            "PLATFORM_SENDER_INVALID",
            "PLATFORM_SENDER_UNVERIFIED",
            "SENDER_OVERRIDE_FORBIDDEN",
            "UNSUPPORTED_TEMPLATE_VERSION",
            "UNSUPPORTED_TEMPLATE_KEY",
            "INVALID_RECIPIENT_DOMAIN",
            "PERMANENT_RECIPIENT_REJECTED",
            "INVALID_PAYLOAD",
            "NO_OUTBOX_HANDLER",
            "PROVIDER_DID_NOT_ACCEPT",
            "INVALID_MEDIA_ID");

    private final NotificationEventMappingPolicy mappingPolicy;
    private final JsonMapper jsonMapper;

    public OutboxReplayEligibilityPolicy(NotificationEventMappingPolicy mappingPolicy, JsonMapper jsonMapper) {
        this.mappingPolicy = Objects.requireNonNull(mappingPolicy, "mappingPolicy must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
    }

    public void validateEligible(
            TenantStatus tenantStatus,
            LockedOutboxEvent outbox,
            NotificationLogRecord notification,
            String targetConsumer) {
        Objects.requireNonNull(tenantStatus, "tenantStatus must not be null");
        Objects.requireNonNull(outbox, "outbox must not be null");

        if (tenantStatus != TenantStatus.ACTIVE && tenantStatus != TenantStatus.RESTRICTED) {
            throw CommerceOsException.conflict("Tenant status " + tenantStatus.name() + " prohibits outbox replay.");
        }
        validateOutboxState(outbox);
        validateEventAndPayload(outbox, targetConsumer);
        validateFailureClass(outbox.lastErrorCode(), notification);
        validateNotificationState(notification);
    }

    private static void validateOutboxState(LockedOutboxEvent outbox) {
        String state = outbox.state();
        if ("PUBLISHED".equals(state)) {
            throw CommerceOsException.conflict("Outbox event is already PUBLISHED and cannot be replayed.");
        }
        if ("PROCESSING".equals(state)) {
            throw CommerceOsException.conflict("Outbox event has an active worker claim.");
        }
        if ("PENDING".equals(state) || "FAILED".equals(state)) {
            if (outbox.replayCount() > 0) {
                throw CommerceOsException.conflict("Outbox replay is already scheduled or pending execution.");
            }
            throw CommerceOsException.conflict("Only DEAD_LETTER outbox events may be replayed.");
        }
        if (!"DEAD_LETTER".equals(state)) {
            throw CommerceOsException.conflict("Outbox state " + state + " is not eligible for replay.");
        }
    }

    private void validateEventAndPayload(LockedOutboxEvent outbox, String targetConsumer) {
        if ("NOTIFICATION".equals(targetConsumer)
                && !mappingPolicy.supportsEventType(outbox.eventType(), outbox.schemaVersion())) {
            throw CommerceOsException.conflict(
                    "Event type or schema version is not supported for notification replay.");
        }
        if (outbox.schemaVersion() < 1
                || outbox.safePayloadJson() == null
                || outbox.safePayloadJson().isBlank()) {
            throw CommerceOsException.conflict("Outbox payload is malformed or missing required structure.");
        }
        try {
            JsonNode tree = jsonMapper.readTree(outbox.safePayloadJson());
            if (tree == null || !tree.isObject()) {
                throw CommerceOsException.conflict("Outbox payload must be a valid JSON object.");
            }
        } catch (RuntimeException ex) {
            if (ex instanceof CommerceOsException ce) {
                throw ce;
            }
            throw CommerceOsException.conflict("Outbox payload JSON is malformed and cannot be replayed.");
        }
    }

    private static void validateFailureClass(String outboxErrorCode, NotificationLogRecord notification) {
        if (outboxErrorCode != null && NON_REPLAYABLE_ERROR_CODES.contains(outboxErrorCode)) {
            throw CommerceOsException.conflict(
                    "Outbox failure code " + outboxErrorCode + " is permanent and non-replayable.");
        }
        if (notification != null
                && notification.lastErrorCode() != null
                && NON_REPLAYABLE_ERROR_CODES.contains(notification.lastErrorCode())) {
            throw CommerceOsException.conflict(
                    "Notification failure code " + notification.lastErrorCode() + " is permanent and non-replayable.");
        }
    }

    private static void validateNotificationState(NotificationLogRecord notification) {
        if (notification == null) {
            return;
        }
        if (notification.status().isTerminalNoResend()) {
            throw CommerceOsException.conflict(
                    "Notification is already terminal (" + notification.status().name() + ") and cannot be resent.");
        }
        if (notification.status() == NotificationStatus.PROCESSING) {
            throw CommerceOsException.conflict("Notification has an active processing claim.");
        }
        if (notification.status() == NotificationStatus.PENDING
                || notification.status() == NotificationStatus.RETRY_PENDING) {
            throw CommerceOsException.conflict("Notification already has a pending or scheduled delivery attempt.");
        }
        if (notification.status() == NotificationStatus.AMBIGUOUS
                || notification.outcomeCertainty() == NotificationOutcomeCertainty.AMBIGUOUS
                || notification.outcomeCertainty() == NotificationOutcomeCertainty.CONFIRMED_ACCEPTED) {
            throw CommerceOsException.conflict(
                    "Notification provider outcome is ambiguous or already accepted; blind replay is forbidden.");
        }
    }

    public record LockedOutboxEvent(
            java.util.UUID id,
            java.util.UUID tenantId,
            java.util.UUID eventId,
            String aggregateType,
            String aggregateId,
            String eventType,
            int schemaVersion,
            String safePayloadJson,
            String state,
            int attempts,
            int maxAttempts,
            String lastErrorCode,
            String lastErrorSummary,
            java.time.Instant deadLetteredAt,
            java.time.Instant createdAt,
            int replayCount,
            java.time.Instant lastReplayedAt) {}
}
