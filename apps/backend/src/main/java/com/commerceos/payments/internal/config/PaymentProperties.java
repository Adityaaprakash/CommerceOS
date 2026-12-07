package com.commerceos.payments.internal.config;

import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Externalized configuration properties for the merchant payments module.
 */
@ConfigurationProperties(prefix = "commerceos.payments")
public record PaymentProperties(
        String activeKekId,
        String masterEncryptionKey,
        Map<String, String> previousMasterKeys,
        boolean fakeAdapterEnabled,
        Duration leaseDuration,
        Duration attemptTtl,
        Duration minRemainingHold,
        int maxReconcileAttempts,
        RateLimitConfig rateLimit,
        RazorpayConfig razorpay) {

    public PaymentProperties {
        activeKekId = (activeKekId == null || activeKekId.isBlank()) ? "kek-v1" : activeKekId.trim();
        previousMasterKeys = previousMasterKeys == null ? Map.of() : Map.copyOf(previousMasterKeys);
        leaseDuration = leaseDuration == null ? Duration.ofSeconds(60) : leaseDuration;
        attemptTtl = attemptTtl == null ? Duration.ofMinutes(15) : attemptTtl;
        minRemainingHold = minRemainingHold == null ? Duration.ofSeconds(60) : minRemainingHold;
        maxReconcileAttempts = maxReconcileAttempts <= 0 ? 5 : maxReconcileAttempts;
        rateLimit = rateLimit == null
                ? new RateLimitConfig(Duration.ofMinutes(1), 30, OutagePolicy.FAIL_CLOSED)
                : rateLimit;
        razorpay = razorpay == null
                ? new RazorpayConfig("https://api.razorpay.com", false, Duration.ofSeconds(5), Duration.ofSeconds(10))
                : razorpay;
    }

    public record RateLimitConfig(Duration window, int maxRequestsPerIp, OutagePolicy outagePolicy) {
        public RateLimitConfig {
            window = window == null ? Duration.ofMinutes(1) : window;
            maxRequestsPerIp = maxRequestsPerIp <= 0 ? 30 : maxRequestsPerIp;
            outagePolicy = outagePolicy == null ? OutagePolicy.FAIL_CLOSED : outagePolicy;
        }
    }

    public record RazorpayConfig(
            String baseUrl, boolean allowCustomBaseUrl, Duration connectTimeout, Duration readTimeout) {
        public RazorpayConfig {
            baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "https://api.razorpay.com" : baseUrl.trim();
            connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
            readTimeout = readTimeout == null ? Duration.ofSeconds(10) : readTimeout;
        }
    }
}
