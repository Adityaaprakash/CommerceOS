package com.commerceos.fulfilment.application;

/**
 * Explicit capability flags declared by each shipping provider adapter so orchestration remains
 * provider-neutral and checks support explicitly before attempting external courier operations.
 */
public record ShippingCapabilities(
        boolean supportsExternalShipmentCreation,
        boolean supportsCourierServiceability,
        boolean supportsAwbAssignment,
        boolean supportsPickupScheduling,
        boolean supportsTrackingLookup,
        boolean supportsCancellation,
        boolean supportsRtoWebhook) {

    public static ShippingCapabilities fullShiprocket() {
        return new ShippingCapabilities(true, true, true, true, true, true, true);
    }
}
