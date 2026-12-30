package com.commerceos.storefront.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties for {@code commerceos.storefront}.
 */
@ConfigurationProperties(prefix = "commerceos.storefront")
public record StorefrontProperties(
        boolean seedDemoStorefront, SearchProperties search, PreviewProperties preview, CacheProperties cache) {

    @ConstructorBinding
    public StorefrontProperties {
        if (search == null) {
            search = new SearchProperties(new RateLimitProperties(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED));
        }
        if (preview == null) {
            preview = new PreviewProperties("", Duration.ofMinutes(15), "https", null);
        }
        if (cache == null) {
            cache = new CacheProperties(true, Duration.ofSeconds(60));
        }
    }

    public StorefrontProperties(boolean seedDemoStorefront, SearchProperties search, PreviewProperties preview) {
        this(seedDemoStorefront, search, preview, new CacheProperties(true, Duration.ofSeconds(60)));
    }

    public StorefrontProperties(boolean seedDemoStorefront, SearchProperties search) {
        this(
                seedDemoStorefront,
                search,
                new PreviewProperties("", Duration.ofMinutes(15), "https", null),
                new CacheProperties(true, Duration.ofSeconds(60)));
    }

    public record CacheProperties(boolean enabled, Duration ttl) {
        public CacheProperties {
            if (ttl == null || ttl.isZero() || ttl.isNegative()) {
                ttl = Duration.ofSeconds(60);
            }
            if (ttl.compareTo(Duration.ofMinutes(5)) > 0) {
                ttl = Duration.ofMinutes(5);
            }
        }
    }

    public record PreviewProperties(
            String signingKey, Duration tokenTtl, String storefrontScheme, Integer storefrontPort) {
        public PreviewProperties {
            signingKey = signingKey == null ? "" : signingKey.trim();
            if (tokenTtl == null || tokenTtl.isZero() || tokenTtl.isNegative()) {
                tokenTtl = Duration.ofMinutes(15);
            }
            if (tokenTtl.compareTo(Duration.ofMinutes(30)) > 0) {
                tokenTtl = Duration.ofMinutes(30);
            }
            storefrontScheme = (storefrontScheme == null || storefrontScheme.isBlank())
                    ? "https"
                    : storefrontScheme.trim().toLowerCase(java.util.Locale.ROOT);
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
