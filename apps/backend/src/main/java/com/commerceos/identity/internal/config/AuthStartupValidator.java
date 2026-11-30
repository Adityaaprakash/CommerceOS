package com.commerceos.identity.internal.config;

import java.net.URI;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Validates security invariants for {@link AuthProperties} at startup and fails closed
 * in {@code prod} if mandatory cryptographic keys, secure cookies, or origin lists are missing.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AuthProperties.class)
public class AuthStartupValidator implements InitializingBean {

    private static final int AES_256_BYTES = 32;
    private static final int MIN_ARGON2_MEMORY_KB = 19456;
    private static final int MIN_ARGON2_ITERATIONS = 2;

    private final AuthProperties properties;
    private final Environment environment;

    public AuthStartupValidator(AuthProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        validateDisjointOrigins();
        if (isProdProfileActive()) {
            validateProductionRequirements();
        }
    }

    private void validateDisjointOrigins() {
        Set<String> merchantOrigins =
                normalizeOrigins(properties.trustedOrigins().merchant());
        Set<String> platformOrigins =
                normalizeOrigins(properties.trustedOrigins().platform());
        Set<String> shopperOrigins =
                normalizeOrigins(properties.trustedOrigins().shopper());

        assertNoIntersection(merchantOrigins, platformOrigins, "merchant", "platform");
        assertNoIntersection(merchantOrigins, shopperOrigins, "merchant", "shopper");
        assertNoIntersection(platformOrigins, shopperOrigins, "platform", "shopper");
    }

    private void validateProductionRequirements() {
        if (!properties.cookie().secure()) {
            throw new IllegalStateException("Production profile requires commerceos.auth.cookie.secure=true");
        }
        if (properties.rateLimit().redisOutagePolicy() != AuthProperties.OutagePolicy.FAIL_CLOSED) {
            throw new IllegalStateException("Production profile requires FAIL_CLOSED Redis rate-limit policy");
        }
        requireValidKey(properties.mfaEncryptionKey(), "commerceos.auth.mfa-encryption-key");
        requireValidKey(properties.csrfHmacKey(), "commerceos.auth.csrf-hmac-key");
        if (properties.trustedOrigins().merchant().isEmpty()
                || properties.trustedOrigins().platform().isEmpty()) {
            throw new IllegalStateException(
                    "Production profile requires non-empty trusted origins for merchant and platform audiences");
        }
        if (properties.password().memoryKb() < MIN_ARGON2_MEMORY_KB
                || properties.password().iterations() < MIN_ARGON2_ITERATIONS
                || properties.password().parallelism() < 1) {
            throw new IllegalStateException("Production Argon2id parameters fall below minimum OWASP baseline");
        }
    }

    private boolean isProdProfileActive() {
        return Arrays.asList(environment.getActiveProfiles()).contains("prod");
    }

    private static void requireValidKey(String encodedKey, String propertyName) {
        if (encodedKey == null || encodedKey.isBlank()) {
            throw new IllegalStateException("Missing required production key: " + propertyName);
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encodedKey.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid Base64 key configured for " + propertyName, ex);
        }
        if (decoded.length < AES_256_BYTES) {
            throw new IllegalStateException(propertyName + " must decode to at least 32 bytes (256 bits)");
        }
    }

    private static Set<String> normalizeOrigins(List<String> rawOrigins) {
        Set<String> normalized = new HashSet<>();
        for (String raw : rawOrigins) {
            if (raw != null && !raw.isBlank()) {
                normalized.add(canonicalOrigin(raw));
            }
        }
        return normalized;
    }

    public static String canonicalOrigin(String origin) {
        URI uri = URI.create(origin.trim());
        if (uri.getScheme() == null || uri.getHost() == null) {
            throw new IllegalArgumentException("Invalid origin URI: " + origin);
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port == -1 || ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80)) {
            return scheme + "://" + host;
        }
        return scheme + "://" + host + ":" + port;
    }

    private static void assertNoIntersection(Set<String> a, Set<String> b, String labelA, String labelB) {
        for (String origin : a) {
            if (b.contains(origin)) {
                throw new IllegalStateException("Trusted origin cannot belong to multiple audiences (" + labelA + " & "
                        + labelB + "): " + origin);
            }
        }
    }
}
