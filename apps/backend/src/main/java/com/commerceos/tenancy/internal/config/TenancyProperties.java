package com.commerceos.tenancy.internal.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties governing CommerceOS multi-tenant host resolution, HMAC ingress boundary,
 * subdomain reservations, internal TLS eligibility control, and local demo tenant seeding.
 */
@ConfigurationProperties(prefix = "commerceos.tenancy")
public record TenancyProperties(
        String baseDomain,
        String internalHmacSecret,
        String internalControlToken,
        Duration internalSignatureTtl,
        Duration internalSignatureFutureSkew,
        boolean trustForwardedHost,
        List<String> trustedProxyCidrs,
        List<String> trustedInternalCidrs,
        boolean allowDirectHostResolution,
        boolean requireTlsActive,
        boolean seedDemoTenants,
        List<String> reservedSubdomains,
        String merchantPortalOrigin,
        Duration staffInvitationTtl,
        List<String> protectedCustomDomains,
        Duration domainChallengeTtl,
        int maxDomainVerifyAttemptsPerWindow,
        Duration domainVerifyRateLimitWindow,
        int tlsAskMaxRequestsPerMinute,
        String routingTargetCname,
        List<String> routingTargetIps,
        boolean requireRoutingTargetBeforeTls) {

    @ConstructorBinding
    public TenancyProperties {
        baseDomain = defaultIfBlank(baseDomain, "commerceos.test");
        internalSignatureTtl = defaultDuration(internalSignatureTtl, Duration.ofMinutes(2));
        internalSignatureFutureSkew = defaultDuration(internalSignatureFutureSkew, Duration.ofSeconds(30));
        trustedProxyCidrs = immutableList(trustedProxyCidrs);
        trustedInternalCidrs = immutableList(trustedInternalCidrs);
        reservedSubdomains = immutableList(reservedSubdomains);
        merchantPortalOrigin = trimToNull(merchantPortalOrigin);
        staffInvitationTtl = defaultDuration(staffInvitationTtl, Duration.ofHours(72));
        protectedCustomDomains = immutableList(protectedCustomDomains);
        domainChallengeTtl = defaultDuration(domainChallengeTtl, Duration.ofHours(72));
        maxDomainVerifyAttemptsPerWindow = maxDomainVerifyAttemptsPerWindow > 0 ? maxDomainVerifyAttemptsPerWindow : 10;
        domainVerifyRateLimitWindow = defaultDuration(domainVerifyRateLimitWindow, Duration.ofMinutes(15));
        tlsAskMaxRequestsPerMinute = tlsAskMaxRequestsPerMinute == 0 ? 120 : tlsAskMaxRequestsPerMinute;
        routingTargetCname = trimToNull(routingTargetCname);
        routingTargetIps = immutableList(routingTargetIps);
    }

    private static String defaultIfBlank(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static String trimToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static Duration defaultDuration(Duration value, Duration fallback) {
        return value != null ? value : fallback;
    }

    private static List<String> immutableList(List<String> values) {
        return values == null ? List.of() : List.copyOf(values);
    }

    public TenancyProperties(
            String baseDomain,
            String internalHmacSecret,
            String internalControlToken,
            Duration internalSignatureTtl,
            Duration internalSignatureFutureSkew,
            boolean trustForwardedHost,
            List<String> trustedProxyCidrs,
            List<String> trustedInternalCidrs,
            boolean allowDirectHostResolution,
            boolean requireTlsActive,
            boolean seedDemoTenants,
            List<String> reservedSubdomains,
            String merchantPortalOrigin,
            Duration staffInvitationTtl) {
        this(
                baseDomain,
                internalHmacSecret,
                internalControlToken,
                internalSignatureTtl,
                internalSignatureFutureSkew,
                trustForwardedHost,
                trustedProxyCidrs,
                trustedInternalCidrs,
                allowDirectHostResolution,
                requireTlsActive,
                seedDemoTenants,
                reservedSubdomains,
                merchantPortalOrigin,
                staffInvitationTtl,
                List.of(),
                Duration.ofHours(72),
                10,
                Duration.ofMinutes(15),
                120,
                null,
                List.of(),
                false);
    }

    public TenancyProperties(
            String baseDomain,
            String internalHmacSecret,
            String internalControlToken,
            Duration internalSignatureTtl,
            Duration internalSignatureFutureSkew,
            boolean trustForwardedHost,
            List<String> trustedProxyCidrs,
            List<String> trustedInternalCidrs,
            boolean allowDirectHostResolution,
            boolean requireTlsActive,
            boolean seedDemoTenants,
            List<String> reservedSubdomains) {
        this(
                baseDomain,
                internalHmacSecret,
                internalControlToken,
                internalSignatureTtl,
                internalSignatureFutureSkew,
                trustForwardedHost,
                trustedProxyCidrs,
                trustedInternalCidrs,
                allowDirectHostResolution,
                requireTlsActive,
                seedDemoTenants,
                reservedSubdomains,
                null,
                Duration.ofHours(72),
                List.of(),
                Duration.ofHours(72),
                10,
                Duration.ofMinutes(15),
                120,
                null,
                List.of(),
                false);
    }

    public TenancyProperties(
            String baseDomain,
            String internalHmacSecret,
            String internalControlToken,
            Duration internalSignatureTtl,
            Duration internalSignatureFutureSkew,
            boolean trustForwardedHost,
            List<String> trustedProxyCidrs,
            List<String> trustedInternalCidrs,
            boolean allowDirectHostResolution,
            boolean requireTlsActive,
            boolean seedDemoTenants,
            List<String> reservedSubdomains,
            String merchantPortalOrigin,
            Duration staffInvitationTtl,
            List<String> protectedCustomDomains,
            Duration domainChallengeTtl,
            int maxDomainVerifyAttemptsPerWindow,
            Duration domainVerifyRateLimitWindow) {
        this(
                baseDomain,
                internalHmacSecret,
                internalControlToken,
                internalSignatureTtl,
                internalSignatureFutureSkew,
                trustForwardedHost,
                trustedProxyCidrs,
                trustedInternalCidrs,
                allowDirectHostResolution,
                requireTlsActive,
                seedDemoTenants,
                reservedSubdomains,
                merchantPortalOrigin,
                staffInvitationTtl,
                protectedCustomDomains,
                domainChallengeTtl,
                maxDomainVerifyAttemptsPerWindow,
                domainVerifyRateLimitWindow,
                120,
                null,
                List.of(),
                false);
    }
}
