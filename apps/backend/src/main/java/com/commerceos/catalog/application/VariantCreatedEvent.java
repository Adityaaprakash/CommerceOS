package com.commerceos.catalog.application;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * In-transaction domain event published whenever a catalog variant (regular SKU or add-on component
 * SKU) is created so downstream modules (such as {@code inventory}) can initialize tracking records
 * idempotently inside the creating transaction without inventing stock quantities.
 */
public record VariantCreatedEvent(UUID tenantId, UUID productId, UUID variantId, String sku, Instant occurredAt) {

    public VariantCreatedEvent {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        Objects.requireNonNull(sku, "sku must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
    }
}
