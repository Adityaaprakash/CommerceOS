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

    public CommerceOsException(ApiErrorCode errorCode, String safeDetail) {
        this(errorCode, safeDetail, List.of(), null);
    }

    public CommerceOsException(
            ApiErrorCode errorCode, String safeDetail, List<FieldViolation> violations, Throwable cause) {
        super(safeDetail, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.safeDetail = Objects.requireNonNull(safeDetail, "safeDetail must not be null");
        this.violations = violations == null ? List.of() : List.copyOf(violations);
    }

    public static CommerceOsException badRequest(String safeDetail) {
        return new CommerceOsException(ApiErrorCode.BAD_REQUEST, safeDetail);
    }

    public static CommerceOsException validationFailed(
            String safeDetail, List<FieldViolation> violations) {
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
}
