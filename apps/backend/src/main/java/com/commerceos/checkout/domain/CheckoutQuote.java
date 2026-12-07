package com.commerceos.checkout.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable persisted checkout quote record backed by {@code public.checkout_quotes}.
 */
public record CheckoutQuote(
        UUID id,
        UUID tenantId,
        UUID cartId,
        long cartVersion,
        UUID customerId,
        String guestCartTokenHash,
        UUID couponId,
        UUID shippingZoneId,
        String currency,
        String componentsJson,
        long codFeePaise,
        long grandTotalPaise,
        String addressSnapshotJson,
        long policyVersion,
        Instant expiresAt,
        String quoteHash,
        CheckoutQuoteStatus status,
        Instant createdAt,
        Instant invalidatedAt) {

    public CheckoutQuote {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(cartId, "cartId must not be null");
        if (cartVersion < 1L) {
            throw new IllegalArgumentException("cartVersion must be >= 1");
        }
        if ((customerId == null) == (guestCartTokenHash == null)) {
            throw new IllegalArgumentException("Exactly one of customerId or guestCartTokenHash must be set");
        }
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(componentsJson, "componentsJson must not be null");
        Objects.requireNonNull(addressSnapshotJson, "addressSnapshotJson must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Objects.requireNonNull(quoteHash, "quoteHash must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
