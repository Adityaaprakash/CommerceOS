package com.commerceos.tenancy.internal.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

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
        List<String> reservedSubdomains) {

    public TenancyProperties {
        baseDomain = (baseDomain == null || baseDomain.isBlank()) ? "commerceos.test" : baseDomain.trim();
        internalSignatureTtl = internalSignatureTtl != null ? internalSignatureTtl : Duration.ofMinutes(2);
        internalSignatureFutureSkew =
                internalSignatureFutureSkew != null ? internalSignatureFutureSkew : Duration.ofSeconds(30);
        trustedProxyCidrs = trustedProxyCidrs == null ? List.of() : List.copyOf(trustedProxyCidrs);
        trustedInternalCidrs = trustedInternalCidrs == null ? List.of() : List.copyOf(trustedInternalCidrs);
        reservedSubdomains = reservedSubdomains == null ? List.of() : List.copyOf(reservedSubdomains);
    }
}
