package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.internal.persistence.ShipmentJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingProviderOperationJdbcRepository;
import com.commerceos.orders.application.OrderCancellationFulfilmentPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Prevents local cancellation from silently diverging from a durable external courier operation.
 * It runs under the caller's order transaction and never invokes a provider.
 */
@Service
public class OrderCancellationFulfilmentAdapter implements OrderCancellationFulfilmentPort {
    private final ShipmentJdbcRepository shipmentRepository;
    private final ShippingProviderOperationJdbcRepository operationRepository;

    public OrderCancellationFulfilmentAdapter(
            ShipmentJdbcRepository shipmentRepository, ShippingProviderOperationJdbcRepository operationRepository) {
        this.shipmentRepository = Objects.requireNonNull(shipmentRepository, "shipmentRepository must not be null");
        this.operationRepository = Objects.requireNonNull(operationRepository, "operationRepository must not be null");
    }

    @Override
    public void assertCancellationSafe(UUID tenantId, UUID orderId) {
        List<Shipment> shipments = shipmentRepository.lockByOrderIdForUpdate(tenantId, orderId);
        for (Shipment shipment : shipments) {
            if (hasExternalShipmentIdentity(shipment)
                    || operationRepository.hasUnresolvedOperationsForShipment(tenantId, shipment.id())) {
                throw CommerceOsException.of(
                        ApiErrorCode.SHIPPING_OPERATION_IN_PROGRESS,
                        "Cancellation is blocked until the external shipment operation is reconciled.");
            }
        }
    }

    private static boolean hasExternalShipmentIdentity(Shipment shipment) {
        return hasText(shipment.providerOrderId()) || hasText(shipment.providerShipmentId());
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
