package com.commerceos.checkout.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import com.commerceos.shared.web.KeysetCursorCodec;
import java.util.Arrays;
import java.util.Objects;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Validates checkout HMAC keys and production rate-limit fail-closed policies at startup.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CheckoutProperties.class)
public class CheckoutStartupValidator implements InitializingBean {

    private final CheckoutProperties properties;
    private final Environment environment;

    public CheckoutStartupValidator(CheckoutProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        if (hasText(properties.cursorHmacKey())) {
            KeysetCursorCodec.decodeAndValidateKey(properties.cursorHmacKey(), "commerceos.checkout.cursor-hmac-key");
        }
        String effectiveQuoteKey = effectiveQuoteKey(properties);
        if (hasText(effectiveQuoteKey)) {
            KeysetCursorCodec.decodeAndValidateKey(effectiveQuoteKey, "commerceos.checkout.quote-hmac-key");
        }
        if (isProdProfileActive()) {
            KeysetCursorCodec.decodeAndValidateKey(properties.cursorHmacKey(), "commerceos.checkout.cursor-hmac-key");
            KeysetCursorCodec.decodeAndValidateKey(effectiveQuoteKey, "commerceos.checkout.quote-hmac-key");
            if (properties.couponProbeRateLimit().outagePolicy() != OutagePolicy.FAIL_CLOSED) {
                throw new IllegalStateException(
                        "Production profile requires FAIL_CLOSED coupon-probe rate-limit policy.");
            }
            if (properties.quoteRateLimit().outagePolicy() != OutagePolicy.FAIL_CLOSED) {
                throw new IllegalStateException(
                        "Production profile requires FAIL_CLOSED checkout quote rate-limit policy.");
            }
        }
    }

    static String effectiveQuoteKey(CheckoutProperties properties) {
        if (properties == null) {
            return null;
        }
        return hasText(properties.quoteHmacKey()) ? properties.quoteHmacKey() : properties.cursorHmacKey();
    }

    private boolean isProdProfileActive() {
        return Arrays.asList(environment.getActiveProfiles()).contains("prod");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
