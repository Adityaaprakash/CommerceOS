package com.commerceos.fulfilment.domain;

import java.time.Instant;
import java.util.UUID;

/** Append-only courier tracking timeline entry linked to a tenant-scoped shipment. */
public record ShippingTrackingEvent(
        UUID id,
        UUID tenantId,
        UUID shipmentId,
        TrackingEventSource source,
        Integer providerStatusCode,
        String providerRawStatus,
        ShipmentState mappedState,
        String activitySummary,
        String eventDedupKey,
        Instant occurredAt,
        Instant createdAt) {

    public enum TrackingEventSource {
        WEBHOOK,
        RECONCILIATION,
        MERCHANT_MANUAL
    }
}
