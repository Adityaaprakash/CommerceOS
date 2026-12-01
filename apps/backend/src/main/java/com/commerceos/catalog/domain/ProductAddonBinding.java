package com.commerceos.catalog.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Persisted product-to-add-on relationship binding ({@code product_addons}).
 */
public record ProductAddonBinding(
        UUID id,
        UUID tenantId,
        UUID productId,
        UUID addonId,
        AddonType addonType,
        ProductAddonConstraints constraints,
        int position,
        Instant createdAt) {}
