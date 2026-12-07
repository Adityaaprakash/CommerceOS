package com.commerceos.payments.domain;

import java.util.Objects;

/**
 * Sensitive decrypted gateway credentials container. Never serialized to HTTP DTOs, audit logs,
 * outbox events, or diagnostic logs.
 */
public record PaymentCredentialsPayload(String keyId, String keySecret, String webhookSecret) {

    public PaymentCredentialsPayload {
        Objects.requireNonNull(keyId, "keyId must not be null");
        Objects.requireNonNull(keySecret, "keySecret must not be null");
        if (keyId.isBlank() || keySecret.isBlank()) {
            throw new IllegalArgumentException("keyId and keySecret must not be blank");
        }
    }

    @Override
    public String toString() {
        return "PaymentCredentialsPayload[REDACTED]";
    }
}
