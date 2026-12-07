package com.commerceos.orders.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/** Orders module security, TTL, and rate-limit configuration properties. */
@ConfigurationProperties(prefix = "commerceos.orders")
public record OrderProperties(
        String cursorHmacKey,
        String guestTokenHmacKey,
        Duration guestOrderAccessTtl,
        Duration idempotencyTtl,
        OrderRateLimitProperties orderRateLimit) {

    public static final Duration DEFAULT_GUEST_ACCESS_TTL = Duration.ofDays(30);
    public static final Duration DEFAULT_IDEMPOTENCY_TTL = Duration.ofDays(7);

    @ConstructorBinding
    public OrderProperties {
        if (guestOrderAccessTtl == null || guestOrderAccessTtl.isNegative() || guestOrderAccessTtl.isZero()) {
            guestOrderAccessTtl = DEFAULT_GUEST_ACCESS_TTL;
        }
        if (idempotencyTtl == null || idempotencyTtl.isNegative() || idempotencyTtl.isZero()) {
            idempotencyTtl = DEFAULT_IDEMPOTENCY_TTL;
        }
        if (orderRateLimit == null) {
            orderRateLimit = OrderRateLimitProperties.defaults();
        }
    }

    public record OrderRateLimitProperties(Duration window, int maxRequestsPerIp, OutagePolicy outagePolicy) {

        public OrderRateLimitProperties {
            if (window == null || window.isNegative() || window.isZero()) {
                window = Duration.ofMinutes(1);
            }
            if (maxRequestsPerIp < 1) {
                maxRequestsPerIp = 30;
            }
            if (outagePolicy == null) {
                outagePolicy = OutagePolicy.FAIL_CLOSED;
            }
        }

        public static OrderRateLimitProperties defaults() {
            return new OrderRateLimitProperties(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED);
        }
    }
}
