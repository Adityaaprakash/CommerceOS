package com.commerceos.storefront.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for {@code commerceos.storefront}.
 */
@ConfigurationProperties(prefix = "commerceos.storefront")
public record StorefrontProperties(boolean seedDemoStorefront, SearchProperties search) {

    public StorefrontProperties {
        if (search == null) {
            search = new SearchProperties(new RateLimitProperties(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED));
        }
    }

    public record SearchProperties(RateLimitProperties rateLimit) {
        public SearchProperties {
            if (rateLimit == null) {
                rateLimit = new RateLimitProperties(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED);
            }
        }
    }

    public record RateLimitProperties(Duration window, int suggestionsMaxPerIp, OutagePolicy redisOutagePolicy) {
        public RateLimitProperties {
            if (window == null) {
                window = Duration.ofMinutes(1);
            }
            if (suggestionsMaxPerIp <= 0) {
                suggestionsMaxPerIp = 30;
            }
            if (redisOutagePolicy == null) {
                redisOutagePolicy = OutagePolicy.FAIL_CLOSED;
            }
        }
    }
}
