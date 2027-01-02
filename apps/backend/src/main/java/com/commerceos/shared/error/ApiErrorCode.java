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
    TENANT_RESTRICTED(HttpStatus.FORBIDDEN, "Workspace tenant is restricted", "tenant-restricted"),
    TENANT_SUSPENDED(HttpStatus.FORBIDDEN, "Workspace tenant is suspended", "tenant-suspended"),
    TENANT_SELECTION_REQUIRED(
            HttpStatus.BAD_REQUEST, "Tenant selection header is required", "tenant-selection-required"),
    INVALID_TENANT_SELECTION(HttpStatus.BAD_REQUEST, "Tenant selection header is invalid", "invalid-tenant-selection"),
    MEMBERSHIP_REQUIRED(HttpStatus.FORBIDDEN, "Active tenant membership required", "membership-required"),
    SUPPORT_GRANT_INVALID(HttpStatus.FORBIDDEN, "Valid active support grant required", "support-grant-invalid"),
    NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found", "not-found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed", "method-not-allowed"),
    CONFLICT(HttpStatus.CONFLICT, "State conflict", "conflict"),
    IDEMPOTENCY_CONFLICT(
            HttpStatus.CONFLICT, "Idempotency key already used with different payload", "idempotency-conflict"),
    STOCK_UNAVAILABLE(HttpStatus.CONFLICT, "Insufficient available stock", "stock-unavailable"),
    QUOTE_EXPIRED(HttpStatus.CONFLICT, "Checkout quote has expired", "quote-expired"),
    QUOTE_CHANGED(HttpStatus.CONFLICT, "Checkout quote changed", "quote-changed"),
    COUPON_INVALID(HttpStatus.CONFLICT, "Coupon is invalid or ineligible", "coupon-invalid"),
    COUPON_CAP_REACHED(HttpStatus.CONFLICT, "Coupon usage limit reached", "coupon-cap-reached"),
    INVALID_TRANSITION(HttpStatus.CONFLICT, "Invalid state transition", "invalid-transition"),
    REFUND_LIMIT_EXCEEDED(
            HttpStatus.CONFLICT, "Cumulative refund amount exceeds captured payment balance", "refund-limit-exceeded"),
    PLAN_LIMIT_REACHED(HttpStatus.CONFLICT, "Plan quota limit reached", "plan-limit-reached"),
    LAST_OWNER_CONFLICT(HttpStatus.CONFLICT, "Cannot remove or demote final active owner", "last-owner-conflict"),
    MFA_ALREADY_ENROLLED(HttpStatus.CONFLICT, "MFA is already enrolled", "mfa-already-enrolled"),
    PRECONDITION_FAILED(HttpStatus.PRECONDITION_FAILED, "Resource version conflict", "precondition-failed"),
    VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_CONTENT, "Validation failed", "validation-failed"),
    TAX_CONFIGURATION_MISSING(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "Required GST or tax rule configuration is missing",
            "tax-configuration-missing"),
    UNSUPPORTED_TAX_SCENARIO(
            HttpStatus.UNPROCESSABLE_CONTENT, "Taxation scenario is unsupported in v1", "unsupported-tax-scenario"),
    INVALID_SUPPORT_SCOPE(HttpStatus.UNPROCESSABLE_CONTENT, "Invalid support grant scope", "invalid-support-scope"),
    PAYMENT_CONNECTION_UNAVAILABLE(
            HttpStatus.CONFLICT, "Active merchant payment connection is unavailable", "payment-connection-unavailable"),
    PAYMENT_INITIATION_IN_PROGRESS(
            HttpStatus.CONFLICT, "Payment initiation is already in progress", "payment-initiation-in-progress"),
    PAYMENT_OUTCOME_UNRESOLVED(
            HttpStatus.CONFLICT, "Payment initiation outcome requires reconciliation", "payment-outcome-unresolved"),
    PAYMENT_CONFIGURATION_INVALID(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "Payment gateway configuration or credentials are invalid",
            "payment-configuration-invalid"),
    PAYMENT_VERIFICATION_FAILED(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "Payment signature or gateway verification failed",
            "payment-verification-failed"),
    SHIPPING_CONNECTION_UNAVAILABLE(
            HttpStatus.CONFLICT,
            "Active merchant shipping connection is unavailable",
            "shipping-connection-unavailable"),
    SHIPPING_OPERATION_IN_PROGRESS(
            HttpStatus.CONFLICT,
            "Shipping provider operation is already in progress",
            "shipping-operation-in-progress"),
    SHIPPING_OUTCOME_UNRESOLVED(
            HttpStatus.CONFLICT,
            "Shipping provider operation outcome requires reconciliation",
            "shipping-outcome-unresolved"),
    SHIPPING_CONFIGURATION_INVALID(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "Shipping provider configuration or credentials are invalid",
            "shipping-configuration-invalid"),
    SHIPPING_PROVIDER_UNAVAILABLE(
            HttpStatus.SERVICE_UNAVAILABLE, "External shipping provider unavailable", "shipping-provider-unavailable"),
    RATE_LIMIT_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "Rate limit exceeded", "rate-limit-exceeded"),
    AUTH_INFRASTRUCTURE_UNAVAILABLE(
            HttpStatus.SERVICE_UNAVAILABLE,
            "Authentication infrastructure unavailable",
            "auth-infrastructure-unavailable"),
    MEDIA_STORAGE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Media storage unavailable", "media-storage-unavailable"),
    PROVIDER_UNAVAILABLE(
            HttpStatus.SERVICE_UNAVAILABLE, "External payment provider unavailable", "provider-unavailable"),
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
