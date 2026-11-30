package com.commerceos.shared.error;

import java.net.URI;
import org.springframework.http.HttpStatus;

/**
 * Foundational RFC 9457 error codes for Phase 1C shared platform boundaries.
 */
public enum ApiErrorCode {
    BAD_REQUEST(HttpStatus.BAD_REQUEST, "Bad request", "bad-request"),
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Malformed request body", "malformed-request"),
    INVALID_OR_EXPIRED_TOKEN(HttpStatus.BAD_REQUEST, "Invalid or expired token", "invalid-or-expired-token"),
    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED, "Authentication required", "authentication-required"),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Invalid credentials", "invalid-credentials"),
    INVALID_MFA_CODE(HttpStatus.UNAUTHORIZED, "Invalid MFA code", "invalid-mfa-code"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "Access denied", "forbidden"),
    EMAIL_VERIFICATION_REQUIRED(HttpStatus.FORBIDDEN, "Email verification required", "email-verification-required"),
    MFA_ENROLL_REQUIRED(HttpStatus.FORBIDDEN, "MFA enrollment required", "mfa-enroll-required"),
    MFA_VERIFICATION_REQUIRED(HttpStatus.FORBIDDEN, "MFA verification required", "mfa-verification-required"),
    MFA_STEP_UP_REQUIRED(HttpStatus.FORBIDDEN, "Recent MFA step-up required", "mfa-step-up-required"),
    CSRF_INVALID(HttpStatus.FORBIDDEN, "CSRF validation failed", "csrf-invalid"),
    ORIGIN_REJECTED(HttpStatus.FORBIDDEN, "Origin validation failed", "origin-rejected"),
    AUDIENCE_MISMATCH(HttpStatus.FORBIDDEN, "Authentication audience mismatch", "audience-mismatch"),
    TENANCY_NOT_RESOLVED(HttpStatus.FORBIDDEN, "Tenant context could not be verified", "tenancy-not-resolved"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found", "not-found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed", "method-not-allowed"),
    CONFLICT(HttpStatus.CONFLICT, "State conflict", "conflict"),
    MFA_ALREADY_ENROLLED(HttpStatus.CONFLICT, "MFA is already enrolled", "mfa-already-enrolled"),
    VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_CONTENT, "Validation failed", "validation-failed"),
    RATE_LIMIT_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "Rate limit exceeded", "rate-limit-exceeded"),
    AUTH_INFRASTRUCTURE_UNAVAILABLE(
            HttpStatus.SERVICE_UNAVAILABLE,
            "Authentication infrastructure unavailable",
            "auth-infrastructure-unavailable"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error", "internal-error");

    private static final String PROBLEM_TYPE_PREFIX = "https://commerceos.example/problems/";

    private final HttpStatus status;
    private final String defaultTitle;
    private final URI typeUri;

    ApiErrorCode(HttpStatus status, String defaultTitle, String slug) {
        this.status = status;
        this.defaultTitle = defaultTitle;
        this.typeUri = URI.create(PROBLEM_TYPE_PREFIX + slug);
    }

    public HttpStatus status() {
        return status;
    }

    public String defaultTitle() {
        return defaultTitle;
    }

    public URI typeUri() {
        return typeUri;
    }
}
