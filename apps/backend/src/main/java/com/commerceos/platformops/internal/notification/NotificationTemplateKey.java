package com.commerceos.platformops.internal.notification;

import java.util.Optional;

/**
 * Explicit catalog of versioned transactional commerce email templates.
 */
public enum NotificationTemplateKey {
    ORDER_CONFIRMED("order.confirmed", 1),
    CANCELLATION_REQUESTED("order.cancellation-requested", 1),
    CANCELLATION_CONFIRMED("order.cancellation-confirmed", 1),
    CANCELLATION_REJECTED("order.cancellation-rejected", 1),
    SHIPMENT_DISPATCHED("shipment.dispatched", 1),
    SHIPMENT_DELIVERED("shipment.delivered", 1),
    SHIPMENT_DELIVERY_EXCEPTION("shipment.delivery-exception", 1),
    SHIPMENT_RTO_INITIATED("shipment.rto-initiated", 1),
    RETURN_REQUESTED("return.requested", 1),
    RETURN_APPROVED("return.approved", 1),
    RETURN_REJECTED("return.rejected", 1),
    RETURN_RECEIVED("return.received", 1),
    RETURN_INSPECTED("return.inspected", 1),
    EXCHANGE_CONFIRMED("exchange.confirmed", 1),
    EXCHANGE_STOCK_UNAVAILABLE_FALLBACK("exchange.stock-unavailable-fallback", 1),
    REFUND_INITIATED("refund.initiated", 1),
    REFUND_COMPLETED("refund.completed", 1),
    REFUND_FAILED("refund.failed", 1),
    CREDIT_NOTE_ISSUED("credit-note.issued", 1);

    private final String key;
    private final int currentVersion;

    NotificationTemplateKey(String key, int currentVersion) {
        this.key = key;
        this.currentVersion = currentVersion;
    }

    public String key() {
        return key;
    }

    public int currentVersion() {
        return currentVersion;
    }

    public static Optional<NotificationTemplateKey> fromKey(String key) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        String normalized = key.trim();
        for (NotificationTemplateKey candidate : values()) {
            if (candidate.key.equals(normalized)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }
}
