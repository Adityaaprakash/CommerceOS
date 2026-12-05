package com.commerceos.checkout.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable shopping cart aggregate root carrying exclusive tenant-scoped ownership
 * ({@code customerId} XOR {@code guestTokenHash}, unless cleared during DPDP anonymization).
 */
public record Cart(
        UUID id,
        UUID tenantId,
        UUID customerId,
        String guestTokenHash,
        CartStatus status,
        String appliedCouponCode,
        UUID mergedIntoCartId,
        Instant mergedAt,
        Instant anonymizedAt,
        Instant expiresAt,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public Cart {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        boolean hasCustomer = customerId != null;
        boolean hasGuest = guestTokenHash != null;
        if (anonymizedAt == null && hasCustomer == hasGuest) {
            throw new IllegalArgumentException(
                    "Active cart must have exactly one owner (customerId XOR guestTokenHash).");
        }
        if (anonymizedAt != null && (hasCustomer || hasGuest || status != CartStatus.EXPIRED)) {
            throw new IllegalArgumentException(
                    "Anonymized cart must have EXPIRED status with cleared owner references.");
        }
        if (version < 1L) {
            throw new IllegalArgumentException("version must be >= 1");
        }
    }

    public boolean isGuest() {
        return guestTokenHash != null && customerId == null;
    }

    public boolean isExpiredAt(Instant now) {
        return !now.isBefore(expiresAt);
    }
}
