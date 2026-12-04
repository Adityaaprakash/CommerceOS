package com.commerceos.checkout.internal.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Checkout and pricing module configuration properties.
 */
@ConfigurationProperties(prefix = "commerceos.checkout")
public record CheckoutProperties(String cursorHmacKey) {}
