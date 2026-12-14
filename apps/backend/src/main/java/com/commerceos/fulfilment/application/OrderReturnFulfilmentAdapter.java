package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.internal.persistence.ShipmentJdbcRepository;
import com.commerceos.orders.application.OrderReturnFulfilmentPort;
import java.time.Instant;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Reads only durable physical delivery facts; it performs no provider or courier I/O. */
@Service
public class OrderReturnFulfilmentAdapter implements OrderReturnFulfilmentPort {
    private final ShipmentJdbcRepository shipmentRepository;

    public OrderReturnFulfilmentAdapter(ShipmentJdbcRepository shipmentRepository) {
        this.shipmentRepository = Objects.requireNonNull(shipmentRepository, "shipmentRepository must not be null");
    }

    @Override
    public Optional<Instant> latestDeliveredAt(UUID tenantId, UUID orderId) {
        return shipmentRepository.lockByOrderIdForUpdate(tenantId, orderId).stream()
                .filter(shipment -> shipment.state() == ShipmentState.DELIVERED)
                .map(Shipment::deliveredAt)
                .filter(Objects::nonNull)
                .max(Comparator.naturalOrder());
    }
}
