package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Allowed option value belonging to a tenant-scoped {@link AttributeDefinition}.
 */
public record AttributeValue(
        UUID id,
        UUID tenantId,
        UUID attributeId,
        String code,
        String label,
        int sortOrder,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public AttributeValue {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(attributeId, "attributeId must not be null");
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(label, "label must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
