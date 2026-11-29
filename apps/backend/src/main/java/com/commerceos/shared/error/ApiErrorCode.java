package com.commerceos.shared.error;

import java.net.URI;
import org.springframework.http.HttpStatus;

/**
 * Foundational RFC 9457 error codes for Phase 1C shared platform boundaries.
 */
public enum ApiErrorCode {
    BAD_REQUEST(HttpStatus.BAD_REQUEST, "Bad request", "bad-request"),
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Malformed request body", "malformed-request"),
    AUTHENTICATION_REQUIRED(
            HttpStatus.UNAUTHORIZED, "Authentication required", "authentication-required"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "Access denied", "forbidden"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found", "not-found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed", "method-not-allowed"),
    CONFLICT(HttpStatus.CONFLICT, "State conflict", "conflict"),
    VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_CONTENT, "Validation failed", "validation-failed"),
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
