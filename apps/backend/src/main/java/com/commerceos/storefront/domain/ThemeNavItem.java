package com.commerceos.storefront.domain;

import java.util.Objects;

public record ThemeNavItem(String label, String href) {

    public ThemeNavItem {
        Objects.requireNonNull(label, "label must not be null");
        Objects.requireNonNull(href, "href must not be null");
    }
}
