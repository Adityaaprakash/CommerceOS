package com.commerceos.inventory.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped physical stock location ({@code stock_locations}). Only one active location per
 * tenant is permitted in v1, enforced by PostgreSQL partial unique index.
 */
public record StockLocation(
        UUID id,
        UUID tenantId,
        String code,
        String name,
        String addressLine1,
        String addressLine2,
        String city,
        String stateCode,
        String postalCode,
        String countryCode,
        boolean active,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public StockLocation {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(addressLine1, "addressLine1 must not be null");
        Objects.requireNonNull(city, "city must not be null");
        Objects.requireNonNull(stateCode, "stateCode must not be null");
        Objects.requireNonNull(postalCode, "postalCode must not be null");
        Objects.requireNonNull(countryCode, "countryCode must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
