package com.commerceos.tenancy.internal.security;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.shared.security.TrustedTenantContextPort;
import com.commerceos.tenancy.application.HostnameNormalizer;
import com.commerceos.tenancy.application.HostnameNormalizer.NormalizedHostPort;
import com.commerceos.tenancy.application.TenantModels.DomainStatus;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.application.TenantModels.TlsStatus;
import com.commerceos.tenancy.application.TenantModels.VerifiedDomainLookup;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * Authoritative {@link TrustedTenantContextPort} resolving storefront tenancy strictly from
 * HMAC-signed {@code X-Internal-Tenant-Host}, trusted proxy CIDR {@code X-Forwarded-Host}, or
 * explicitly opted-in local development direct {@code Host} routing.
 *
 * <p>Never trusts client-controlled {@code X-Tenant-Id}, ignores {@code X-Forwarded-Host} from
 * untrusted callers, and enforces {@code VERIFIED}, active/restricted tenant status,
 * {@code storefront_published}, and TLS readiness policy via {@code rls_lookup_owner}.
 */
@Service
public class TenantHostResolver implements TrustedTenantContextPort {

    public static final String HEADER_X_TENANT_ID = "X-Tenant-Id";
    private static final String RESOLVED_ATTR = TenantHostResolver.class.getName() + ".RESOLVED";

    private final TenancyJdbcRepository repository;
    private final InternalHostSignatureVerifier signatureVerifier;
    private final TenancyProperties properties;
    private final Environment environment;
    private final CidrMatcher trustedProxyCidrs;

    public TenantHostResolver(
            TenancyJdbcRepository repository,
            InternalHostSignatureVerifier signatureVerifier,
            TenancyProperties properties,
            Environment environment) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.signatureVerifier = Objects.requireNonNull(signatureVerifier, "signatureVerifier must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        this.trustedProxyCidrs = CidrMatcher.parse(properties.trustedProxyCidrs());
    }

    @Override
    public Optional<ResolvedTenantContext> resolveTrustedStorefrontTenant(HttpServletRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        Object cached = request.getAttribute(RESOLVED_ATTR);
        if (cached instanceof ResolvedTenantContext resolved) {
            assertNoClientTenantOverride(request);
            return Optional.of(resolved);
        }

        Optional<ResolvedTenantContext> resolved = resolveInternal(request);
        resolved.ifPresent(ctx -> request.setAttribute(RESOLVED_ATTR, ctx));
        return resolved;
    }

    private Optional<ResolvedTenantContext> resolveInternal(HttpServletRequest request) {
        if (hasAnyInternalHeader(request)) {
            return Optional.of(resolveSignedInternalHost(request));
        }

        if (properties.trustForwardedHost() && trustedProxyCidrs.matches(request.getRemoteAddr())) {
            String forwardedHost = singleHeaderOrThrow(request, "X-Forwarded-Host");
            if (forwardedHost != null) {
                return resolveValidatedStorefrontHost(request, forwardedHost, true);
            }
        }

        if (properties.allowDirectHostResolution()) {
            String hostHeader = singleHeaderOrThrow(request, "Host");
            String candidate = hostHeader != null ? hostHeader : request.getServerName();
            if (candidate != null && !candidate.isBlank()) {
                return resolveValidatedStorefrontHost(request, candidate, false);
            }
        }

        return Optional.empty();
    }

    private ResolvedTenantContext resolveSignedInternalHost(HttpServletRequest request) {
        String rawHost = requireSingleHeader(request, InternalHostSignatureVerifier.HEADER_INTERNAL_HOST);
        String rawTimestamp = requireSingleHeader(request, InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP);
        String rawSignature = requireSingleHeader(request, InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE);

        boolean validSig = signatureVerifier.verify(
                request.getMethod(), request.getRequestURI(), rawHost, rawTimestamp, rawSignature);
        if (!validSig) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Invalid or expired internal tenant signature.");
        }
        assertNoClientTenantOverride(request);

        NormalizedHostPort parsed = parseHostHeaderOrThrow(rawHost);
        if (properties.trustForwardedHost() && trustedProxyCidrs.matches(request.getRemoteAddr())) {
            String forwarded = singleHeaderOrThrow(request, "X-Forwarded-Host");
            if (forwarded != null) {
                NormalizedHostPort parsedFwd = parseHostHeaderOrThrow(forwarded);
                if (!parsedFwd.host().equals(parsed.host())) {
                    throw CommerceOsException.of(
                            ApiErrorCode.TENANCY_NOT_RESOLVED, "Conflicting forwarded and internal tenant hosts.");
                }
            }
        }

        VerifiedDomainLookup lookup = requireEligibleVerifiedDomain(parsed.host());
        String scheme = properties.requireTlsActive() ? "https" : resolveSignedProtoOrHttps(request);
        String origin = buildCanonicalOrigin(scheme, lookup.normalizedHost(), parsed.port());
        return new ResolvedTenantContext(lookup.tenantId(), origin, lookup.storefrontPublished());
    }

    private Optional<ResolvedTenantContext> resolveValidatedStorefrontHost(
            HttpServletRequest request, String rawHostHeader, boolean trustedIngress) {
        NormalizedHostPort parsed = parseHostOrNull(rawHostHeader);
        if (parsed == null) {
            return Optional.empty();
        }
        if (isNonStorefrontControlHost(parsed.host())) {
            return Optional.empty();
        }

        Optional<VerifiedDomainLookup> maybeLookup = repository.resolveVerifiedDomainViaLookupFn(parsed.host());
        if (maybeLookup.isEmpty()) {
            String managedSuffix = "." + HostnameNormalizer.normalizeDomainName(properties.baseDomain());
            if (parsed.host().endsWith(managedSuffix)) {
                throw CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED, "Unknown or unverified storefront domain.");
            }
            return Optional.empty();
        }

        assertNoClientTenantOverride(request);
        VerifiedDomainLookup lookup = validateEligibilityOrThrow(maybeLookup.get());
        String scheme = resolveDirectOrForwardedScheme(request, trustedIngress);
        Integer port = trustedIngress ? parsed.port() : requestPortOrNull(request, parsed.port());
        String origin = buildCanonicalOrigin(scheme, lookup.normalizedHost(), port);
        return Optional.of(new ResolvedTenantContext(lookup.tenantId(), origin, lookup.storefrontPublished()));
    }

    private VerifiedDomainLookup requireEligibleVerifiedDomain(String normalizedHost) {
        VerifiedDomainLookup lookup = repository
                .resolveVerifiedDomainViaLookupFn(normalizedHost)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront domain is not verified or unknown."));
        return validateEligibilityOrThrow(lookup);
    }

    private VerifiedDomainLookup validateEligibilityOrThrow(VerifiedDomainLookup lookup) {
        if (lookup.domainStatus() != DomainStatus.VERIFIED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront domain verification is incomplete.");
        }
        if (lookup.tenantStatus() != TenantStatus.ACTIVE && lookup.tenantStatus() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Tenant workspace is not active for storefront routing.");
        }
        if (!lookup.storefrontPublished()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront has not been published for live access.");
        }
        if (lookup.domainType() == com.commerceos.tenancy.application.TenantModels.DomainType.CUSTOM
                && !lookup.routingEnabled()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Custom storefront domain is not active for routing.");
        }
        if (properties.requireTlsActive() && lookup.tlsStatus() != TlsStatus.ACTIVE) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Verified domain TLS certificate is not active.");
        }
        return lookup;
    }

    private boolean isNonStorefrontControlHost(String host) {
        if ("localhost".equals(host) || "127.0.0.1".equals(host)) {
            return true;
        }
        Binder binder = Binder.get(environment);
        for (String propertyName :
                List.of("commerceos.auth.trusted-origins.merchant", "commerceos.auth.trusted-origins.platform")) {
            List<String> origins =
                    binder.bind(propertyName, Bindable.listOf(String.class)).orElse(List.of());
            for (String origin : origins) {
                if (origin != null && matchesHost(origin.trim(), host)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesHost(String rawOrigin, String host) {
        if (rawOrigin.isEmpty()) {
            return false;
        }
        try {
            URI uri = URI.create(rawOrigin);
            return uri.getHost() != null && uri.getHost().equalsIgnoreCase(host);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static void assertNoClientTenantOverride(HttpServletRequest request) {
        if (request.getHeaders(HEADER_X_TENANT_ID).hasMoreElements()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Client tenant override header is forbidden on storefronts.");
        }
    }

    private static boolean hasAnyInternalHeader(HttpServletRequest request) {
        return request.getHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_HOST) != null
                || request.getHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_TIMESTAMP) != null
                || request.getHeader(InternalHostSignatureVerifier.HEADER_INTERNAL_SIGNATURE) != null;
    }

    private static String requireSingleHeader(HttpServletRequest request, String headerName) {
        String value = singleHeaderOrThrow(request, headerName);
        if (value == null || value.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Missing required internal tenant ingress header.");
        }
        return value.trim();
    }

    private static String singleHeaderOrThrow(HttpServletRequest request, String headerName) {
        List<String> values = Collections.list(request.getHeaders(headerName));
        if (values.isEmpty()) {
            return null;
        }
        if (values.size() > 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Duplicate tenant ingress headers are rejected.");
        }
        return values.getFirst().trim();
    }

    private static NormalizedHostPort parseHostHeaderOrThrow(String raw) {
        try {
            return HostnameNormalizer.normalizeRequestHostHeader(raw);
        } catch (CommerceOsException ex) {
            throw CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Malformed storefront host header.");
        }
    }

    private static NormalizedHostPort parseHostOrNull(String raw) {
        try {
            return HostnameNormalizer.normalizeRequestHostHeader(raw);
        } catch (CommerceOsException ex) {
            return null;
        }
    }

    private static String resolveSignedProtoOrHttps(HttpServletRequest request) {
        String forwardedProto = request.getHeader("X-Forwarded-Proto");
        if (forwardedProto != null && "http".equalsIgnoreCase(forwardedProto.trim())) {
            return "http";
        }
        return "https";
    }

    private String resolveDirectOrForwardedScheme(HttpServletRequest request, boolean trustedIngress) {
        if (properties.requireTlsActive()) {
            return "https";
        }
        if (trustedIngress) {
            String fwdProto = request.getHeader("X-Forwarded-Proto");
            if (fwdProto != null && !fwdProto.isBlank()) {
                return "https".equalsIgnoreCase(fwdProto.trim()) ? "https" : "http";
            }
            return "https";
        }
        return request.isSecure() ? "https" : "http";
    }

    private static Integer requestPortOrNull(HttpServletRequest request, Integer parsedPort) {
        if (parsedPort != null) {
            return parsedPort;
        }
        int serverPort = request.getServerPort();
        return serverPort > 0 ? serverPort : null;
    }

    private static String buildCanonicalOrigin(String scheme, String normalizedHost, Integer port) {
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        if (port == null
                || ("https".equals(lowerScheme) && port == 443)
                || ("http".equals(lowerScheme) && port == 80)) {
            return lowerScheme + "://" + normalizedHost;
        }
        return lowerScheme + "://" + normalizedHost + ":" + port;
    }
}
