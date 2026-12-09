package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.domain.ShipmentState;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Request and response DTO contracts for manual merchant fulfilment APIs. */
public final class FulfilmentDtos {

    private FulfilmentDtos() {}

    @Schema(description = "Create a full or partial shipment for an eligible confirmed order")
    public record CreateShipmentRequest(
            @Size(max = 120) String carrier,
            @Size(max = 120) String trackingNumber,
            @Size(max = 512) String trackingUrl,
            @NotEmpty @Size(max = 100) @Valid List<CreateShipmentItemRequest> items) {}

    public record CreateShipmentItemRequest(
            @NotNull UUID orderItemId,
            @NotNull @Min(1) @Max(1_000_000) Integer quantity) {}

    @Schema(description = "Optional carrier and manual AWB metadata updated on shipment dispatch")
    public record DispatchShipmentRequest(
            @Size(max = 120) String carrier,
            @Size(max = 120) String trackingNumber,
            @Size(max = 512) String trackingUrl) {}

    @Schema(description = "Merchant shipment state, item allocations, and dispatch invoice reference")
    public record ShipmentResponse(
            UUID id,
            UUID orderId,
            UUID originLocationId,
            String carrier,
            String trackingNumber,
            String trackingUrl,
            ShipmentState state,
            long version,
            Instant packedAt,
            Instant shippedAt,
            Instant deliveredAt,
            UUID invoiceId,
            String invoiceNumber,
            boolean idempotentReplay,
            List<ShipmentItemResponse> items) {}

    public record ShipmentItemResponse(UUID id, UUID orderItemId, int quantity) {}

    public record OrderShipmentsResponse(UUID orderId, List<ShipmentResponse> items) {}
}
