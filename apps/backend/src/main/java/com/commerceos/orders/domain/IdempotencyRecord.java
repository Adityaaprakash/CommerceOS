package com.commerceos.orders.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Domain record for tenant-scoped {@code public.idempotency_records}. */
public record IdempotencyRecord(
        UUID id,
        UUID tenantId,
        String actorScope,
        String operation,
        String keyHash,
        String requestHash,
        UUID resourceId,
        IdempotencyResponseState responseState,
        Instant expiresAt,
        Instant createdAt,
        Instant updatedAt) {

    public IdempotencyRecord {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (actorScope == null || actorScope.isBlank()) {
            throw new IllegalArgumentException("actorScope must not be blank");
        }
        if (operation == null || operation.isBlank()) {
            throw new IllegalArgumentException("operation must not be blank");
        }
        if (keyHash == null || keyHash.length() != 64) {
            throw new IllegalArgumentException("keyHash must be 64-char hex");
        }
        if (requestHash == null || requestHash.length() != 64) {
            throw new IllegalArgumentException("requestHash must be 64-char hex");
        }
        Objects.requireNonNull(responseState, "responseState must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
