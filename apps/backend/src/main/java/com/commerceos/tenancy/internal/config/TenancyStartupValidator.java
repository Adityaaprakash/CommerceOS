package com.commerceos.tenancy.internal.config;

import com.commerceos.shared.security.IpCidrMatcher;
import com.commerceos.tenancy.application.HostnameNormalizer;
import com.commerceos.tenancy.internal.security.CidrMatcher;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Validates multi-tenancy configuration at startup and fails closed in {@code prod} if HMAC keys,
 * TLS enforcement, internal control authentication, or ingress proxy rules are unsafe.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TenancyProperties.class)
public class TenancyStartupValidator implements InitializingBean {

    private static final int MIN_SECRET_BYTES = 32;

    private final TenancyProperties properties;
    private final Environment environment;

    public TenancyStartupValidator(TenancyProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        HostnameNormalizer.normalizeDomainName(properties.baseDomain());
        CidrMatcher.parse(properties.trustedProxyCidrs());
        CidrMatcher.parse(properties.trustedInternalCidrs());

        if (properties.trustForwardedHost() && properties.trustedProxyCidrs().isEmpty()) {
            throw new IllegalStateException(
                    "commerceos.tenancy.trust-forwarded-host=true requires non-empty trusted-proxy-cidrs");
        }
        validateDurations();
        validateTlsAndRoutingConfig();
        if (hasText(properties.internalHmacSecret())) {
            requireValidBase64Key(properties.internalHmacSecret(), "commerceos.tenancy.internal-hmac-secret");
        }

        if (isProdProfileActive()) {
            validateProductionInvariants();
        }
    }

    private void validateDurations() {
        requirePositive(properties.internalSignatureTtl(), "commerceos.tenancy.internal-signature-ttl");
        if (properties.internalSignatureFutureSkew().isNegative()) {
            throw new IllegalStateException("commerceos.tenancy.internal-signature-future-skew must not be negative");
        }
        requirePositive(properties.staffInvitationTtl(), "commerceos.tenancy.staff-invitation-ttl");
        requirePositive(properties.domainChallengeTtl(), "commerceos.tenancy.domain-challenge-ttl");
        if (properties.domainChallengeTtl().compareTo(java.time.Duration.ofDays(7)) > 0) {
            throw new IllegalStateException("commerceos.tenancy.domain-challenge-ttl must not exceed 7d");
        }
        requirePositive(properties.domainVerifyRateLimitWindow(), "commerceos.tenancy.domain-verify-rate-limit-window");
    }

    private void validateTlsAndRoutingConfig() {
        if (properties.tlsAskMaxRequestsPerMinute() < 1 || properties.tlsAskMaxRequestsPerMinute() > 10_000) {
            throw new IllegalStateException(
                    "commerceos.tenancy.tls-ask-max-requests-per-minute must be between 1 and 10000");
        }
        if (hasText(properties.routingTargetCname())) {
            HostnameNormalizer.normalizeCustomDomainInput(properties.routingTargetCname());
        }
        for (String ip : properties.routingTargetIps()) {
            if (!IpCidrMatcher.isValidIpLiteral(ip == null ? "" : ip.trim())) {
                throw new IllegalStateException("Invalid IP literal in commerceos.tenancy.routing-target-ips");
            }
        }
    }

    private static void requirePositive(java.time.Duration duration, String propertyName) {
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalStateException(propertyName + " must be positive");
        }
    }

    private void validateProductionInvariants() {
        requireValidBase64Key(properties.internalHmacSecret(), "commerceos.tenancy.internal-hmac-secret");
        if (!hasText(properties.internalControlToken())
                || properties.internalControlToken().trim().length() < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "Production profile requires a high-entropy commerceos.tenancy.internal-control-token (>= 32 chars)");
        }
        if (!properties.requireTlsActive()) {
            throw new IllegalStateException("Production profile requires commerceos.tenancy.require-tls-active=true");
        }
        if (properties.allowDirectHostResolution()) {
            throw new IllegalStateException(
                    "Production profile forbids commerceos.tenancy.allow-direct-host-resolution=true");
        }
        if (properties.seedDemoTenants()) {
            throw new IllegalStateException("Production profile forbids commerceos.tenancy.seed-demo-tenants=true");
        }
        if (!hasText(properties.merchantPortalOrigin())
                || !properties.merchantPortalOrigin().startsWith("https://")) {
            throw new IllegalStateException(
                    "Production profile requires an HTTPS commerceos.tenancy.merchant-portal-origin");
        }
    }

    private boolean isProdProfileActive() {
        return Arrays.asList(environment.getActiveProfiles()).contains("prod");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static void requireValidBase64Key(String encoded, String propertyName) {
        if (!hasText(encoded)) {
            throw new IllegalStateException("Missing required production key: " + propertyName);
        }
        final byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid Base64 key configured for " + propertyName, ex);
        }
        if (decoded.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(propertyName + " must decode to at least 32 bytes (256 bits)");
        }
    }
}
