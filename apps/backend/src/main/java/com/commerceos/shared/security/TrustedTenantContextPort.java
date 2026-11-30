package com.commerceos.shared.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;

/**
 * SPI for resolving a verified storefront tenant context from trusted ingress/host metadata.
 * Implemented by Phase 2B tenancy; fails closed (returns empty) in Phase 2A production runtime.
 */
public interface TrustedTenantContextPort {

    Optional<ResolvedTenantContext> resolveTrustedStorefrontTenant(HttpServletRequest request);
}
