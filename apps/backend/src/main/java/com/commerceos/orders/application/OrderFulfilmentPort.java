package com.commerceos.orders.application;

import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Unidirectional application port exported by {@code orders} for {@code fulfilment} orchestration:
 * locks and inspects commercial eligibility, settles dispatched stock/invoice state inside the
 * caller's transaction, and updates aggregate order fulfilment statuses.
 */
public interface OrderFulfilmentPort {

    OrderFulfilmentContext lockOrderAndItemsForFulfilment(UUID tenantId, UUID orderId);

    OrderFulfilmentContext readOrderAndItemsForFulfilment(UUID tenantId, UUID orderId);

    DispatchSettlementOutcome settleDispatchAndIssueInvoice(SettleDispatchCommand command);

    DeliveryOrderUpdateOutcome recordDeliveryOnOrder(RecordDeliveryCommand command);

    Order markProcessingForPacking(
            UUID tenantId, UUID orderId, ActorType actorType, String actorId, String correlationId);

    Optional<InvoiceSummary> findInvoiceSummaryByShipmentId(UUID tenantId, UUID shipmentId);

    record InvoiceSummary(UUID invoiceId, String invoiceNumber) {}

    record OrderFulfilmentContext(
            Order order, List<OrderItem> items, Map<UUID, List<OrderItemAddon>> addonsByItemId, Instant dbNow) {}

    record SettleDispatchCommand(
            UUID tenantId,
            UUID orderId,
            UUID shipmentId,
            UUID originLocationId,
            String carrier,
            String trackingNumber,
            Map<UUID, Integer> dispatchedQtyByOrderItemId,
            ActorType actorType,
            String actorId,
            String correlationId) {}

    record DispatchSettlementOutcome(
            Order updatedOrder,
            UUID invoiceId,
            String invoiceNumber,
            String fiscalSeries,
            long grandTotalPaise,
            boolean invoiceNewlyIssued) {}

    record RecordDeliveryCommand(
            UUID tenantId,
            UUID orderId,
            UUID shipmentId,
            Map<UUID, Integer> deliveredQtyByOrderItemId,
            boolean allOrderShipmentsDelivered,
            ActorType actorType,
            String actorId,
            String correlationId) {}

    record DeliveryOrderUpdateOutcome(Order updatedOrder, boolean transitionedToCompleted) {}
}
