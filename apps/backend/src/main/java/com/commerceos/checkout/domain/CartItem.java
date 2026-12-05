package com.commerceos.checkout.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable persisted cart line keyed uniquely within a cart by {@code (variantId, configurationHash)}.
 */
public record CartItem(
        UUID id,
        UUID tenantId,
        UUID cartId,
        UUID productId,
        UUID variantId,
        List<CartStoredSelection> configuration,
        String configurationHash,
        int quantity,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public CartItem {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(cartId, "cartId must not be null");
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        Objects.requireNonNull(configurationHash, "configurationHash must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        configuration = configuration == null ? List.of() : List.copyOf(configuration);
        if (quantity < 1) {
            throw new IllegalArgumentException("quantity must be >= 1");
        }
        if (version < 1L) {
            throw new IllegalArgumentException("version must be >= 1");
        }
    }
}
