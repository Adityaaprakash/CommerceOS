package com.commerceos.storefront.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ThemeSettings(
        String brandName,
        String accentColor,
        String onAccentColor,
        String fontPreset,
        String layoutPreset,
        List<ThemeNavItem> navigation,
        ThemeFooterConfig footer,
        UUID logoMediaId) {

    public ThemeSettings {
        Objects.requireNonNull(brandName, "brandName must not be null");
        Objects.requireNonNull(accentColor, "accentColor must not be null");
        Objects.requireNonNull(onAccentColor, "onAccentColor must not be null");
        Objects.requireNonNull(fontPreset, "fontPreset must not be null");
        Objects.requireNonNull(layoutPreset, "layoutPreset must not be null");
        navigation = navigation == null ? List.of() : List.copyOf(navigation);
        Objects.requireNonNull(footer, "footer must not be null");
    }

    public ThemeSettings(
            String brandName,
            String accentColor,
            String onAccentColor,
            String fontPreset,
            String layoutPreset,
            List<ThemeNavItem> navigation,
            ThemeFooterConfig footer) {
        this(brandName, accentColor, onAccentColor, fontPreset, layoutPreset, navigation, footer, null);
    }
}
