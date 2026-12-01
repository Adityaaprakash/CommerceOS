package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped product media metadata and quarantine-to-derivative lifecycle state.
 */
public record ProductImage(
        UUID id,
        UUID tenantId,
        UUID productId,
        UUID variantId,
        UUID uploadId,
        String objectKey,
        String quarantineKey,
        String stagedKey,
        String altText,
        int sortOrder,
        ProductImageStatus status,
        boolean active,
        String expectedContentType,
        long expectedSizeBytes,
        Instant uploadExpiresAt,
        Instant uploadCompletedAt,
        String verifiedContentType,
        Long verifiedSizeBytes,
        String checksum,
        String sourceChecksum,
        Integer derivativeWidth,
        Integer derivativeHeight,
        UUID processingAttemptId,
        Instant processingLeaseUntil,
        String rejectionReason,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public ProductImage {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(uploadId, "uploadId must not be null");
        Objects.requireNonNull(quarantineKey, "quarantineKey must not be null");
        Objects.requireNonNull(altText, "altText must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(expectedContentType, "expectedContentType must not be null");
        Objects.requireNonNull(uploadExpiresAt, "uploadExpiresAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public boolean isPublishedReady() {
        return active
                && status == ProductImageStatus.PUBLISHED
                && objectKey != null
                && !objectKey.isBlank()
                && !altText.isBlank();
    }
}
