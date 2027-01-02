package com.commerceos.checkout.application;

import com.commerceos.checkout.domain.Cart;
import com.commerceos.checkout.domain.CartInputPolicy;
import com.commerceos.checkout.domain.CartItem;
import com.commerceos.checkout.domain.CartStatus;
import com.commerceos.checkout.domain.CheckoutQuote;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.OwnershipType;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLineSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteStatus;
import com.commerceos.checkout.internal.persistence.CartJdbcRepository;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteIntegrityCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteJdbcRepository;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.CustomerCheckoutSummary;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;

/**
 * Phase 5D.4C quote lookup, ownership, integrity, DB-clock expiration, and cart-version
 * validator backing future Phase 6A order placement.
 */
@Service
public class CheckoutQuoteValidationService implements CheckoutQuoteValidator {

    private final TenantTransactionExecutor transactions;
    private final TenantDirectory tenantDirectory;
    private final CustomerReadFacade customerReadFacade;
    private final CartJdbcRepository cartRepository;
    private final CheckoutQuoteJdbcRepository quoteRepository;
    private final CheckoutQuoteIntegrityCodec integrityCodec;
    private final CheckoutCursorCodec cursorCodec;
    private final EntitlementChecker entitlementChecker;

    public CheckoutQuoteValidationService(
            TenantTransactionExecutor transactions,
            TenantDirectory tenantDirectory,
            CustomerReadFacade customerReadFacade,
            CartJdbcRepository cartRepository,
            CheckoutQuoteJdbcRepository quoteRepository,
            CheckoutQuoteIntegrityCodec integrityCodec,
            CheckoutCursorCodec cursorCodec) {
        this(
                transactions,
                tenantDirectory,
                customerReadFacade,
                cartRepository,
                quoteRepository,
                integrityCodec,
                cursorCodec,
                null,
                false);
    }

    @Autowired
    public CheckoutQuoteValidationService(
            TenantTransactionExecutor transactions,
            TenantDirectory tenantDirectory,
            CustomerReadFacade customerReadFacade,
            CartJdbcRepository cartRepository,
            CheckoutQuoteJdbcRepository quoteRepository,
            CheckoutQuoteIntegrityCodec integrityCodec,
            CheckoutCursorCodec cursorCodec,
            EntitlementChecker entitlementChecker) {
        this(
                transactions,
                tenantDirectory,
                customerReadFacade,
                cartRepository,
                quoteRepository,
                integrityCodec,
                cursorCodec,
                Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null"),
                true);
    }

    private CheckoutQuoteValidationService(
            TenantTransactionExecutor transactions,
            TenantDirectory tenantDirectory,
            CustomerReadFacade customerReadFacade,
            CartJdbcRepository cartRepository,
            CheckoutQuoteJdbcRepository quoteRepository,
            CheckoutQuoteIntegrityCodec integrityCodec,
            CheckoutCursorCodec cursorCodec,
            EntitlementChecker entitlementChecker,
            boolean entitlementEnforced) {
        this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.cartRepository = Objects.requireNonNull(cartRepository, "cartRepository must not be null");
        this.quoteRepository = Objects.requireNonNull(quoteRepository, "quoteRepository must not be null");
        this.integrityCodec = Objects.requireNonNull(integrityCodec, "integrityCodec must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.entitlementChecker = entitlementChecker;
    }

    @Override
    public ValidatedCheckoutQuote validateForCheckout(ValidateCheckoutQuoteCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        if ((command.shopperIdentityId() != null) == (command.rawGuestCartToken() != null)) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Specify either shopper identity or guest cart token.");
        }
        try {
            return transactions.executeInTenantWriteRepeatableReadTransaction(
                    command.tenantId(), () -> validateInTx(command, false));
        } catch (ConcurrencyFailureException ex) {
            throw CommerceOsException.conflict("Checkout quote state changed concurrently; retry validation.");
        }
    }

    ValidatedCheckoutQuote validateWithinActiveTransactionForOrder(ValidateCheckoutQuoteCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        return validateInTx(command, true);
    }

    private ValidatedCheckoutQuote validateInTx(ValidateCheckoutQuoteCommand command, boolean lockForUpdate) {
        UUID tenantId = command.tenantId();
        // Lock order: tenants (FOR SHARE) -> customers (FOR SHARE) -> carts -> checkout_quotes
        TenantRecord tenant = tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Checkout quote was not found."));
        assertTenantEligibleForCheckout(tenant);

        CustomerCheckoutSummary customer = resolveAuthenticatedCustomer(tenantId, command.shopperIdentityId());
        String guestTokenHash = resolveGuestTokenHash(command.rawGuestCartToken());

        CheckoutQuote initial = quoteRepository
                .findById(tenantId, command.quoteId())
                .orElseThrow(() -> CommerceOsException.notFound("Checkout quote was not found."));
        assertRowOwnership(initial, customer, guestTokenHash);

        Cart lockedCart = (lockForUpdate
                        ? cartRepository.lockByIdForUpdate(tenantId, initial.cartId())
                        : cartRepository.lockByIdForShare(tenantId, initial.cartId()))
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.QUOTE_CHANGED, "Shopping cart is no longer available."));
        CheckoutQuote lockedQuote = (lockForUpdate
                        ? quoteRepository.lockByIdForUpdate(tenantId, command.quoteId())
                        : quoteRepository.lockByIdForShare(tenantId, command.quoteId()))
                .orElseThrow(() -> CommerceOsException.notFound("Checkout quote was not found."));
        Instant dbNow = quoteRepository.dbClockNow(tenantId);

        assertRowOwnership(lockedQuote, customer, guestTokenHash);
        assertQuoteStatusActive(lockedQuote);
        CheckoutQuoteSnapshot snapshot = verifyIntegrity(lockedQuote);
        assertSnapshotOwnership(snapshot, customer, guestTokenHash);
        assertNotExpired(snapshot, dbNow);
        assertCartMatchesSnapshot(lockedCart, snapshot, customer, guestTokenHash, dbNow);

        return new ValidatedCheckoutQuote(
                lockedQuote.id(), tenantId, lockedCart.id(), lockedCart.version(), snapshot, dbNow);
    }

    private void assertTenantEligibleForCheckout(TenantRecord tenant) {
        if (!tenant.storefrontPublished()
                || tenant.status() == TenantStatus.ARCHIVED
                || tenant.status() == TenantStatus.SUSPENDED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenant is not active or published.");
        }
        if (tenant.status() == TenantStatus.RESTRICTED) {
            throw CommerceOsException.forbidden("New checkouts are blocked while tenant workspace is RESTRICTED.");
        }
        if (entitlementChecker != null) {
            entitlementChecker.requireActiveEntitlementAccess(tenant.id());
        }
    }

    private CustomerCheckoutSummary resolveAuthenticatedCustomer(UUID tenantId, UUID shopperIdentityId) {
        if (shopperIdentityId == null) {
            return null;
        }
        if (!customerReadFacade.isActiveShopper(tenantId, shopperIdentityId)) {
            throw CommerceOsException.notFound("Checkout quote was not found.");
        }
        return customerReadFacade
                .findActiveCustomerLockedForShareByShopperId(tenantId, shopperIdentityId)
                .orElseThrow(() -> CommerceOsException.notFound("Checkout quote was not found."));
    }

    private String resolveGuestTokenHash(String rawGuestCartToken) {
        if (rawGuestCartToken == null) {
            return null;
        }
        if (!CartInputPolicy.isPlausibleGuestToken(rawGuestCartToken)) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Guest cart token is invalid or expired.");
        }
        return cursorCodec.hmacHex("guest-cart:" + rawGuestCartToken);
    }

    private static void assertRowOwnership(
            CheckoutQuote quote, CustomerCheckoutSummary customer, String guestTokenHash) {
        if (customer != null) {
            if (!customer.customerId().equals(quote.customerId()) || quote.guestCartTokenHash() != null) {
                throw CommerceOsException.notFound("Checkout quote was not found.");
            }
            return;
        }
        if (quote.customerId() != null || !constantTimeEquals(guestTokenHash, quote.guestCartTokenHash())) {
            throw CommerceOsException.notFound("Checkout quote was not found.");
        }
    }

    private static void assertQuoteStatusActive(CheckoutQuote quote) {
        if (quote.status() == CheckoutQuoteStatus.EXPIRED) {
            throw CommerceOsException.of(ApiErrorCode.QUOTE_EXPIRED, "Checkout quote has expired.");
        }
        if (quote.status() != CheckoutQuoteStatus.ACTIVE) {
            throw CommerceOsException.conflict("Checkout quote is no longer valid.");
        }
    }

    private CheckoutQuoteSnapshot verifyIntegrity(CheckoutQuote quote) {
        try {
            return integrityCodec.deserializeAndVerifyConsistency(quote);
        } catch (RuntimeException ex) {
            throw CommerceOsException.conflict("Checkout quote integrity verification failed.");
        }
    }

    private static void assertSnapshotOwnership(
            CheckoutQuoteSnapshot snapshot, CustomerCheckoutSummary customer, String guestTokenHash) {
        var id = snapshot.identity();
        if (customer != null) {
            if (id.ownershipType() != OwnershipType.ACCOUNT
                    || !customer.customerId().equals(id.customerId())
                    || id.guestCartTokenHash() != null) {
                throw CommerceOsException.notFound("Checkout quote was not found.");
            }
            return;
        }
        if (id.ownershipType() != OwnershipType.GUEST
                || id.customerId() != null
                || !constantTimeEquals(guestTokenHash, id.guestCartTokenHash())) {
            throw CommerceOsException.notFound("Checkout quote was not found.");
        }
    }

    private static void assertNotExpired(CheckoutQuoteSnapshot snapshot, Instant dbNow) {
        var lc = snapshot.lifecycle();
        if (dbNow.isBefore(lc.createdAt()) || !dbNow.isBefore(lc.expiresAt())) {
            throw CommerceOsException.of(ApiErrorCode.QUOTE_EXPIRED, "Checkout quote has expired.");
        }
    }

    private void assertCartMatchesSnapshot(
            Cart cart,
            CheckoutQuoteSnapshot snapshot,
            CustomerCheckoutSummary customer,
            String guestTokenHash,
            Instant dbNow) {
        if (cart.status() != CartStatus.ACTIVE || cart.isExpiredAt(dbNow)) {
            throw CommerceOsException.of(ApiErrorCode.QUOTE_CHANGED, "Shopping cart is no longer active.");
        }
        assertCartOwnership(cart, customer, guestTokenHash);
        if (cart.version() != snapshot.identity().cartVersion()) {
            throw CommerceOsException.of(ApiErrorCode.QUOTE_CHANGED, "Shopping cart changed since quote creation.");
        }
        String snapshotCoupon =
                snapshot.coupon() == null ? null : snapshot.coupon().normalizedCode();
        if (!Objects.equals(cart.appliedCouponCode(), snapshotCoupon)) {
            throw CommerceOsException.of(ApiErrorCode.QUOTE_CHANGED, "Shopping cart coupon changed.");
        }
        assertCartItemsMatch(cart, snapshot);
    }

    private static void assertCartOwnership(Cart cart, CustomerCheckoutSummary customer, String guestTokenHash) {
        if (customer != null) {
            if (!customer.customerId().equals(cart.customerId()) || cart.guestTokenHash() != null) {
                throw CommerceOsException.of(ApiErrorCode.QUOTE_CHANGED, "Shopping cart ownership changed.");
            }
            return;
        }
        if (cart.customerId() != null || !constantTimeEquals(guestTokenHash, cart.guestTokenHash())) {
            throw CommerceOsException.of(ApiErrorCode.QUOTE_CHANGED, "Shopping cart ownership changed.");
        }
    }

    private void assertCartItemsMatch(Cart cart, CheckoutQuoteSnapshot snapshot) {
        List<CartItem> items = cartRepository.findItemsByCartId(cart.tenantId(), cart.id());
        if (items.size() != snapshot.lines().size()) {
            throw CommerceOsException.of(ApiErrorCode.QUOTE_CHANGED, "Shopping cart items changed.");
        }
        Map<String, QuoteLineSnapshot> expectedById =
                snapshot.lines().stream().collect(Collectors.toMap(QuoteLineSnapshot::lineId, Function.identity()));
        for (CartItem item : items) {
            QuoteLineSnapshot expected = expectedById.get(item.id().toString());
            if (expected == null
                    || !expected.variantId().equals(item.variantId())
                    || expected.quantity() != item.quantity()
                    || !expected.configurationHash().equals(item.configurationHash())) {
                throw CommerceOsException.of(ApiErrorCode.QUOTE_CHANGED, "Shopping cart items changed.");
            }
        }
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }
}
