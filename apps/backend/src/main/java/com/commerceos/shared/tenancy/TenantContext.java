package com.commerceos.shared.tenancy;

import java.util.Objects;
import java.util.UUID;

/**
 * Immutable verified tenant context propagated for tenant-scoped request and worker execution.
 */
public record TenantContext(UUID tenantId, String tenantSlug, String canonicalOrigin, boolean storefrontPublished) {

    public TenantContext {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
    }

    public static TenantContext ofId(UUID tenantId) {
        return new TenantContext(tenantId, null, null, false);
    }
}
