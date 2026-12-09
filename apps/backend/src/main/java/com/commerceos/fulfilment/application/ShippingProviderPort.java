package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.domain.ShippingCredentialsPayload;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingProvider;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Provider-neutral shipping integration port inside {@code fulfilment}. All network I/O against
 * external courier APIs must occur through implementations strictly outside database transactions.
 */
public interface ShippingProviderPort {

    ShippingProvider provider();

    ShippingCapabilities capabilities();

    ValidationOutcome validateCredentials(
            UUID tenantId,
            UUID connectionId,
            long credentialVersion,
            ShippingMode mode,
            ShippingCredentialsPayload creds);

    ExternalShipmentResult createExternalShipment(
            ShippingConnectionContext conn, CreateExternalShipmentRequest request);

    ExternalOrderLookupOutcome findExternalOrderByChannelOrderId(ShippingConnectionContext conn, String channelOrderId);

    List<CourierOption> checkServiceability(ShippingConnectionContext conn, ServiceabilityQuery query);

    AwbAssignmentResult assignAwb(ShippingConnectionContext conn, AssignAwbRequest request);

    PickupScheduleResult schedulePickup(ShippingConnectionContext conn, SchedulePickupRequest request);

    TrackingSnapshotResult fetchTracking(ShippingConnectionContext conn, TrackingLookupRequest request);

    CancellationResult cancelExternalShipment(ShippingConnectionContext conn, CancelExternalShipmentRequest request);

    record ShippingConnectionContext(
            UUID tenantId,
            UUID connectionId,
            String connectionRef,
            long credentialVersion,
            ShippingMode mode,
            String pickupLocationName,
            ShippingCredentialsPayload credentials) {
        @Override
        public String toString() {
            return "ShippingConnectionContext[tenantId="
                    + tenantId
                    + ", connectionId="
                    + connectionId
                    + ", mode="
                    + mode
                    + ", credentials=REDACTED]";
        }
    }

    record ValidationOutcome(boolean valid, String safeErrorCode, String safeSummary) {}

    record ExternalOrderLine(
            String name,
            String sku,
            int units,
            String sellingPriceInr,
            String discountInr,
            String taxInr,
            String hsn) {}

    record CreateExternalShipmentRequest(
            String localChannelOrderId,
            Instant orderDateUtc,
            String pickupLocationName,
            String billingCustomerName,
            String billingLastName,
            String billingAddress,
            String billingAddress2,
            String billingCity,
            String billingPostalCode,
            String billingState,
            String billingCountry,
            String billingEmail,
            String billingPhone,
            String paymentMethodLabel,
            BigDecimal subTotalInr,
            BigDecimal lengthCm,
            BigDecimal breadthCm,
            BigDecimal heightCm,
            BigDecimal weightKg,
            List<ExternalOrderLine> items) {}

    record ExternalShipmentResult(
            boolean ambiguousTimeout,
            String providerOrderId,
            String providerShipmentId,
            String rawStatus,
            String safeErrorCode,
            String safeSummary) {}

    record ExternalOrderLookupResult(
            String providerOrderId, String providerShipmentId, String awbCode, String courierName, String rawStatus) {}

    sealed interface ExternalOrderLookupOutcome {
        record Found(ExternalOrderLookupResult order) implements ExternalOrderLookupOutcome {}

        record NotFound() implements ExternalOrderLookupOutcome {}

        record Unavailable(String safeErrorCode, String safeSummary) implements ExternalOrderLookupOutcome {}
    }

    record ServiceabilityQuery(String pickupPostcode, String deliveryPostcode, BigDecimal weightKg, boolean cod) {}

    record CourierOption(
            long courierCompanyId,
            String courierName,
            BigDecimal freightChargeInr,
            BigDecimal codChargesInr,
            String estimatedDeliveryDays) {}

    record AssignAwbRequest(String providerShipmentId, Long courierCompanyId) {}

    record AwbAssignmentResult(
            boolean ambiguousTimeout,
            String awbCode,
            String courierCompanyId,
            String courierName,
            String rawStatus,
            String safeErrorCode,
            String safeSummary) {}

    record SchedulePickupRequest(String providerShipmentId) {}

    record PickupScheduleResult(
            boolean ambiguousTimeout,
            boolean scheduled,
            Instant scheduledDate,
            String pickupTokenNumber,
            String rawStatus,
            String safeErrorCode,
            String safeSummary) {}

    record TrackingLookupRequest(String providerOrderId, String providerShipmentId, String awbCode) {}

    record TrackingSnapshotResult(
            boolean found,
            String providerOrderId,
            String providerShipmentId,
            String awbCode,
            String courierName,
            Integer providerStatusCode,
            String rawStatus,
            Instant eventTimestamp,
            String trackingUrl,
            String safeErrorCode,
            String safeSummary) {}

    record CancelExternalShipmentRequest(String providerOrderId, String awbCode) {}

    record CancellationResult(boolean cancelled, String rawStatus, String safeErrorCode, String safeSummary) {}
}
