package com.commerceos.checkout.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Checkout, pricing, and promotion module configuration properties.
 */
@ConfigurationProperties(prefix = "commerceos.checkout")
public record CheckoutProperties(
        String cursorHmacKey,
        CouponExpiryProperties couponExpiry,
        CouponProbeRateLimitProperties couponProbeRateLimit) {

    public CheckoutProperties {
        if (couponExpiry == null) {
            couponExpiry = CouponExpiryProperties.defaults();
        }
        if (couponProbeRateLimit == null) {
            couponProbeRateLimit = CouponProbeRateLimitProperties.defaults();
        }
    }

    public record CouponExpiryProperties(
            boolean enabled, long pollDelayMs, int maxTenantsPerCycle, int perTenantBatchSize) {

        public static final long DEFAULT_POLL_DELAY_MS = 5_000L;
        public static final int DEFAULT_MAX_TENANTS_PER_CYCLE = 50;
        public static final int DEFAULT_PER_TENANT_BATCH_SIZE = 25;

        public CouponExpiryProperties {
            if (pollDelayMs <= 0L) {
                pollDelayMs = DEFAULT_POLL_DELAY_MS;
            }
            if (maxTenantsPerCycle <= 0) {
                maxTenantsPerCycle = DEFAULT_MAX_TENANTS_PER_CYCLE;
            }
            if (perTenantBatchSize <= 0) {
                perTenantBatchSize = DEFAULT_PER_TENANT_BATCH_SIZE;
            }
        }

        public static CouponExpiryProperties defaults() {
            return new CouponExpiryProperties(
                    true, DEFAULT_POLL_DELAY_MS, DEFAULT_MAX_TENANTS_PER_CYCLE, DEFAULT_PER_TENANT_BATCH_SIZE);
        }
    }

    public record CouponProbeRateLimitProperties(Duration window, int maxRequestsPerActor, OutagePolicy outagePolicy) {

        public static final Duration DEFAULT_WINDOW = Duration.ofMinutes(15);
        public static final int DEFAULT_MAX_REQUESTS = 15;

        public CouponProbeRateLimitProperties {
            if (window == null || window.isZero() || window.isNegative()) {
                window = DEFAULT_WINDOW;
            }
            if (maxRequestsPerActor < 1) {
                maxRequestsPerActor = DEFAULT_MAX_REQUESTS;
            }
            if (outagePolicy == null) {
                outagePolicy = OutagePolicy.FAIL_CLOSED;
            }
        }

        public static CouponProbeRateLimitProperties defaults() {
            return new CouponProbeRateLimitProperties(DEFAULT_WINDOW, DEFAULT_MAX_REQUESTS, OutagePolicy.FAIL_CLOSED);
        }
    }
}
