package com.commerceos.shared.security;

import java.util.Objects;
import java.util.UUID;

/**
 * Trusted server-verified storefront tenant context resolved from an allowlisted domain/ingress.
 */
public record ResolvedTenantContext(UUID tenantId, String canonicalOrigin, boolean storefrontPublished) {

    public ResolvedTenantContext {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (canonicalOrigin == null || canonicalOrigin.isBlank()) {
            throw new IllegalArgumentException("canonicalOrigin must not be blank");
        }
    }
}
