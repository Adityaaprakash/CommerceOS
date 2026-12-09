package com.commerceos.fulfilment.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Tenant-scoped physical fulfilment shipment aggregate rooted inside {@code fulfilment}. */
public record Shipment(
        UUID id,
        UUID tenantId,
        UUID orderId,
        UUID originLocationId,
        String carrier,
        String trackingNumber,
        String trackingUrl,
        ShipmentState state,
        String operationKey,
        String addressSnapshotJson,
        long chargePaise,
        String createdBy,
        String packedBy,
        Instant packedAt,
        String dispatchedBy,
        Instant shippedAt,
        String deliveredBy,
        Instant deliveredAt,
        long version,
        Instant createdAt,
        Instant updatedAt,
        UUID shippingConnectionId,
        ShippingProvider provider,
        String providerOrderId,
        String providerShipmentId,
        String courierCompanyId,
        String pickupTokenNumber,
        Instant pickupScheduledAt,
        Integer providerStatusCode,
        String providerRawStatus,
        boolean manualFallback,
        String manualFallbackReason,
        Instant lastProviderSyncAt) {

    public Shipment(
            UUID id,
            UUID tenantId,
            UUID orderId,
            UUID originLocationId,
            String carrier,
            String trackingNumber,
            String trackingUrl,
            ShipmentState state,
            String operationKey,
            String addressSnapshotJson,
            long chargePaise,
            String createdBy,
            String packedBy,
            Instant packedAt,
            String dispatchedBy,
            Instant shippedAt,
            String deliveredBy,
            Instant deliveredAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {
        this(
                id,
                tenantId,
                orderId,
                originLocationId,
                carrier,
                trackingNumber,
                trackingUrl,
                state,
                operationKey,
                addressSnapshotJson,
                chargePaise,
                createdBy,
                packedBy,
                packedAt,
                dispatchedBy,
                shippedAt,
                deliveredBy,
                deliveredAt,
                version,
                createdAt,
                updatedAt,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                null,
                null);
    }

    public Shipment {
        validateIdentityAndSnapshots(
                id, tenantId, orderId, originLocationId, carrier, state, operationKey, addressSnapshotJson);
        if (chargePaise < 0L) {
            throw new IllegalArgumentException("chargePaise must be non-negative");
        }
        if (createdBy == null || createdBy.isBlank()) {
            throw new IllegalArgumentException("createdBy must not be blank");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    private static void validateIdentityAndSnapshots(
            UUID id,
            UUID tenantId,
            UUID orderId,
            UUID originLocationId,
            String carrier,
            ShipmentState state,
            String operationKey,
            String addressSnapshotJson) {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(originLocationId, "originLocationId must not be null");
        if (carrier == null || carrier.isBlank()) {
            throw new IllegalArgumentException("carrier must not be blank");
        }
        Objects.requireNonNull(state, "state must not be null");
        if (operationKey == null || operationKey.isBlank()) {
            throw new IllegalArgumentException("operationKey must not be blank");
        }
        if (addressSnapshotJson == null || addressSnapshotJson.isBlank()) {
            throw new IllegalArgumentException("addressSnapshotJson must not be blank");
        }
    }
}
