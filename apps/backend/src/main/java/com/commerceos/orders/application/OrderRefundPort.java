package com.commerceos.orders.application;

import com.commerceos.orders.domain.CancellationRequest;
import com.commerceos.orders.domain.Exchange;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.ReturnItem;
import com.commerceos.orders.domain.ReturnRequest;
import com.commerceos.orders.domain.ReturnResolutionObligation;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Orders-owned port exporting locked order/return/cancellation state and atomic refund entitlement updates. */
public interface OrderRefundPort {

    OrderRefundContext lockOrderRefundContext(UUID tenantId, UUID orderId);

    OrderRefundContext readOrderRefundContext(UUID tenantId, UUID orderId);

    void reserveRefundOrderEffectsInTx(ReserveOrderRefundCommand command);

    void finalizeOrReleaseRefundOrderEffectsInTx(OrderRefundSettlementCommand command);

    record OrderRefundContext(
            Order order,
            List<OrderItem> items,
            List<CancellationRequest> cancellations,
            List<ReturnRequest> returnRequests,
            List<ReturnItem> returnItems,
            List<ReturnResolutionObligation> returnObligations,
            List<Exchange> exchanges,
            Instant dbNow) {}

    record ItemEntitlementReservation(
            UUID orderItemId,
            UUID returnItemId,
            UUID returnResolutionObligationId,
            int quantity,
            boolean requireReturnedUnitsOnly) {}

    record ReserveOrderRefundCommand(
            UUID tenantId,
            UUID orderId,
            UUID refundId,
            UUID returnRequestId,
            UUID cancellationRequestId,
            boolean settleImmediately,
            List<ItemEntitlementReservation> itemReservations,
            Instant now) {}

    record SettledRefundItem(UUID orderItemId, UUID returnResolutionObligationId, int quantity) {}

    record OrderRefundSettlementCommand(
            UUID tenantId,
            UUID orderId,
            UUID refundId,
            UUID returnRequestId,
            boolean succeeded,
            List<SettledRefundItem> items,
            Instant now) {}
}
