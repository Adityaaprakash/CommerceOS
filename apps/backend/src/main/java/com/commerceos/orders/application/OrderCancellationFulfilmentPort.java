package com.commerceos.orders.application;

import java.util.UUID;

/**
 * Orders-owned fulfilment boundary for cancellation safety checks that must run while the order
 * lock is held. Implementations must not perform external courier I/O.
 */
public interface OrderCancellationFulfilmentPort {

    /** Rejects cancellation when a shipment has unresolved or externally-created provider state. */
    void assertCancellationSafe(UUID tenantId, UUID orderId);
}
