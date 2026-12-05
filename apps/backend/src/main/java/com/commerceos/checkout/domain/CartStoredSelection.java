package com.commerceos.checkout.domain;

import com.commerceos.catalog.domain.AddonType;
import java.util.Objects;
import java.util.UUID;

/**
 * Stored canonical add-on selection inside {@code cart_items.configuration}. Never persists
 * client-supplied prices as authoritative purchase prices.
 */
public record CartStoredSelection(
        UUID addonId,
        String code,
        AddonType type,
        String labelSnapshot,
        String normalizedValue,
        UUID componentVariantId) {

    public CartStoredSelection {
        Objects.requireNonNull(addonId, "addonId must not be null");
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(type, "type must not be null");
        normalizedValue = normalizedValue == null ? "" : normalizedValue;
    }
}
