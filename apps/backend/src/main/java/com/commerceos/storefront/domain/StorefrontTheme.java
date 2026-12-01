package com.commerceos.storefront.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record StorefrontTheme(
        UUID id,
        UUID tenantId,
        String presetCode,
        long revision,
        ThemeStatus status,
        ThemeSettings settings,
        Instant publishedAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public StorefrontTheme {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(presetCode, "presetCode must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(settings, "settings must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
