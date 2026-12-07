package com.commerceos.checkout.application;

import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Public internal contract exported by {@code checkout :: application} for Phase 6A order
 * placement to verify quote ownership, HMAC integrity, DB-clock expiration, and cart lifecycle
 * before recomputing fresh authoritative prices and acquiring inventory/coupon locks.
 */
public interface CheckoutQuoteValidator {

    ValidatedCheckoutQuote validateForCheckout(ValidateCheckoutQuoteCommand command);

    record ValidateCheckoutQuoteCommand(UUID tenantId, UUID quoteId, UUID shopperIdentityId, String rawGuestCartToken) {

        public ValidateCheckoutQuoteCommand {
            Objects.requireNonNull(tenantId, "tenantId must not be null");
            Objects.requireNonNull(quoteId, "quoteId must not be null");
        }
    }

    record ValidatedCheckoutQuote(
            UUID quoteId,
            UUID tenantId,
            UUID cartId,
            long cartVersion,
            CheckoutQuoteSnapshot snapshot,
            Instant validatedAt) {

        public ValidatedCheckoutQuote {
            Objects.requireNonNull(quoteId, "quoteId must not be null");
            Objects.requireNonNull(tenantId, "tenantId must not be null");
            Objects.requireNonNull(cartId, "cartId must not be null");
            Objects.requireNonNull(snapshot, "snapshot must not be null");
            Objects.requireNonNull(validatedAt, "validatedAt must not be null");
        }
    }
}
