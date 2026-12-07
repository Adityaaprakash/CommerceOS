package com.commerceos.orders.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.web.KeysetCursorCodec;
import java.util.Arrays;
import java.util.Objects;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Validates order HMAC signing keys and fail-closed production rate limiting at startup. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OrderProperties.class)
public class OrderStartupValidator implements InitializingBean {

    private final OrderProperties properties;
    private final Environment environment;

    public OrderStartupValidator(OrderProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        if (hasText(properties.cursorHmacKey())) {
            KeysetCursorCodec.decodeAndValidateKey(properties.cursorHmacKey(), "commerceos.orders.cursor-hmac-key");
        }
        String effectiveGuestKey = effectiveGuestKey(properties);
        if (hasText(effectiveGuestKey)) {
            KeysetCursorCodec.decodeAndValidateKey(effectiveGuestKey, "commerceos.orders.guest-token-hmac-key");
        }
        if (isProdProfileActive()) {
            KeysetCursorCodec.decodeAndValidateKey(properties.cursorHmacKey(), "commerceos.orders.cursor-hmac-key");
            KeysetCursorCodec.decodeAndValidateKey(effectiveGuestKey, "commerceos.orders.guest-token-hmac-key");
            if (properties.orderRateLimit().outagePolicy() != OutagePolicy.FAIL_CLOSED) {
                throw new IllegalStateException("Production profile requires FAIL_CLOSED order rate-limit policy.");
            }
        }
    }

    public static String effectiveGuestKey(OrderProperties properties) {
        if (properties == null) {
            return null;
        }
        return hasText(properties.guestTokenHmacKey()) ? properties.guestTokenHmacKey() : properties.cursorHmacKey();
    }

    private boolean isProdProfileActive() {
        return Arrays.asList(environment.getActiveProfiles()).contains("prod");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
