package com.commerceos.platformops.internal.notification;

import java.time.Instant;
import java.util.UUID;

/**
 * Immutable persistence snapshot of a row in {@code public.notification_logs}.
 */
public record NotificationLogRecord(
        UUID id,
        UUID tenantId,
        UUID eventId,
        UUID sourceOutboxId,
        String eventType,
        int schemaVersion,
        String channel,
        String templateKey,
        int templateVersion,
        String dedupKey,
        String recipientRef,
        String recipientHint,
        NotificationStatus status,
        int attemptCount,
        int maxAttempts,
        UUID claimToken,
        String claimedBy,
        Instant leaseUntil,
        Instant nextAttemptAt,
        String providerName,
        String providerRef,
        String providerIdempotencyKey,
        NotificationOutcomeCertainty outcomeCertainty,
        String sentFromAddress,
        String replyToDomain,
        String lastErrorCode,
        String lastErrorSummary,
        Instant acceptedAt,
        Instant deadLetteredAt,
        String correlationId,
        Instant createdAt,
        Instant updatedAt) {}
