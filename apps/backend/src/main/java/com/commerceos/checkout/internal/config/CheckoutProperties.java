package com.commerceos.checkout.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Checkout, pricing, and promotion module configuration properties.
 */
@ConfigurationProperties(prefix = "commerceos.checkout")
public record CheckoutProperties(
        String cursorHmacKey,
        String quoteHmacKey,
        CouponExpiryProperties couponExpiry,
        CouponProbeRateLimitProperties couponProbeRateLimit,
        CartProperties cart,
        QuoteRateLimitProperties quoteRateLimit) {

    @ConstructorBinding
    public CheckoutProperties {
        if (couponExpiry == null) {
            couponExpiry = CouponExpiryProperties.defaults();
        }
        if (couponProbeRateLimit == null) {
            couponProbeRateLimit = CouponProbeRateLimitProperties.defaults();
        }
        if (cart == null) {
            cart = CartProperties.defaults();
        }
        if (quoteRateLimit == null) {
            quoteRateLimit = QuoteRateLimitProperties.defaults();
        }
    }

    public CheckoutProperties(
            String cursorHmacKey,
            CouponExpiryProperties couponExpiry,
            CouponProbeRateLimitProperties couponProbeRateLimit,
            CartProperties cart) {
        this(cursorHmacKey, null, couponExpiry, couponProbeRateLimit, cart, QuoteRateLimitProperties.defaults());
    }

    public CheckoutProperties(
            String cursorHmacKey,
            CouponExpiryProperties couponExpiry,
            CouponProbeRateLimitProperties couponProbeRateLimit) {
        this(
                cursorHmacKey,
                null,
                couponExpiry,
                couponProbeRateLimit,
                CartProperties.defaults(),
                QuoteRateLimitProperties.defaults());
    }

    public record CartProperties(
            Duration guestCartTtl,
            Duration accountCartTtl,
            int maxQuantityPerLine,
            int maxLinesPerCart,
            int maxUnitsPerCart) {

        public static final Duration DEFAULT_GUEST_TTL = Duration.ofDays(30);
        public static final Duration DEFAULT_ACCOUNT_TTL = Duration.ofDays(90);
        public static final int DEFAULT_MAX_QTY_PER_LINE = 10;
        public static final int DEFAULT_MAX_LINES_PER_CART = 25;
        public static final int DEFAULT_MAX_UNITS_PER_CART = 50;

        public CartProperties {
            guestCartTtl = defaultPositiveDuration(guestCartTtl, DEFAULT_GUEST_TTL);
            accountCartTtl = defaultPositiveDuration(accountCartTtl, DEFAULT_ACCOUNT_TTL);
            maxQuantityPerLine = clampOrDefault(maxQuantityPerLine, 1, 50, DEFAULT_MAX_QTY_PER_LINE);
            maxLinesPerCart = clampOrDefault(maxLinesPerCart, 1, 100, DEFAULT_MAX_LINES_PER_CART);
            maxUnitsPerCart = clampOrDefault(maxUnitsPerCart, maxQuantityPerLine, 500, DEFAULT_MAX_UNITS_PER_CART);
        }

        private static Duration defaultPositiveDuration(Duration candidate, Duration fallback) {
            return (candidate == null || candidate.isZero() || candidate.isNegative()) ? fallback : candidate;
        }

        private static int clampOrDefault(int value, int min, int max, int fallback) {
            return (value < min || value > max) ? fallback : value;
        }

        public static CartProperties defaults() {
            return new CartProperties(
                    DEFAULT_GUEST_TTL,
                    DEFAULT_ACCOUNT_TTL,
                    DEFAULT_MAX_QTY_PER_LINE,
                    DEFAULT_MAX_LINES_PER_CART,
                    DEFAULT_MAX_UNITS_PER_CART);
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

    public record QuoteRateLimitProperties(Duration window, int maxRequestsPerIp, OutagePolicy outagePolicy) {

        public static final Duration DEFAULT_WINDOW = Duration.ofMinutes(1);
        public static final int DEFAULT_MAX_REQUESTS = 30;

        public QuoteRateLimitProperties {
            if (window == null || window.isZero() || window.isNegative()) {
                window = DEFAULT_WINDOW;
            }
            if (maxRequestsPerIp < 1) {
                maxRequestsPerIp = DEFAULT_MAX_REQUESTS;
            }
            if (outagePolicy == null) {
                outagePolicy = OutagePolicy.FAIL_CLOSED;
            }
        }

        public static QuoteRateLimitProperties defaults() {
            return new QuoteRateLimitProperties(DEFAULT_WINDOW, DEFAULT_MAX_REQUESTS, OutagePolicy.FAIL_CLOSED);
        }
    }
}
