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
}
