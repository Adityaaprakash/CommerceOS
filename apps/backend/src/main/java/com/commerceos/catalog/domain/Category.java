package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Tenant-scoped hierarchical category node supporting cycle-free tree organization.
 */
public record Category(
        UUID id,
        UUID tenantId,
        UUID parentId,
        String slug,
        String title,
        int sortOrder,
        boolean active,
        long version,
        Instant createdAt,
        Instant updatedAt) {}
