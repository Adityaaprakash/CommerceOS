package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Domain aggregate record for tenant-scoped generic add-on definitions ({@code addon_definitions}).
 */
public record AddonDefinition(
        UUID id,
        UUID tenantId,
        String code,
        AddonType type,
        String label,
        long pricePaise,
        String currency,
        AddonValidationSchema validationSchema,
        UUID componentVariantId,
        boolean active,
        long version,
        Instant createdAt,
        Instant updatedAt) {}
