package com.commerceos.platformops.application;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Sanitized platform operational DTOs for dead-letter queue inspection and authorized outbox replay.
 * Deliberately excludes raw outbox payloads, credentials, and recipient PII.
 */
public final class PlatformOutboxReplayDtos {

    private PlatformOutboxReplayDtos() {}

    public record ReplayOutboxRequest(
            @Schema(description = "Operational reason for scheduling DLQ replay (5-500 characters)")
            @NotBlank(message = "reason is required.")
            @Size(min = 5, max = 500, message = "reason must be between 5 and 500 characters.")
            String reason,

            @Schema(description = "Optional operational ticket or incident reference (2-64 characters)")
            @Size(max = 64, message = "ticketRef must not exceed 64 characters.")
            String ticketRef,

            @Schema(
                    description = "Target consumer group to isolate replay (NOTIFICATION or ALL)",
                    defaultValue = "NOTIFICATION")
            String targetConsumer,

            @Schema(description = "Additional retry attempts granted for this replay (1-10)", defaultValue = "3")
            @Min(value = 1, message = "additionalAttempts must be >= 1.")
            @Max(value = 10, message = "additionalAttempts must be <= 10.")
            Integer additionalAttempts) {}

    public record ReplayOutboxResponse(
            UUID outboxId,
            UUID tenantId,
            UUID eventId,
            String eventType,
            String priorState,
            String scheduledState,
            String targetConsumer,
            int replayCount,
            UUID notificationLogId,
            UUID replayHistoryId,
            Instant replayedAt) {}

    public record PlatformOutboxSummary(
            UUID id,
            UUID tenantId,
            UUID eventId,
            String aggregateType,
            String aggregateId,
            String eventType,
            int schemaVersion,
            String state,
            int attempts,
            int maxAttempts,
            String lastErrorCode,
            Instant deadLetteredAt,
            Instant createdAt,
            int replayCount,
            Instant lastReplayedAt) {}

    public record PlatformOutboxListResponse(List<PlatformOutboxSummary> items) {}

    public record OutboxReplayHistoryEntry(
            UUID id,
            String targetConsumer,
            String actorId,
            String reason,
            String ticketRef,
            String priorState,
            int priorAttempts,
            String priorErrorCode,
            String scheduledState,
            Instant createdAt) {}

    public record LinkedNotificationSummary(
            UUID id,
            String templateKey,
            int templateVersion,
            String status,
            String outcomeCertainty,
            int attemptCount,
            int maxAttempts,
            String lastErrorCode,
            Instant acceptedAt,
            Instant deadLetteredAt) {}

    public record PlatformOutboxDetailResponse(
            PlatformOutboxSummary outbox,
            String lastErrorSummary,
            LinkedNotificationSummary notification,
            List<OutboxReplayHistoryEntry> replayHistory) {}
}
