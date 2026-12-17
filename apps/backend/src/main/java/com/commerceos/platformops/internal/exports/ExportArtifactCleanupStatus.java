package com.commerceos.platformops.internal.exports;

/**
 * Durable private S3 artifact retention and cleanup lifecycle for {@code public.export_jobs}.
 */
public enum ExportArtifactCleanupStatus {
    NOT_APPLICABLE,
    RETAINED,
    CLEANUP_PENDING,
    CLEANED
}
