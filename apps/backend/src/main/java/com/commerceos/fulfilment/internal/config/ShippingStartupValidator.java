package com.commerceos.fulfilment.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.security.EnvelopeAesGcmCodec;
import java.net.URI;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Startup fail-closed security validator for shipping KEK configuration, Shiprocket URL safety,
 * webhook rate-limit outage behavior, and fake-adapter prohibition in {@code prod}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ShippingProperties.class)
public class ShippingStartupValidator implements InitializingBean {

    private static final String OFFICIAL_SHIPROCKET_BASE = "https://apiv2.shiprocket.in";

    private final ShippingProperties properties;
    private final Environment environment;

    public ShippingStartupValidator(ShippingProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        String effectiveKey = resolveEffectiveMasterKey();
        if (effectiveKey != null && !effectiveKey.isBlank()) {
            EnvelopeAesGcmCodec.validateAes256Base64Key(effectiveKey, "commerceos.shipping.master-encryption-key");
        }
        for (Map.Entry<String, String> prev : properties.previousMasterKeys().entrySet()) {
            if (prev.getKey() == null
                    || prev.getKey().isBlank()
                    || prev.getKey().contains(":")) {
                throw new IllegalStateException("Invalid keyId in commerceos.shipping.previous-master-keys");
            }
            EnvelopeAesGcmCodec.validateAes256Base64Key(
                    prev.getValue(), "commerceos.shipping.previous-master-keys." + prev.getKey());
        }
        if (properties.activeKekId().contains(":")) {
            throw new IllegalStateException("commerceos.shipping.active-kek-id must not contain ':'");
        }
        validateBaseUrlSafety();
        if (isProdProfileActive()) {
            validateProductionRequirements(effectiveKey);
        }
    }

    private String resolveEffectiveMasterKey() {
        if (properties.masterEncryptionKey() != null
                && !properties.masterEncryptionKey().isBlank()) {
            return properties.masterEncryptionKey();
        }
        return environment.getProperty("commerceos.payments.master-encryption-key");
    }

    private void validateBaseUrlSafety() {
        String baseUrl = properties.shiprocket().baseUrl();
        URI parsed = URI.create(baseUrl);
        if (!"https".equalsIgnoreCase(parsed.getScheme())
                && !properties.shiprocket().allowCustomBaseUrl()) {
            throw new IllegalStateException(
                    "Shiprocket base URL requires https unless commerceos.shipping.shiprocket.allow-custom-base-url=true");
        }
        if (!OFFICIAL_SHIPROCKET_BASE.equalsIgnoreCase(stripTrailingSlash(baseUrl))
                && !properties.shiprocket().allowCustomBaseUrl()) {
            throw new IllegalStateException(
                    "Custom Shiprocket base URL is forbidden unless commerceos.shipping.shiprocket.allow-custom-base-url=true");
        }
    }

    private void validateProductionRequirements(String effectiveKey) {
        if (properties.fakeAdapterEnabled()) {
            throw new IllegalStateException(
                    "Deterministic fake shipping adapter is strictly forbidden in prod profile");
        }
        if (properties.shiprocket().allowCustomBaseUrl()) {
            throw new IllegalStateException(
                    "Custom Shiprocket base URL overrides are strictly forbidden in prod profile");
        }
        if (!OFFICIAL_SHIPROCKET_BASE.equalsIgnoreCase(
                stripTrailingSlash(properties.shiprocket().baseUrl()))) {
            throw new IllegalStateException("Production Shiprocket adapter must target https://apiv2.shiprocket.in");
        }
        if (properties.rateLimit().outagePolicy() != OutagePolicy.FAIL_CLOSED) {
            throw new IllegalStateException(
                    "Production profile requires FAIL_CLOSED rate-limit policy for shipping endpoints");
        }
        if (effectiveKey == null || effectiveKey.isBlank()) {
            throw new IllegalStateException(
                    "Missing required production shipping KEK: commerceos.shipping.master-encryption-key");
        }
        EnvelopeAesGcmCodec.validateAes256Base64Key(effectiveKey, "commerceos.shipping.master-encryption-key");
    }

    private boolean isProdProfileActive() {
        Set<String> profiles =
                Arrays.stream(environment.getActiveProfiles()).map(String::trim).collect(Collectors.toSet());
        return profiles.contains("prod");
    }

    private static String stripTrailingSlash(String url) {
        String trimmed = url.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
