package com.commerceos.orders.application;

import java.util.List;
import java.util.UUID;

/** Orders-owned transaction boundary for a merchant-confirmed physical RTO receipt. */
public interface OrderReturnRtoPort {
    /**
     * Records goods which physically arrived back at the origin. This does not restore stock; the
     * normal return inspection workflow remains the sole inventory disposition path.
     */
    void recordPhysicalRtoReceipt(RtoReceipt command);

    record RtoReceipt(
            UUID tenantId,
            UUID orderId,
            UUID shipmentId,
            UUID stockLocationId,
            UUID invoiceId,
            String receivedBy,
            List<RtoLine> items) {}

    record RtoLine(UUID orderItemId, int quantity) {}
}
