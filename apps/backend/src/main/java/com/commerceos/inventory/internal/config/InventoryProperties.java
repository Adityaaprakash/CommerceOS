package com.commerceos.inventory.internal.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for {@code commerceos.inventory}.
 */
@ConfigurationProperties(prefix = "commerceos.inventory")
public record InventoryProperties(String cursorHmacKey) {}
