package com.commerceos.payments.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.net.URI;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Startup fail-closed security validator for payment KEK configuration, provider URL safety,
 * rate-limit outage behavior, and fake-adapter prohibition in {@code prod}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PaymentProperties.class)
public class PaymentStartupValidator implements InitializingBean {

    private static final int AES_256_BYTES = 32;
    private static final String OFFICIAL_RAZORPAY_BASE = "https://api.razorpay.com";

    private final PaymentProperties properties;
    private final Environment environment;

    public PaymentStartupValidator(PaymentProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        if (properties.masterEncryptionKey() != null
                && !properties.masterEncryptionKey().isBlank()) {
            validateAes256Base64Key(properties.masterEncryptionKey(), "commerceos.payments.master-encryption-key");
        }
        for (Map.Entry<String, String> prev : properties.previousMasterKeys().entrySet()) {
            if (prev.getKey() == null
                    || prev.getKey().isBlank()
                    || prev.getKey().contains(":")) {
                throw new IllegalStateException("Invalid keyId in commerceos.payments.previous-master-keys");
            }
            validateAes256Base64Key(prev.getValue(), "commerceos.payments.previous-master-keys." + prev.getKey());
        }
        if (properties.activeKekId().contains(":")) {
            throw new IllegalStateException("commerceos.payments.active-kek-id must not contain ':'");
        }
        validateBaseUrlSafety();
        if (isProdProfileActive()) {
            validateProductionRequirements();
        }
    }

    private void validateBaseUrlSafety() {
        String baseUrl = properties.razorpay().baseUrl();
        URI parsed = URI.create(baseUrl);
        if (!"https".equalsIgnoreCase(parsed.getScheme())
                && !properties.razorpay().allowCustomBaseUrl()) {
            throw new IllegalStateException(
                    "Razorpay base URL requires https unless commerceos.payments.razorpay.allow-custom-base-url=true");
        }
        if (!OFFICIAL_RAZORPAY_BASE.equalsIgnoreCase(stripTrailingSlash(baseUrl))
                && !properties.razorpay().allowCustomBaseUrl()) {
            throw new IllegalStateException(
                    "Custom Razorpay base URL is forbidden unless commerceos.payments.razorpay.allow-custom-base-url=true");
        }
    }

    private void validateProductionRequirements() {
        if (properties.fakeAdapterEnabled()) {
            throw new IllegalStateException("Deterministic fake payment adapter is strictly forbidden in prod profile");
        }
        if (properties.razorpay().allowCustomBaseUrl()) {
            throw new IllegalStateException(
                    "Custom Razorpay base URL overrides are strictly forbidden in prod profile");
        }
        if (!OFFICIAL_RAZORPAY_BASE.equalsIgnoreCase(
                stripTrailingSlash(properties.razorpay().baseUrl()))) {
            throw new IllegalStateException("Production Razorpay adapter must target https://api.razorpay.com");
        }
        if (properties.rateLimit().outagePolicy() != OutagePolicy.FAIL_CLOSED) {
            throw new IllegalStateException(
                    "Production profile requires FAIL_CLOSED rate-limit policy for payment endpoints");
        }
        if (properties.masterEncryptionKey() == null
                || properties.masterEncryptionKey().isBlank()) {
            throw new IllegalStateException(
                    "Missing required production payment KEK: commerceos.payments.master-encryption-key");
        }
        validateAes256Base64Key(properties.masterEncryptionKey(), "commerceos.payments.master-encryption-key");
    }

    private boolean isProdProfileActive() {
        Set<String> profiles =
                Arrays.stream(environment.getActiveProfiles()).map(String::trim).collect(Collectors.toSet());
        return profiles.contains("prod");
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    public static byte[] validateAes256Base64Key(String rawKey, String propertyName) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new IllegalStateException("Missing encryption key for " + propertyName);
        }
        final byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(rawKey.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid Base64 encryption key for " + propertyName, ex);
        }
        if (decoded.length != AES_256_BYTES) {
            throw new IllegalStateException("Encryption key " + propertyName + " must decode to 32 bytes (256 bits)");
        }
        return decoded;
    }
}
