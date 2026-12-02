package com.commerceos.shared.web;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantContextHolder;
import java.util.UUID;

/**
 * Shared HTTP tenant-header precondition verification helpers used by module REST controllers.
 */
public final class TenantRequestHeaders {

    private TenantRequestHeaders() {}

    public static UUID assertMatchingBoundTenant(UUID headerTenantId) {
        UUID boundTenantId = TenantContextHolder.requireCurrentTenantId();
        if (!boundTenantId.equals(headerTenantId)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TENANT_SELECTION, "Bound workspace tenant does not match X-Tenant-Id.");
        }
        return boundTenantId;
    }

    public static long parseRequiredIfMatchVersion(String rawHeader) {
        if (rawHeader == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "If-Match header containing the current ETag version is required.");
        }
        String trimmed = rawHeader.trim();
        if (trimmed.isEmpty() || "*".equals(trimmed)) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "If-Match header must specify a concrete numeric ETag version.");
        }
        if (trimmed.contains(",")) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "Ambiguous or multiple If-Match headers are not supported.");
        }
        if (trimmed.startsWith("W/") || trimmed.startsWith("w/")) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED,
                    "Weak ETags are not permitted for mutation If-Match preconditions.");
        }
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        try {
            long version = Long.parseLong(trimmed);
            if (version < 1L) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "If-Match version must be a positive integer.");
            }
            return version;
        } catch (NumberFormatException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.PRECONDITION_FAILED, "If-Match header is not a valid numeric ETag version.");
        }
    }
}
