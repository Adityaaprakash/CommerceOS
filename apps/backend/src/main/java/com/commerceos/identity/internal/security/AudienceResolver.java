package com.commerceos.identity.internal.security;

import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.config.AuthStartupValidator;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.shared.security.TrustedTenantContextPort;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Component;

/**
 * Resolves the target {@link AuthAudience} and optional {@link ResolvedTenantContext} strictly from
 * allowlisted request origins or verified ingress hosts. Rejects missing/{@code null} origins on
 * mutations and never trusts arbitrary {@code X-Tenant-Id} or unverified client headers.
 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class AudienceResolver {

    public record ResolvedRequestBoundary(
            AuthAudience audience, String canonicalOrigin, ResolvedTenantContext tenantContext) {}

    private final AuthProperties properties;
    private final ObjectProvider<TrustedTenantContextPort> tenantContextProvider;

    public AudienceResolver(AuthProperties properties, ObjectProvider<TrustedTenantContextPort> tenantContextProvider) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.tenantContextProvider =
                Objects.requireNonNull(tenantContextProvider, "tenantContextProvider must not be null");
    }

    public ResolvedRequestBoundary resolveForMutation(HttpServletRequest request) {
        String rawOrigin = request.getHeader("Origin");
        if (rawOrigin == null || rawOrigin.isBlank() || "null".equalsIgnoreCase(rawOrigin.trim())) {
            throw CommerceOsException.of(ApiErrorCode.ORIGIN_REJECTED, "Trusted Origin header is required.");
        }
        String origin = parseOriginSafely(rawOrigin);
        Optional<ResolvedTenantContext> trustedTenant = resolveStorefrontTenant(request);
        if (trustedTenant.isPresent()) {
            return resolveShopperOrigin(origin, trustedTenant.get());
        }
        return resolveOriginWithoutTenant(origin);
    }

    public ResolvedRequestBoundary resolveForSafeRead(HttpServletRequest request) {
        String rawOrigin = request.getHeader("Origin");
        Optional<ResolvedTenantContext> trustedTenant = resolveStorefrontTenant(request);
        if (rawOrigin != null && !rawOrigin.isBlank()) {
            if ("null".equalsIgnoreCase(rawOrigin.trim())) {
                throw CommerceOsException.of(ApiErrorCode.ORIGIN_REJECTED, "Null Origin header is rejected.");
            }
            String origin = parseOriginSafely(rawOrigin);
            if (trustedTenant.isPresent()) {
                return resolveShopperOrigin(origin, trustedTenant.get());
            }
            return resolveOriginWithoutTenant(origin);
        }
        if (trustedTenant.isPresent()) {
            ResolvedTenantContext ctx = trustedTenant.get();
            return new ResolvedRequestBoundary(
                    AuthAudience.SHOPPER, AuthStartupValidator.canonicalOrigin(ctx.canonicalOrigin()), ctx);
        }
        return resolveFromServerHost(request);
    }

    public String requireTrustedOriginForEmailLinks(AuthAudience audience, ResolvedTenantContext tenantContext) {
        if (audience == AuthAudience.SHOPPER) {
            if (tenantContext == null) {
                throw CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenant context is required.");
            }
            return AuthStartupValidator.canonicalOrigin(tenantContext.canonicalOrigin());
        }
        var configured = audience == AuthAudience.MERCHANT
                ? properties.trustedOrigins().merchant()
                : properties.trustedOrigins().platform();
        if (configured.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE,
                    "Trusted origin is not configured for " + audience + ".");
        }
        return AuthStartupValidator.canonicalOrigin(configured.getFirst());
    }

    private ResolvedRequestBoundary resolveShopperOrigin(String origin, ResolvedTenantContext ctx) {
        String expectedTenantOrigin = AuthStartupValidator.canonicalOrigin(ctx.canonicalOrigin());
        if (origin.equals(expectedTenantOrigin)) {
            return new ResolvedRequestBoundary(AuthAudience.SHOPPER, origin, ctx);
        }
        Map<String, AuthAudience> origins = configuredOriginMap();
        if (origins.get(origin) == AuthAudience.SHOPPER) {
            return new ResolvedRequestBoundary(AuthAudience.SHOPPER, origin, ctx);
        }
        throw CommerceOsException.of(ApiErrorCode.ORIGIN_REJECTED, "Origin does not match trusted storefront tenant.");
    }

    private ResolvedRequestBoundary resolveOriginWithoutTenant(String origin) {
        Map<String, AuthAudience> origins = configuredOriginMap();
        AuthAudience matched = origins.get(origin);
        if (matched == null) {
            throw CommerceOsException.of(ApiErrorCode.ORIGIN_REJECTED, "Request origin is not allowlisted.");
        }
        if (matched == AuthAudience.SHOPPER) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenancy is not resolved for shopper requests.");
        }
        return new ResolvedRequestBoundary(matched, origin, null);
    }

    private Optional<ResolvedTenantContext> resolveStorefrontTenant(HttpServletRequest request) {
        TrustedTenantContextPort port = tenantContextProvider.getIfAvailable();
        return port == null ? Optional.empty() : port.resolveTrustedStorefrontTenant(request);
    }

    private ResolvedRequestBoundary resolveFromServerHost(HttpServletRequest request) {
        String host = request.getServerName();
        int port = request.getServerPort();
        if (host == null || host.isBlank()) {
            throw CommerceOsException.of(ApiErrorCode.ORIGIN_REJECTED, "Request host could not be resolved.");
        }
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, AuthAudience> entry : configuredOriginMap().entrySet()) {
            URI uri = URI.create(entry.getKey());
            int originPort = effectivePort(uri);
            if (uri.getHost().equalsIgnoreCase(normalizedHost) && (port <= 0 || originPort == port)) {
                if (entry.getValue() == AuthAudience.SHOPPER) {
                    throw CommerceOsException.of(
                            ApiErrorCode.TENANCY_NOT_RESOLVED,
                            "Storefront tenancy is not resolved for shopper requests.");
                }
                return new ResolvedRequestBoundary(entry.getValue(), entry.getKey(), null);
            }
        }
        throw CommerceOsException.of(ApiErrorCode.ORIGIN_REJECTED, "Request host/origin is not allowlisted.");
    }

    private Map<String, AuthAudience> configuredOriginMap() {
        Map<String, AuthAudience> map = new HashMap<>();
        properties
                .trustedOrigins()
                .merchant()
                .forEach(o -> map.put(AuthStartupValidator.canonicalOrigin(o), AuthAudience.MERCHANT));
        properties
                .trustedOrigins()
                .platform()
                .forEach(o -> map.put(AuthStartupValidator.canonicalOrigin(o), AuthAudience.PLATFORM));
        properties
                .trustedOrigins()
                .shopper()
                .forEach(o -> map.put(AuthStartupValidator.canonicalOrigin(o), AuthAudience.SHOPPER));
        return map;
    }

    private static String parseOriginSafely(String rawOrigin) {
        try {
            return AuthStartupValidator.canonicalOrigin(rawOrigin);
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.of(ApiErrorCode.ORIGIN_REJECTED, "Malformed Origin header.");
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
}
