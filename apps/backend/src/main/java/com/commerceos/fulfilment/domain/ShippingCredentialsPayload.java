package com.commerceos.fulfilment.domain;

import java.util.Objects;

/**
 * Sensitive decrypted shipping API credentials container. Never serialized to HTTP DTOs, audit
 * logs, outbox events, or diagnostic logs.
 */
public record ShippingCredentialsPayload(String apiEmail, String apiPassword, String webhookSecret) {

    public ShippingCredentialsPayload {
        Objects.requireNonNull(apiEmail, "apiEmail must not be null");
        Objects.requireNonNull(apiPassword, "apiPassword must not be null");
        if (apiEmail.isBlank() || apiPassword.isBlank()) {
            throw new IllegalArgumentException("apiEmail and apiPassword must not be blank");
        }
    }

    @Override
    public String toString() {
        return "ShippingCredentialsPayload[REDACTED]";
    }
}
