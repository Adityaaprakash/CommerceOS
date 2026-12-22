package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.domain.ShippingProvider;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Safe customer-facing shipment, split item quantities, and tracking timeline contracts. */
public final class ShopperShipmentDtos {

    private ShopperShipmentDtos() {}

    public record ShopperShipmentItemView(UUID orderItemId, int quantity) {}

    public record ShopperTrackingEventView(ShipmentState mappedState, String activitySummary, Instant occurredAt) {}

    public record ShopperShipmentResponse(
            UUID id,
            UUID orderId,
            ShipmentState state,
            ShippingProvider provider,
            String carrier,
            String trackingNumber,
            String trackingUrl,
            Instant packedAt,
            Instant shippedAt,
            Instant deliveredAt,
            UUID invoiceId,
            String invoiceNumber,
            List<ShopperShipmentItemView> items,
            List<ShopperTrackingEventView> trackingEvents) {}
}
