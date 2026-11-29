package com.commerceos.shared.outbox;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Global platform transactional outbox event payload participating atomically in caller transactions.
 */
public record PlatformOutboxEvent(
        UUID eventId,
        String aggregateType,
        String aggregateId,
        long aggregateVersion,
        String eventType,
        int schemaVersion,
        Map<String, Object> payload,
        Instant availableAt,
        Integer maxAttempts) {

    public PlatformOutboxEvent {
        eventId = eventId == null ? UUID.randomUUID() : eventId;
        if (aggregateType == null || aggregateType.isBlank()) {
            throw new IllegalArgumentException("aggregateType must not be blank");
        }
        if (aggregateId == null || aggregateId.isBlank()) {
            throw new IllegalArgumentException("aggregateId must not be blank");
        }
        if (aggregateVersion < 0L) {
            throw new IllegalArgumentException("aggregateVersion must be >= 0");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be blank");
        }
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
        if (maxAttempts != null && maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        payload = SafeMetadataSanitizer.sanitizeMap(payload);
    }
}
