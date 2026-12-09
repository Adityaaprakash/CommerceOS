package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.domain.ShippingTrackingEvent.TrackingEventSource;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Request and response DTO contracts for merchant fulfilment and Shiprocket orchestration APIs. */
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

    @JsonIgnoreProperties(ignoreUnknown = false)
    @Schema(description = "Optional parcel box overrides when registering an existing shipment with Shiprocket")
    public record CreateShiprocketShipmentRequest(
            ShippingMode mode,
            @DecimalMin("0.5") @DecimalMax("500.0") BigDecimal lengthCm,
            @DecimalMin("0.5") @DecimalMax("500.0") BigDecimal breadthCm,
            @DecimalMin("0.5") @DecimalMax("500.0") BigDecimal heightCm,
            @Size(max = 120) String comment) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    @Schema(description = "Optional courier selection when assigning an AWB via Shiprocket")
    public record AssignShiprocketAwbRequest(@Min(1) Long courierCompanyId) {}

    public record ShiprocketServiceabilityResponse(
            UUID shipmentId,
            String pickupPostcode,
            String deliveryPostcode,
            BigDecimal weightKg,
            boolean cod,
            List<ShippingProviderPort.CourierOption> couriers) {}

    @Schema(
            description =
                    "Merchant shipment state, item allocations, provider tracking, and dispatch invoice reference")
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
            List<ShipmentItemResponse> items,
            ShippingProvider provider,
            String providerOrderId,
            String providerShipmentId,
            String courierCompanyId,
            String pickupTokenNumber,
            Instant pickupScheduledAt,
            String providerRawStatus,
            boolean manualFallback) {

        public ShipmentResponse(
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
                List<ShipmentItemResponse> items) {
            this(
                    id,
                    orderId,
                    originLocationId,
                    carrier,
                    trackingNumber,
                    trackingUrl,
                    state,
                    version,
                    packedAt,
                    shippedAt,
                    deliveredAt,
                    invoiceId,
                    invoiceNumber,
                    idempotentReplay,
                    items,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    false);
        }
    }

    public record ShipmentItemResponse(UUID id, UUID orderItemId, int quantity) {}

    public record OrderShipmentsResponse(UUID orderId, List<ShipmentResponse> items) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    @Schema(description = "Mark a dispatched shipment with a carrier or delivery exception")
    public record RecordShipmentExceptionRequest(
            @Size(max = 64) String reasonCode,
            @Size(max = 240) String notes) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    @Schema(description = "Initiate RTO or confirm physical Return-To-Origin receipt at merchant warehouse")
    public record RecordShipmentRtoRequest(
            ShipmentState targetState,
            @Size(max = 240) String reason,
            @Size(max = 240) String handoffNote) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    @Schema(description = "Switch a pre-dispatch shipment from courier integration to manual fulfilment fallback")
    public record ManualFallbackRequest(
            @NotBlank @Size(max = 240) String reason,
            @Size(max = 120) String carrier,
            @Size(max = 120) String trackingNumber,
            @Size(max = 512) String trackingUrl) {}

    public record ShipmentTrackingEventDto(
            UUID id,
            TrackingEventSource source,
            Integer providerStatusCode,
            String providerRawStatus,
            ShipmentState mappedState,
            String activitySummary,
            Instant occurredAt) {}

    public record ShipmentTrackingHistoryResponse(UUID shipmentId, List<ShipmentTrackingEventDto> events) {}
}
