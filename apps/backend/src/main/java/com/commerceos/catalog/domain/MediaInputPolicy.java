package com.commerceos.catalog.domain;

import com.commerceos.shared.error.FieldViolation;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Domain-neutral policy constants and validation helpers for product media uploads and safe limits.
 */
public final class MediaInputPolicy {

    public static final long MAX_UPLOAD_BYTES = 10L * 1024L * 1024L;
    public static final int MAX_DIMENSION_PX = 4096;
    public static final long MAX_PIXEL_COUNT = 16_777_216L;
    public static final Set<String> ALLOWED_CONTENT_TYPES = Set.of("image/jpeg", "image/png");
    public static final int UPLOAD_TTL_MINUTES = 10;

    private MediaInputPolicy() {}

    public static String normalizeAllowedContentType(String raw, String pointer, List<FieldViolation> violations) {
        if (raw == null || raw.isBlank()) {
            violations.add(new FieldViolation(pointer, "Content type is required.", "REQUIRED"));
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        int semi = normalized.indexOf(';');
        if (semi >= 0) {
            normalized = normalized.substring(0, semi).trim();
        }
        if (!ALLOWED_CONTENT_TYPES.contains(normalized)) {
            violations.add(new FieldViolation(
                    pointer,
                    "Unsupported media content type. Allowed types: image/jpeg, image/png.",
                    "UNSUPPORTED_MEDIA_TYPE"));
        }
        return normalized;
    }

    public static void validateExpectedSize(Long sizeBytes, String pointer, List<FieldViolation> violations) {
        if (sizeBytes == null) {
            violations.add(new FieldViolation(pointer, "Expected file size in bytes is required.", "REQUIRED"));
            return;
        }
        if (sizeBytes < 1L || sizeBytes > MAX_UPLOAD_BYTES) {
            violations.add(new FieldViolation(
                    pointer, "File size must be between 1 and " + MAX_UPLOAD_BYTES + " bytes.", "INVALID_FILE_SIZE"));
        }
    }

    public static String quarantineKey(UUID tenantId, UUID mediaId, UUID uploadId) {
        return "quarantine/" + tenantId + "/" + mediaId + "/" + uploadId;
    }

    public static String stagingKey(UUID tenantId, UUID mediaId, UUID attemptId) {
        return "staging/" + tenantId + "/" + mediaId + "/" + attemptId;
    }

    public static String derivativeKey(UUID tenantId, UUID productId, UUID mediaId, UUID derivativeId, String ext) {
        return "media/" + tenantId + "/" + productId + "/" + mediaId + "/" + derivativeId + "." + ext;
    }
}
