package com.commerceos.catalog.domain;

/**
 * Constrained product-level overrides persisted in {@code product_addons.constraints}.
 * Product overrides may tighten (lower max graphemes, narrow character class, narrow digit bounds,
 * or mark required) but never weaken mandatory security or exceed definition limits.
 */
public record ProductAddonConstraints(
        boolean required,
        Integer maxGraphemesOverride,
        TextCharacterClass characterClassOverride,
        Integer minDigitsOverride,
        Integer maxDigitsOverride) {

    public static ProductAddonConstraints none() {
        return new ProductAddonConstraints(false, null, null, null, null);
    }
}
