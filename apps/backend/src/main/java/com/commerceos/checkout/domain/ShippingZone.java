package com.commerceos.checkout.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Tenant-owned, data-only shipping rule configuration. */
public record ShippingZone(
        UUID id,
        UUID tenantId,
        String name,
        JsonNode postalRules,
        ShippingRatePolicy.Method method,
        JsonNode rateRules,
        JsonNode codRules,
        boolean active,
        long version,
        Instant createdAt,
        Instant updatedAt) {
    public ShippingZone {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(postalRules, "postalRules must not be null");
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(rateRules, "rateRules must not be null");
        Objects.requireNonNull(codRules, "codRules must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
