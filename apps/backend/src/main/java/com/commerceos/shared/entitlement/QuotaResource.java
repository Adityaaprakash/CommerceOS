package com.commerceos.shared.entitlement;

import java.util.Objects;

/**
 * Authoritative metered and feature-capped resource types enforced against {@code public.usage_counters}.
 */
public enum QuotaResource {
    PRODUCTS("max_products", "max_products", "Products", false),
    SKUS("max_skus", "max_skus", "SKUs", false),
    ADDONS("feature_addons_enabled", "feature_addons_enabled", "Add-on definitions", false),
    COUPONS("feature_coupons_enabled", "feature_coupons_enabled", "Active coupons", false),
    STAFF_SEATS("max_staff_seats", "max_staff_seats", "Staff seats", false),
    CUSTOM_DOMAINS("custom_domain_enabled", "custom_domain_enabled", "Custom domains", false),
    STORAGE_BYTES("max_storage_bytes", "max_storage_mb", "Media storage", false),
    MONTHLY_ORDERS("max_monthly_orders", "max_monthly_orders", "Monthly orders", true);

    public static final String PERIOD_LIFETIME = "LIFETIME";

    private final String counterKey;
    private final String planFeatureCode;
    private final String displayName;
    private final boolean monthly;

    QuotaResource(String counterKey, String planFeatureCode, String displayName, boolean monthly) {
        this.counterKey = Objects.requireNonNull(counterKey, "counterKey must not be null");
        this.planFeatureCode = Objects.requireNonNull(planFeatureCode, "planFeatureCode must not be null");
        this.displayName = Objects.requireNonNull(displayName, "displayName must not be null");
        this.monthly = monthly;
    }

    public String counterKey() {
        return counterKey;
    }

    public String planFeatureCode() {
        return planFeatureCode;
    }

    public String displayName() {
        return displayName;
    }

    public boolean monthly() {
        return monthly;
    }
}
