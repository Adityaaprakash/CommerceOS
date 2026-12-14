package com.commerceos.inventory.application;

import java.util.UUID;

/** Inventory-owned boundary for a post-inspection return disposition. */
public interface ReturnInventoryPort {
    void applyReturnDisposition(ReturnDispositionCommand command);

    record ReturnDispositionCommand(
            UUID tenantId,
            UUID returnRequestId,
            UUID variantId,
            UUID stockLocationId,
            int restockQuantity,
            int quarantineQuantity,
            String operationKey,
            String reason,
            String actorId) {}
}
