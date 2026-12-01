package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Tenant-scoped curated product collection supporting manual ordering and publication lifecycle.
 */
public record CatalogCollection(
        UUID id,
        UUID tenantId,
        String slug,
        String title,
        String description,
        CollectionStatus status,
        long revision,
        Instant publishedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {}
