package com.commerceos.customers.internal.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Customer module configuration properties.
 */
@ConfigurationProperties(prefix = "commerceos.customers")
public record CustomersProperties(String cursorHmacKey) {}
