package com.commerceos.shared.notification;

import java.time.Instant;
import java.util.Objects;

public record EmailDispatchResult(
        String providerMessageId, String providerName, Instant acceptedAt, boolean delivered) {

    public EmailDispatchResult {
        Objects.requireNonNull(providerMessageId, "providerMessageId must not be null");
        Objects.requireNonNull(providerName, "providerName must not be null");
        Objects.requireNonNull(acceptedAt, "acceptedAt must not be null");
    }
}
