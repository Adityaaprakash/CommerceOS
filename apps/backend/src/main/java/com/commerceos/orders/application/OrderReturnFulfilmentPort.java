package com.commerceos.orders.application;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Orders-owned boundary for fulfilment facts required to assess a return request. */
public interface OrderReturnFulfilmentPort {
    /** Returns the latest physical delivery timestamp while the caller holds the order lock. */
    Optional<Instant> latestDeliveredAt(UUID tenantId, UUID orderId);
}
