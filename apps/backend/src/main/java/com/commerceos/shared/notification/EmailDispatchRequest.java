package com.commerceos.shared.notification;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.util.Map;
import java.util.Objects;

/**
 * Redacted transactional email delivery request. Plaintext credentials, tokens, and OTPs
 * must never be embedded into template metadata or logged fields. Header-bearing fields
 * reject CR/LF/NUL characters to prevent SMTP/MIME header injection.
 */
public record EmailDispatchRequest(
        String templateKey,
        String recipientRef,
        String fromAddress,
        String fromName,
        String replyToAddress,
        String subject,
        String textBody,
        String htmlBody,
        String idempotencyKey,
        String correlationId,
        Map<String, Object> safeVariables) {

    public EmailDispatchRequest {
        if (templateKey == null || templateKey.isBlank()) {
            throw new IllegalArgumentException("templateKey must not be blank");
        }
        if (recipientRef == null || recipientRef.isBlank()) {
            throw new IllegalArgumentException("recipientRef must not be blank");
        }
        rejectHeaderInjection(templateKey, "templateKey");
        rejectHeaderInjection(recipientRef, "recipientRef");
        rejectHeaderInjection(fromAddress, "fromAddress");
        rejectHeaderInjection(fromName, "fromName");
        rejectHeaderInjection(replyToAddress, "replyToAddress");
        rejectHeaderInjection(subject, "subject");
        rejectHeaderInjection(idempotencyKey, "idempotencyKey");
        rejectHeaderInjection(correlationId, "correlationId");
        Objects.requireNonNull(safeVariables, "safeVariables must not be null");
        safeVariables = SafeMetadataSanitizer.sanitizeMap(safeVariables);
    }

    public EmailDispatchRequest(
            String templateKey,
            String recipientRef,
            String replyToAddress,
            String correlationId,
            Map<String, Object> safeVariables) {
        this(
                templateKey,
                recipientRef,
                null,
                null,
                replyToAddress,
                null,
                null,
                null,
                null,
                correlationId,
                safeVariables);
    }

    private static void rejectHeaderInjection(String value, String fieldName) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\0') {
                throw new IllegalArgumentException(fieldName + " contains forbidden control characters");
            }
        }
    }
}
