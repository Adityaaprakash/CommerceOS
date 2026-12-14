package com.commerceos.payments.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Immutable per-item or ancillary financial refund allocation stored in {@code public.refund_items}. */
public record RefundItem(
        UUID id,
        UUID tenantId,
        UUID refundId,
        UUID orderId,
        UUID orderItemId,
        UUID returnItemId,
        UUID returnResolutionObligationId,
        RefundItemComponentType componentType,
        int quantity,
        long amountPaise,
        Instant createdAt) {

    public RefundItem {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(refundId, "refundId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(componentType, "componentType must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        if (amountPaise <= 0 || amountPaise > 9_007_199_254_740_991L || quantity < 0) {
            throw new IllegalArgumentException("RefundItem monetary/quantity invariants violated");
        }
        if (componentType == RefundItemComponentType.ITEM) {
            if (orderItemId == null || quantity <= 0) {
                throw new IllegalArgumentException("ITEM refund row requires non-null orderItemId and quantity > 0");
            }
        } else if (orderItemId != null
                || returnItemId != null
                || returnResolutionObligationId != null
                || quantity != 0) {
            throw new IllegalArgumentException(
                    "Ancillary refund row cannot bind order/return item or positive quantity");
        }
    }
}
