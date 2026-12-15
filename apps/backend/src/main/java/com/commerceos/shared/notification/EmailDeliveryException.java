package com.commerceos.shared.notification;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import java.io.Serial;
import java.time.Duration;
import java.util.Objects;

/**
 * Sanitized provider delivery exception carrying retry/ambiguity classification and
 * optional Retry-After delay without exposing raw credentials or sensitive recipient data.
 */
public class EmailDeliveryException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final EmailFailureClassification classification;
    private final String errorCode;
    private final Duration retryAfter;

    public EmailDeliveryException(EmailFailureClassification classification, String errorCode, String safeSummary) {
        this(classification, errorCode, safeSummary, null, null);
    }

    public EmailDeliveryException(
            EmailFailureClassification classification,
            String errorCode,
            String safeSummary,
            Duration retryAfter,
            Throwable cause) {
        super(SafeMetadataSanitizer.sanitizeSummary(safeSummary, 400), cause);
        this.classification = Objects.requireNonNull(classification, "classification must not be null");
        String cleanedCode = SafeMetadataSanitizer.sanitizeSummary(errorCode, 64);
        this.errorCode = cleanedCode.isBlank() ? "EMAIL_DELIVERY_FAILED" : cleanedCode;
        this.retryAfter = (retryAfter != null && !retryAfter.isNegative() && !retryAfter.isZero()) ? retryAfter : null;
    }

    public EmailFailureClassification classification() {
        return classification;
    }

    public String errorCode() {
        return errorCode;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
