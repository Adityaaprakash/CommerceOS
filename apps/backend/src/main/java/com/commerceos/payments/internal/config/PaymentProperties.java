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
        RazorpayConfig razorpay,
        WebhookConfig webhook,
        ReconciliationConfig reconciliation) {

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
        webhook =
                webhook == null ? new WebhookConfig(262_144, Duration.ofHours(24), 8, Duration.ofMinutes(2)) : webhook;
        reconciliation = reconciliation == null
                ? new ReconciliationConfig(true, 300_000L, 50, 25, Duration.ofMinutes(2), 8)
                : reconciliation;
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

    public record WebhookConfig(
            int maxPayloadBytes, Duration previousSecretGraceWindow, int maxAttempts, Duration staleLeaseDuration) {
        public WebhookConfig {
            maxPayloadBytes = maxPayloadBytes <= 0 ? 262_144 : maxPayloadBytes;
            previousSecretGraceWindow =
                    previousSecretGraceWindow == null ? Duration.ofHours(24) : previousSecretGraceWindow;
            maxAttempts = maxAttempts <= 0 ? 8 : maxAttempts;
            staleLeaseDuration = staleLeaseDuration == null ? Duration.ofMinutes(2) : staleLeaseDuration;
        }
    }

    public record ReconciliationConfig(
            boolean enabled,
            long pollDelayMs,
            int maxTenantsPerCycle,
            int perTenantBatchSize,
            Duration claimLeaseDuration,
            int maxRecoveryAttempts) {
        public ReconciliationConfig {
            pollDelayMs = pollDelayMs <= 0 ? 300_000L : pollDelayMs;
            maxTenantsPerCycle = maxTenantsPerCycle <= 0 ? 50 : Math.min(maxTenantsPerCycle, 500);
            perTenantBatchSize = perTenantBatchSize <= 0 ? 25 : Math.min(perTenantBatchSize, 100);
            claimLeaseDuration = claimLeaseDuration == null ? Duration.ofMinutes(2) : claimLeaseDuration;
            maxRecoveryAttempts = maxRecoveryAttempts <= 0 ? 8 : maxRecoveryAttempts;
        }
    }
}
