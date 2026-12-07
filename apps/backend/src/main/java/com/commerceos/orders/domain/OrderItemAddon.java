package com.commerceos.orders.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable purchase-time add-on snapshot preserving customization values (such as {@code "07"} or
 * NFC text), price delta, and optional component variant reservation provenance.
 */
public record OrderItemAddon(
        UUID id,
        UUID tenantId,
        UUID orderItemId,
        UUID addonDefinitionId,
        String addonCodeSnapshot,
        OrderAddonType type,
        String labelSnapshot,
        String inputValue,
        String configurationHashSnapshot,
        int quantity,
        long pricePaise,
        long taxPaise,
        UUID componentVariantIdSnapshot,
        int componentUnitsPerItem,
        Instant createdAt) {

    public OrderItemAddon {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderItemId, "orderItemId must not be null");
        if (addonCodeSnapshot == null || addonCodeSnapshot.isBlank()) {
            throw new IllegalArgumentException("addonCodeSnapshot must not be blank");
        }
        Objects.requireNonNull(type, "type must not be null");
        if (labelSnapshot == null || labelSnapshot.isBlank()) {
            throw new IllegalArgumentException("labelSnapshot must not be blank");
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be > 0");
        }
        OrderMoneyPolicy.requireSafeNonNegative(pricePaise, "pricePaise");
        OrderMoneyPolicy.requireSafeNonNegative(taxPaise, "taxPaise");
        if (componentUnitsPerItem < 0) {
            throw new IllegalArgumentException("componentUnitsPerItem must be >= 0");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }

    public OrderItemAddon anonymizePersonalInput() {
        if (type == OrderAddonType.OPTION_COMPONENT) {
            return this;
        }
        return new OrderItemAddon(
                id,
                tenantId,
                orderItemId,
                addonDefinitionId,
                addonCodeSnapshot,
                type,
                labelSnapshot,
                "[ERASED]",
                configurationHashSnapshot == null ? null : "0".repeat(64),
                quantity,
                pricePaise,
                taxPaise,
                componentVariantIdSnapshot,
                componentUnitsPerItem,
                createdAt);
    }
}
