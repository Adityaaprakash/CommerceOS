package com.commerceos.orders.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic exact-paise refund allocation and component cap helper grounded strictly in the
 * immutable purchase-time {@link Order} and {@link OrderItem} financial snapshots.
 */
public final class OrderRefundAmountPolicy {

    private OrderRefundAmountPolicy() {}

    public record OrderComponentCaps(long ancillaryPoolPaise, long maxShippingPaise, long maxCodFeePaise) {}

    public static OrderComponentCaps computeComponentCaps(Order order, List<OrderItem> orderItems) {
        Objects.requireNonNull(order, "order must not be null");
        Objects.requireNonNull(orderItems, "orderItems must not be null");

        long itemsTotal =
                orderItems.stream().mapToLong(OrderItem::lineTotalPaise).sum();
        long ancillaryPool = Math.max(0L, order.grandTotalPaise() - itemsTotal);
        long netShippingTaxable = Math.max(0L, order.shippingPaise() - order.shippingDiscountPaise());
        long codFeeTaxable = Math.max(0L, order.codFeePaise());
        long ancillaryBase = netShippingTaxable + codFeeTaxable;

        if (ancillaryPool == 0L || ancillaryBase == 0L) {
            return new OrderComponentCaps(ancillaryPool, ancillaryPool, 0L);
        }

        long maxCodFee = codFeeTaxable == 0L
                ? 0L
                : BigDecimal.valueOf(ancillaryPool)
                        .multiply(BigDecimal.valueOf(codFeeTaxable))
                        .divide(BigDecimal.valueOf(ancillaryBase), 0, RoundingMode.HALF_UP)
                        .longValueExact();
        long maxShipping = Math.max(0L, ancillaryPool - maxCodFee);
        return new OrderComponentCaps(ancillaryPool, maxShipping, maxCodFee);
    }

    /**
     * Computes exact pro-rata item refund amount using remaining item monetary balance and remaining
     * unrefunded units from the immutable {@link OrderItem#lineTotalPaise()} snapshot.
     */
    public static long proRateRemainingItemAmount(
            OrderItem item, int alreadyRefundedQty, long alreadyRefundedAmountPaise, int requestedQty) {
        Objects.requireNonNull(item, "item must not be null");
        if (requestedQty <= 0) {
            throw new IllegalArgumentException("requestedQty must be positive");
        }
        int remainingToOrdered = item.orderedQty() - alreadyRefundedQty;
        if (remainingToOrdered <= 0 || requestedQty > remainingToOrdered) {
            throw new IllegalArgumentException("requestedQty exceeds remaining order item quantity");
        }
        long remainingAmount = Math.max(0L, item.lineTotalPaise() - alreadyRefundedAmountPaise);
        if (requestedQty == remainingToOrdered) {
            return remainingAmount;
        }
        return BigDecimal.valueOf(remainingAmount)
                .multiply(BigDecimal.valueOf(requestedQty))
                .divide(BigDecimal.valueOf(remainingToOrdered), 0, RoundingMode.HALF_UP)
                .longValueExact();
    }
}
