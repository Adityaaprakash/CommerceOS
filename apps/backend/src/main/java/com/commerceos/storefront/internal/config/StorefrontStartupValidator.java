package com.commerceos.storefront.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.util.Arrays;
import java.util.Objects;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Validates storefront configuration at startup and forbids local demo storefront seeding in {@code prod}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(StorefrontProperties.class)
public class StorefrontStartupValidator implements InitializingBean {

    private final StorefrontProperties properties;
    private final Environment environment;

    public StorefrontStartupValidator(StorefrontProperties properties, Environment environment) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        boolean prodActive = Arrays.asList(environment.getActiveProfiles()).contains("prod");
        if (prodActive && properties.seedDemoStorefront()) {
            throw new IllegalStateException(
                    "Production profile forbids commerceos.storefront.seed-demo-storefront=true");
        }
        StorefrontProperties.RateLimitProperties rateLimit = properties.search().rateLimit();
        if (prodActive && rateLimit.redisOutagePolicy() != OutagePolicy.FAIL_CLOSED) {
            throw new IllegalStateException("Production profile requires "
                    + "commerceos.storefront.search.rate-limit.redis-outage-policy=FAIL_CLOSED");
        }
        if (rateLimit.window().isNegative() || rateLimit.window().isZero()) {
            throw new IllegalStateException("commerceos.storefront.search.rate-limit.window must be positive.");
        }
        if (rateLimit.suggestionsMaxPerIp() <= 0 || rateLimit.suggestionsMaxPerIp() > 10_000) {
            throw new IllegalStateException(
                    "commerceos.storefront.search.rate-limit.suggestions-max-per-ip is out of bounds.");
        }
    }
}
