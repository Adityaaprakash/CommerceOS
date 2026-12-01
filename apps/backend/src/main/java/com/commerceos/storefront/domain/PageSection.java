package com.commerceos.storefront.domain;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public record PageSection(
        UUID id,
        UUID tenantId,
        UUID pageId,
        PageSectionType type,
        int position,
        Map<String, Object> props,
        int schemaVersion,
        Instant createdAt,
        Instant updatedAt) {

    public PageSection {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(pageId, "pageId must not be null");
        Objects.requireNonNull(type, "type must not be null");
        props = props == null ? Map.of() : Map.copyOf(props);
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
