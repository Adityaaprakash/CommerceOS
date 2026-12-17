package com.commerceos.platformops.internal.exports;

import com.commerceos.platformops.internal.analytics.AnalyticsTimezone;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable persistence projection of {@code public.export_jobs}.
 */
public record ExportJobRecord(
        UUID id,
        UUID tenantId,
        UUID requesterId,
        ExportJobType type,
        String filtersJson,
        AnalyticsTimezone timezone,
        LocalDate rangeStartDate,
        LocalDate rangeEndDate,
        ExportJobStatus status,
        String idempotencyKeyHash,
        String requestHash,
        int attemptCount,
        Instant nextAttemptAt,
        UUID claimToken,
        Instant leaseUntil,
        Long sourceWatermarkSeq,
        Instant snapshotAt,
        String objectKey,
        String fileName,
        String contentType,
        Integer rowCount,
        Long fileSizeBytes,
        String checksumSha256,
        Instant expiresAt,
        ExportArtifactCleanupStatus artifactCleanupStatus,
        Instant artifactCleanedAt,
        String safeError,
        Instant requestedAt,
        Instant startedAt,
        Instant completedAt,
        Instant updatedAt,
        long version) {

    public ExportJobRecord {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(requesterId, "requesterId must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(filtersJson, "filtersJson must not be null");
        Objects.requireNonNull(timezone, "timezone must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(idempotencyKeyHash, "idempotencyKeyHash must not be null");
        Objects.requireNonNull(requestHash, "requestHash must not be null");
        Objects.requireNonNull(nextAttemptAt, "nextAttemptAt must not be null");
        Objects.requireNonNull(artifactCleanupStatus, "artifactCleanupStatus must not be null");
        Objects.requireNonNull(requestedAt, "requestedAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public boolean isArtifactAvailable(Instant now) {
        return status == ExportJobStatus.READY
                && artifactCleanupStatus == ExportArtifactCleanupStatus.RETAINED
                && objectKey != null
                && expiresAt != null
                && expiresAt.isAfter(now);
    }
}
