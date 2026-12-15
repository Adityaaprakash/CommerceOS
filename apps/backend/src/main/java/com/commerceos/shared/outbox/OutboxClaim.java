package com.commerceos.shared.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * Fenced worker claim representing an atomic lease over an outbox record.
 * At-least-once delivery semantics require downstream consumers to be idempotent on eventId.
 */
public record OutboxClaim(
        UUID id,
        OutboxScope scope,
        UUID tenantId,
        UUID eventId,
        String aggregateType,
        String aggregateId,
        long aggregateVersion,
        String eventType,
        int schemaVersion,
        String safePayloadJson,
        int attempts,
        int maxAttempts,
        UUID claimToken,
        Instant leaseUntil,
        String replayTargetConsumer) {

    public OutboxClaim(
            UUID id,
            OutboxScope scope,
            UUID tenantId,
            UUID eventId,
            String aggregateType,
            String aggregateId,
            long aggregateVersion,
            String eventType,
            int schemaVersion,
            String safePayloadJson,
            int attempts,
            int maxAttempts,
            UUID claimToken,
            Instant leaseUntil) {
        this(
                id,
                scope,
                tenantId,
                eventId,
                aggregateType,
                aggregateId,
                aggregateVersion,
                eventType,
                schemaVersion,
                safePayloadJson,
                attempts,
                maxAttempts,
                claimToken,
                leaseUntil,
                null);
    }
}
