package com.commerceos.shared.notification;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Outbox-backed transactional notification request carrying strictly redacted summary metadata.
 */
public record NotificationRequest(
        UUID tenantId,
        UUID eventId,
        String aggregateType,
        String aggregateId,
        String templateKey,
        String recipientRef,
        Map<String, Object> safeVariables) {

    public NotificationRequest {
        if (aggregateType == null || aggregateType.isBlank()) {
            throw new IllegalArgumentException("aggregateType must not be blank");
        }
        if (aggregateId == null || aggregateId.isBlank()) {
            throw new IllegalArgumentException("aggregateId must not be blank");
        }
        if (templateKey == null || templateKey.isBlank()) {
            throw new IllegalArgumentException("templateKey must not be blank");
        }
        if (recipientRef == null || recipientRef.isBlank()) {
            throw new IllegalArgumentException("recipientRef must not be blank");
        }
        eventId = eventId == null ? UUID.randomUUID() : eventId;
        Objects.requireNonNull(safeVariables, "safeVariables must not be null");
        safeVariables = SafeMetadataSanitizer.sanitizeMap(safeVariables);
    }
}
