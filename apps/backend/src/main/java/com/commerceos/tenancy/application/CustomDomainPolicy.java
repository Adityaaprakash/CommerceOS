package com.commerceos.tenancy.application;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.net.URI;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Authoritative policy deciding whether a normalized custom hostname may be claimed by a merchant.
 *
 * <p>Blocks managed platform namespaces ({@code baseDomain} and subdomains), loopback/internal
 * reserved suffixes, control-plane origins (merchant/platform portals), and any additional
 * configuration-supplied protected domains.
 */
public final class CustomDomainPolicy {

    private static final Set<String> ALWAYS_BLOCKED_SUFFIXES =
            Set.of("localhost", "localdomain", "internal", "home.arpa", "invalid", "arpa");

    private CustomDomainPolicy() {}

    public static String validateCustomDomainCandidate(
            String rawHost,
            String baseDomain,
            Collection<String> configuredProtectedDomains,
            Collection<String> controlPlaneOrigins) {
        String normalizedHost = HostnameNormalizer.normalizeCustomDomainInput(rawHost);
        String normalizedBase = HostnameNormalizer.normalizeDomainName(baseDomain);

        if (matchesHostOrSubdomain(normalizedHost, normalizedBase)) {
            throw CommerceOsException.of(
                    ApiErrorCode.BAD_REQUEST, "Custom domain must not use the managed platform domain namespace.");
        }

        for (String blockedSuffix : ALWAYS_BLOCKED_SUFFIXES) {
            if (matchesHostOrSubdomain(normalizedHost, blockedSuffix)) {
                throw CommerceOsException.of(
                        ApiErrorCode.BAD_REQUEST, "Reserved, loopback, or internal hostnames are not permitted.");
            }
        }

        Set<String> protectedHosts = collectProtectedHosts(configuredProtectedDomains, controlPlaneOrigins);
        for (String protectedHost : protectedHosts) {
            if (matchesHostOrSubdomain(normalizedHost, protectedHost)) {
                throw CommerceOsException.of(
                        ApiErrorCode.BAD_REQUEST, "Protected platform or control-plane hostnames are not permitted.");
            }
        }

        return normalizedHost;
    }

    /**
     * Checks whether an already-normalized hostname is a loopback/internal suffix, the bare apex
     * {@code baseDomain}, a configured protected domain, or a control-plane portal origin host.
     * Unlike {@link #validateCustomDomainCandidate}, valid tenant subdomains under
     * {@code baseDomain} (e.g. {@code kitroom.commerceos.in}) return {@code false}.
     */
    public static boolean isProtectedOrPlatformHost(
            String normalizedHost,
            String baseDomain,
            Collection<String> configuredProtectedDomains,
            Collection<String> controlPlaneOrigins) {
        if (normalizedHost == null || normalizedHost.isBlank()) {
            return true;
        }
        String cleanHost = normalizedHost.trim().toLowerCase(Locale.ROOT);
        String normalizedBase = HostnameNormalizer.normalizeDomainName(baseDomain);
        if (cleanHost.equals(normalizedBase)) {
            return true;
        }
        for (String blockedSuffix : ALWAYS_BLOCKED_SUFFIXES) {
            if (matchesHostOrSubdomain(cleanHost, blockedSuffix)) {
                return true;
            }
        }
        for (String protectedHost : collectProtectedHosts(configuredProtectedDomains, controlPlaneOrigins)) {
            if (matchesHostOrSubdomain(cleanHost, protectedHost)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> collectProtectedHosts(
            Collection<String> configuredProtectedDomains, Collection<String> controlPlaneOrigins) {
        Set<String> protectedHosts = new LinkedHashSet<>();
        if (configuredProtectedDomains != null) {
            for (String entry : configuredProtectedDomains) {
                addNormalizedIfPresent(protectedHosts, entry);
            }
        }
        if (controlPlaneOrigins != null) {
            for (String origin : controlPlaneOrigins) {
                addOriginHostIfPresent(protectedHosts, origin);
            }
        }
        return protectedHosts;
    }

    static boolean matchesHostOrSubdomain(String normalizedHost, String suffix) {
        if (suffix == null || suffix.isBlank()) {
            return false;
        }
        String cleanSuffix = suffix.trim().toLowerCase(Locale.ROOT);
        return normalizedHost.equals(cleanSuffix) || normalizedHost.endsWith("." + cleanSuffix);
    }

    private static void addNormalizedIfPresent(Set<String> target, String rawEntry) {
        if (rawEntry == null || rawEntry.isBlank()) {
            return;
        }
        String cleaned = rawEntry.trim().toLowerCase(Locale.ROOT);
        if (cleaned.startsWith("*.")) {
            cleaned = cleaned.substring(2);
        }
        if (cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (!cleaned.isEmpty()) {
            target.add(cleaned);
        }
    }

    private static void addOriginHostIfPresent(Set<String> target, String rawOrigin) {
        if (rawOrigin == null || rawOrigin.isBlank()) {
            return;
        }
        try {
            URI uri = URI.create(rawOrigin.trim());
            if (uri.getHost() != null && !uri.getHost().isBlank()) {
                target.add(uri.getHost().toLowerCase(Locale.ROOT));
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid control-plane origin entries are ignored here; startup validators handle origin config.
        }
    }
}
