package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Tenant-scoped reusable size-guide template domain model.
 */
public record SizeGuide(
        UUID id,
        UUID tenantId,
        String code,
        String title,
        MeasurementUnit unitDefault,
        SizeGuideMeasurements measurements,
        String fitNotes,
        boolean active,
        long version,
        Instant createdAt,
        Instant updatedAt) {}
