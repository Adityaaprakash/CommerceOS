package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Domain-neutral tenant-scoped product aggregate root for Phase 3A.
 */
public record Product(
        UUID id,
        UUID tenantId,
        String title,
        String slug,
        String description,
        ProductStatus status,
        ProductTaxClass taxClass,
        String hsnCode,
        String countryOfOrigin,
        boolean codAllowed,
        UUID sizeGuideId,
        SizeGuideOverride sizeGuideOverride,
        Instant publishedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {}
