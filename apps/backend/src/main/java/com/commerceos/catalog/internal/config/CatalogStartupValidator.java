package com.commerceos.catalog.internal.config;

import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Validates catalog security configuration at startup and fails closed in {@code prod}
 * if the cursor-signing HMAC key is missing/weak or demo catalog seeding is enabled.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CatalogProperties.class)
public class CatalogStartupValidator implements InitializingBean {

    public static final int MIN_CURSOR_KEY_BYTES = 32;

    private final CatalogProperties properties;
    private final Environment environment;

    public CatalogStartupValidator(CatalogProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        if (hasText(properties.cursorHmacKey())) {
            requireValidBase64Key(properties.cursorHmacKey(), "commerceos.catalog.cursor-hmac-key");
        }
        if (isProdProfileActive()) {
            requireValidBase64Key(properties.cursorHmacKey(), "commerceos.catalog.cursor-hmac-key");
            if (properties.seedDemoCatalog()) {
                throw new IllegalStateException("Production profile forbids commerceos.catalog.seed-demo-catalog=true");
            }
        }
    }

    private boolean isProdProfileActive() {
        return Arrays.asList(environment.getActiveProfiles()).contains("prod");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public static byte[] decodeAndValidateKey(String encodedKey, String propertyName) {
        if (!hasText(encodedKey)) {
            throw new IllegalStateException("Missing required key: " + propertyName);
        }
        final byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encodedKey.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid Base64 key configured for " + propertyName, ex);
        }
        if (decoded.length < MIN_CURSOR_KEY_BYTES) {
            throw new IllegalStateException(
                    propertyName + " must decode to at least " + MIN_CURSOR_KEY_BYTES + " bytes (256 bits)");
        }
        return decoded;
    }

    private static void requireValidBase64Key(String encodedKey, String propertyName) {
        decodeAndValidateKey(encodedKey, propertyName);
    }
}
