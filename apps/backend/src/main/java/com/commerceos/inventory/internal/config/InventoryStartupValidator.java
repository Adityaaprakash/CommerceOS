package com.commerceos.inventory.internal.config;

import com.commerceos.shared.web.KeysetCursorCodec;
import java.util.Arrays;
import java.util.Objects;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Validates {@code commerceos.inventory.cursor-hmac-key} at startup and fails closed in {@code prod}
 * when missing or undersized.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(InventoryProperties.class)
public class InventoryStartupValidator implements InitializingBean {

    private final InventoryProperties properties;
    private final Environment environment;

    public InventoryStartupValidator(InventoryProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        if (hasText(properties.cursorHmacKey())) {
            KeysetCursorCodec.decodeAndValidateKey(properties.cursorHmacKey(), "commerceos.inventory.cursor-hmac-key");
        }
        if (isProdProfileActive()) {
            KeysetCursorCodec.decodeAndValidateKey(properties.cursorHmacKey(), "commerceos.inventory.cursor-hmac-key");
        }
    }

    private boolean isProdProfileActive() {
        return Arrays.asList(environment.getActiveProfiles()).contains("prod");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
