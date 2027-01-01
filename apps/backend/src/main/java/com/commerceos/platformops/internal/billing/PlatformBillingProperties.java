package com.commerceos.platformops.internal.billing;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Isolated CommerceOS platform SaaS billing configuration ({@code commerceos.billing}).
 * Strictly separated from merchant commerce credentials ({@code commerceos.payments}).
 * Zero real provider credentials or plan IDs are hardcoded.
 */
@ConfigurationProperties(prefix = "commerceos.billing")
public record PlatformBillingProperties(
        boolean enabled,
        String provider,
        String environment,
        String activeKekId,
        String masterEncryptionKey,
        Map<String, String> previousMasterKeys,
        Duration initiationLeaseDuration,
        Duration authLinkExpiry,
        int totalCountMonthly,
        int totalCountAnnual,
        RazorpayPlatformConfig razorpay,
        WebhookConfig webhook,
        ReconciliationConfig reconciliation,
        InvoiceConfig invoice,
        RecoveryConfig recovery,
        Map<String, String> planMappings) {

    public PlatformBillingProperties(
            boolean enabled,
            String provider,
            String environment,
            String activeKekId,
            String masterEncryptionKey,
            Map<String, String> previousMasterKeys,
            Duration initiationLeaseDuration,
            Duration authLinkExpiry,
            int totalCountMonthly,
            int totalCountAnnual,
            RazorpayPlatformConfig razorpay,
            WebhookConfig webhook,
            ReconciliationConfig reconciliation,
            Map<String, String> planMappings) {
        this(
                enabled,
                provider,
                environment,
                activeKekId,
                masterEncryptionKey,
                previousMasterKeys,
                initiationLeaseDuration,
                authLinkExpiry,
                totalCountMonthly,
                totalCountAnnual,
                razorpay,
                webhook,
                reconciliation,
                null,
                null,
                planMappings);
    }

    @ConstructorBinding
    public PlatformBillingProperties {
        provider = upperOrDefault(provider, "RAZORPAY");
        environment = upperOrDefault(environment, "TEST");
        activeKekId = textOrDefault(activeKekId, "billing-kek-v1");
        previousMasterKeys = previousMasterKeys == null ? Map.of() : Map.copyOf(previousMasterKeys);
        initiationLeaseDuration = initiationLeaseDuration == null ? Duration.ofSeconds(60) : initiationLeaseDuration;
        authLinkExpiry = authLinkExpiry == null ? Duration.ofHours(24) : authLinkExpiry;
        totalCountMonthly = positiveOrDefault(totalCountMonthly, 120);
        totalCountAnnual = positiveOrDefault(totalCountAnnual, 10);
        razorpay = razorpay == null ? defaultRazorpayConfig() : razorpay;
        webhook = webhook == null ? defaultWebhookConfig() : webhook;
        reconciliation = reconciliation == null ? defaultReconciliationConfig() : reconciliation;
        invoice = invoice == null ? defaultInvoiceConfig() : invoice;
        recovery = recovery == null ? defaultRecoveryConfig() : recovery;
        planMappings = planMappings == null ? Map.of() : Map.copyOf(planMappings);
    }

    private static InvoiceConfig defaultInvoiceConfig() {
        return new InvoiceConfig("COS", "", "", "", "", 0, Duration.ofMinutes(5), true);
    }

    private static RecoveryConfig defaultRecoveryConfig() {
        return new RecoveryConfig(7, 3, 24, 72, 24, 1_500_000L);
    }

    private static String upperOrDefault(String value, String fallback) {
        return textOrDefault(value, fallback).toUpperCase(Locale.ROOT);
    }

    private static String textOrDefault(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static int positiveOrDefault(int value, int fallback) {
        return value <= 0 ? fallback : value;
    }

    private static RazorpayPlatformConfig defaultRazorpayConfig() {
        return new RazorpayPlatformConfig(
                "https://api.razorpay.com", false, "", "", "", "", Duration.ofSeconds(5), Duration.ofSeconds(10));
    }

    private static WebhookConfig defaultWebhookConfig() {
        return new WebhookConfig(262_144, 8, Duration.ofMinutes(2), 5, 300, true);
    }

    private static ReconciliationConfig defaultReconciliationConfig() {
        return new ReconciliationConfig(true, 300_000L, 25, Duration.ofMinutes(2), 8);
    }

    public Optional<String> resolveProviderPlanId(String planCode, int version, String billingInterval) {
        if (planCode == null || billingInterval == null) {
            return Optional.empty();
        }
        String key = planCode.trim().toUpperCase(Locale.ROOT)
                + ":"
                + version
                + ":"
                + billingInterval.trim().toUpperCase(Locale.ROOT);
        String mapped = planMappings.get(key);
        return (mapped == null || mapped.isBlank()) ? Optional.empty() : Optional.of(mapped.trim());
    }

    public record RazorpayPlatformConfig(
            String baseUrl,
            boolean allowCustomBaseUrl,
            String keyId,
            String keySecret,
            String webhookSecret,
            String previousWebhookSecret,
            Duration connectTimeout,
            Duration readTimeout) {

        public RazorpayPlatformConfig {
            baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "https://api.razorpay.com" : baseUrl.trim();
            connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
            readTimeout = readTimeout == null ? Duration.ofSeconds(10) : readTimeout;
        }
    }

    public record WebhookConfig(
            int maxPayloadBytes,
            int maxAttempts,
            Duration staleLeaseDuration,
            int baseRetrySeconds,
            int maxRetrySeconds,
            boolean workerEnabled) {

        public WebhookConfig {
            maxPayloadBytes = maxPayloadBytes <= 0 ? 262_144 : maxPayloadBytes;
            maxAttempts = maxAttempts <= 0 ? 8 : maxAttempts;
            staleLeaseDuration = staleLeaseDuration == null ? Duration.ofMinutes(2) : staleLeaseDuration;
            baseRetrySeconds = baseRetrySeconds <= 0 ? 5 : baseRetrySeconds;
            maxRetrySeconds = maxRetrySeconds <= 0 ? 300 : maxRetrySeconds;
        }
    }

    public record ReconciliationConfig(
            boolean enabled, long pollDelayMs, int batchSize, Duration claimLeaseDuration, int maxRecoveryAttempts) {

        public ReconciliationConfig {
            pollDelayMs = pollDelayMs <= 0 ? 300_000L : pollDelayMs;
            batchSize = batchSize <= 0 ? 25 : Math.min(batchSize, 100);
            claimLeaseDuration = claimLeaseDuration == null ? Duration.ofMinutes(2) : claimLeaseDuration;
            maxRecoveryAttempts = maxRecoveryAttempts <= 0 ? 8 : maxRecoveryAttempts;
        }
    }

    public record InvoiceConfig(
            String prefix,
            String sellerLegalName,
            String sellerGstin,
            String sellerStateCode,
            String sacCode,
            int defaultTaxRateBps,
            Duration downloadUrlTtl,
            boolean provisional) {

        public InvoiceConfig {
            prefix = textOrDefault(prefix, "COS");
            defaultTaxRateBps = Math.max(0, Math.min(defaultTaxRateBps, 10_000));
            downloadUrlTtl = downloadUrlTtl == null ? Duration.ofMinutes(5) : downloadUrlTtl;
        }
    }

    public record RecoveryConfig(
            int graceDays,
            int maxRetryAttempts,
            int baseRetryHours,
            int maxRetryHours,
            int preDebitLeadHours,
            long afaThresholdPaise) {

        public RecoveryConfig {
            graceDays = positiveOrDefault(graceDays, 7);
            maxRetryAttempts = positiveOrDefault(maxRetryAttempts, 3);
            baseRetryHours = positiveOrDefault(baseRetryHours, 24);
            maxRetryHours = positiveOrDefault(maxRetryHours, 72);
            preDebitLeadHours = positiveOrDefault(preDebitLeadHours, 24);
            afaThresholdPaise = afaThresholdPaise <= 0L ? 1_500_000L : afaThresholdPaise;
        }
    }
}
