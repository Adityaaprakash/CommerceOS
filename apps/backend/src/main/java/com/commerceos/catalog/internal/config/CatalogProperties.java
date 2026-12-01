package com.commerceos.catalog.internal.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for {@code commerceos.catalog}.
 */
@ConfigurationProperties(prefix = "commerceos.catalog")
public record CatalogProperties(boolean seedDemoCatalog, String cursorHmacKey) {}
