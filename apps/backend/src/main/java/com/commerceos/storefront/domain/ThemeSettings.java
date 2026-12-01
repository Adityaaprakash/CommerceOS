package com.commerceos.storefront.domain;

import java.util.List;
import java.util.Objects;

public record ThemeSettings(
        String brandName,
        String accentColor,
        String onAccentColor,
        String fontPreset,
        String layoutPreset,
        List<ThemeNavItem> navigation,
        ThemeFooterConfig footer) {

    public ThemeSettings {
        Objects.requireNonNull(brandName, "brandName must not be null");
        Objects.requireNonNull(accentColor, "accentColor must not be null");
        Objects.requireNonNull(onAccentColor, "onAccentColor must not be null");
        Objects.requireNonNull(fontPreset, "fontPreset must not be null");
        Objects.requireNonNull(layoutPreset, "layoutPreset must not be null");
        navigation = navigation == null ? List.of() : List.copyOf(navigation);
        Objects.requireNonNull(footer, "footer must not be null");
    }
}
