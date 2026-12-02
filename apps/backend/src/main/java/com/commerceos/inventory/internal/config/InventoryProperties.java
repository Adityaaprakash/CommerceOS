package com.commerceos.inventory.internal.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for {@code commerceos.inventory}.
 */
@ConfigurationProperties(prefix = "commerceos.inventory")
public record InventoryProperties(String cursorHmacKey, ReservationExpiryProperties reservationExpiry) {

    public InventoryProperties {
        if (reservationExpiry == null) {
            reservationExpiry = ReservationExpiryProperties.defaults();
        }
    }

    public record ReservationExpiryProperties(
            boolean enabled, long pollDelayMs, int maxTenantsPerCycle, int perTenantBatchSize) {

        public static final long DEFAULT_POLL_DELAY_MS = 5_000L;
        public static final int DEFAULT_MAX_TENANTS_PER_CYCLE = 50;
        public static final int DEFAULT_PER_TENANT_BATCH_SIZE = 25;

        public ReservationExpiryProperties {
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

        public static ReservationExpiryProperties defaults() {
            return new ReservationExpiryProperties(
                    true, DEFAULT_POLL_DELAY_MS, DEFAULT_MAX_TENANTS_PER_CYCLE, DEFAULT_PER_TENANT_BATCH_SIZE);
        }
    }
}
