package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Sellable tenant-scoped SKU variant belonging to a domain-neutral {@link Product}.
 */
public record ProductVariant(
        UUID id,
        UUID tenantId,
        UUID productId,
        String sku,
        String optionSignature,
        long pricePaise,
        Long compareAtPaise,
        String currency,
        boolean active,
        int weightG,
        PackageDimensions dimensions,
        List<SelectedOption> selectedOptions,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public ProductVariant {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(sku, "sku must not be null");
        Objects.requireNonNull(optionSignature, "optionSignature must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        selectedOptions = selectedOptions == null ? List.of() : List.copyOf(selectedOptions);
    }

    public record SelectedOption(
            UUID attributeId,
            String attributeCode,
            String attributeLabel,
            UUID attributeValueId,
            String valueCode,
            String valueLabel) {}
}
