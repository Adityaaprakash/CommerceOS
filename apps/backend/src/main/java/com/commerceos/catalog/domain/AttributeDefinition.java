package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped generic catalog attribute definition (supports variant axes and metadata).
 */
public record AttributeDefinition(
        UUID id,
        UUID tenantId,
        String code,
        String label,
        AttributeType type,
        boolean filterable,
        boolean variantAxis,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public AttributeDefinition {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(label, "label must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
