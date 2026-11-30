package com.commerceos.shared.error;

import java.io.Serial;
import java.util.List;
import java.util.Objects;

/**
 * Base domain/platform exception rendered into RFC 9457 application/problem+json without exposing internals.
 */
public class CommerceOsException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final ApiErrorCode errorCode;
    private final String safeDetail;

    @SuppressWarnings("serial")
    private final List<FieldViolation> violations;

    private final Long retryAfterSeconds;

    public CommerceOsException(ApiErrorCode errorCode, String safeDetail) {
        this(errorCode, safeDetail, List.of(), null, null);
    }

    public CommerceOsException(
            ApiErrorCode errorCode, String safeDetail, List<FieldViolation> violations, Throwable cause) {
        this(errorCode, safeDetail, violations, null, cause);
    }

    public CommerceOsException(
            ApiErrorCode errorCode,
            String safeDetail,
            List<FieldViolation> violations,
            Long retryAfterSeconds,
            Throwable cause) {
        super(safeDetail, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.safeDetail = Objects.requireNonNull(safeDetail, "safeDetail must not be null");
        this.violations = violations == null ? List.of() : List.copyOf(violations);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public static CommerceOsException of(ApiErrorCode errorCode, String safeDetail) {
        return new CommerceOsException(errorCode, safeDetail);
    }

    public static CommerceOsException of(ApiErrorCode errorCode, String safeDetail, List<FieldViolation> violations) {
        return new CommerceOsException(errorCode, safeDetail, violations, null);
    }

    public static CommerceOsException rateLimited(String safeDetail, long retryAfterSeconds) {
        return new CommerceOsException(
                ApiErrorCode.RATE_LIMIT_EXCEEDED, safeDetail, List.of(), Math.max(1L, retryAfterSeconds), null);
    }

    public static CommerceOsException badRequest(String safeDetail) {
        return new CommerceOsException(ApiErrorCode.BAD_REQUEST, safeDetail);
    }

    public static CommerceOsException validationFailed(String safeDetail, List<FieldViolation> violations) {
        return new CommerceOsException(ApiErrorCode.VALIDATION_FAILED, safeDetail, violations, null);
    }

    public static CommerceOsException forbidden(String safeDetail) {
        return new CommerceOsException(ApiErrorCode.FORBIDDEN, safeDetail);
    }

    public static CommerceOsException notFound(String safeDetail) {
        return new CommerceOsException(ApiErrorCode.NOT_FOUND, safeDetail);
    }

    public static CommerceOsException conflict(String safeDetail) {
        return new CommerceOsException(ApiErrorCode.CONFLICT, safeDetail);
    }

    public ApiErrorCode errorCode() {
        return errorCode;
    }

    public String safeDetail() {
        return safeDetail;
    }

    public List<FieldViolation> violations() {
        return violations;
    }

    public Long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
