package com.commerceos.storefront.domain;

import java.util.Objects;

public record ThemeFooterConfig(String tagline, boolean showPolicyLinks) {

    public ThemeFooterConfig {
        Objects.requireNonNull(tagline, "tagline must not be null");
    }
}
