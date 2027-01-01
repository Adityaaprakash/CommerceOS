package com.commerceos.platformops.application;

import java.util.Locale;

/**
 * Supported SaaS subscription billing intervals (server-resolved from {@code public.plans}).
 */
public enum BillingInterval {
    MONTHLY,
    ANNUAL;

    public static BillingInterval parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Billing interval must not be blank");
        }
        return BillingInterval.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    }
}
