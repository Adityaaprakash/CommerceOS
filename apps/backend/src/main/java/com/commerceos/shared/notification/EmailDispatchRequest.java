package com.commerceos.shared.notification;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.util.Map;
import java.util.Objects;

/**
 * Redacted transactional email delivery request. Plaintext credentials, tokens, and OTPs
 * must never be embedded into template metadata or logged fields.
 */
public record EmailDispatchRequest(
        String templateKey,
        String recipientRef,
        String replyToAddress,
        String correlationId,
        Map<String, Object> safeVariables) {

    public EmailDispatchRequest {
        if (templateKey == null || templateKey.isBlank()) {
            throw new IllegalArgumentException("templateKey must not be blank");
        }
        if (recipientRef == null || recipientRef.isBlank()) {
            throw new IllegalArgumentException("recipientRef must not be blank");
        }
        Objects.requireNonNull(safeVariables, "safeVariables must not be null");
        safeVariables = SafeMetadataSanitizer.sanitizeMap(safeVariables);
    }
}
