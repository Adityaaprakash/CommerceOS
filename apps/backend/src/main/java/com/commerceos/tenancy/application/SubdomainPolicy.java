package com.commerceos.tenancy.application;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates managed platform storefront subdomain slugs and checks platform/reserved lists.
 */
public final class SubdomainPolicy {

    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{1,61}[a-z0-9])$");

    public static final Set<String> CANONICAL_PLATFORM_RESERVED = Set.of(
            "www",
            "api",
            "admin",
            "app",
            "auth",
            "mail",
            "noreply",
            "cdn",
            "static",
            "assets",
            "docs",
            "help",
            "support",
            "status",
            "billing",
            "webhooks",
            "internal",
            "platform",
            "shop",
            "store",
            "storefront",
            "checkout",
            "merchant",
            "commerceos",
            "health",
            "oauth",
            "sso",
            "smtp",
            "ftp");

    private SubdomainPolicy() {}

    public static String normalizeAndValidateSlug(String rawSlug, Set<String> extraReservedSlugs) {
        if (rawSlug == null || rawSlug.isBlank()) {
            throw CommerceOsException.of(ApiErrorCode.VALIDATION_FAILED, "Subdomain slug is required.");
        }
        String slug = rawSlug.trim().toLowerCase(Locale.ROOT);
        if (!SLUG_PATTERN.matcher(slug).matches() || slug.contains("--")) {
            throw CommerceOsException.of(
                    ApiErrorCode.VALIDATION_FAILED,
                    "Subdomain slug must be 3-63 lowercase alphanumeric characters or single hyphens.");
        }
        if (CANONICAL_PLATFORM_RESERVED.contains(slug)
                || (extraReservedSlugs != null && extraReservedSlugs.contains(slug))) {
            throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Subdomain slug is reserved by the platform.");
        }
        return slug;
    }

    public static String managedSubdomainHost(String normalizedSlug, String normalizedBaseDomain) {
        return HostnameNormalizer.normalizeDomainName(normalizedSlug + "." + normalizedBaseDomain);
    }
}
