package com.commerceos.checkout.application;

import com.commerceos.checkout.application.CheckoutQuoteDtos.CheckoutQuoteAddonView;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CheckoutQuoteAddressView;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CheckoutQuoteCouponView;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CheckoutQuoteGstSummaryView;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CheckoutQuoteLineTaxView;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CheckoutQuoteLineView;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CheckoutQuoteResponse;
import com.commerceos.checkout.application.CheckoutQuoteDtos.CreateCheckoutQuoteRequest;
import com.commerceos.checkout.application.CheckoutQuoteDtos.GuestAddressInput;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.ShippingCalculation;
import com.commerceos.checkout.domain.Cart;
import com.commerceos.checkout.domain.CartInputPolicy;
import com.commerceos.checkout.domain.CartStatus;
import com.commerceos.checkout.domain.CheckoutQuote;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteAddressSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLineSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePaymentMethod;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxBreakdown;
import com.commerceos.checkout.domain.CheckoutQuoteStatus;
import com.commerceos.checkout.internal.config.CheckoutProperties;
import com.commerceos.checkout.internal.config.CheckoutProperties.QuoteRateLimitProperties;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.persistence.CartJdbcRepository;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteIntegrityCodec;
import com.commerceos.checkout.internal.persistence.CheckoutQuoteJdbcRepository;
import com.commerceos.customers.application.CustomerReadFacade.AddressSnapshotData;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.shared.ratelimit.PublicRateLimiter;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;

/**
 * Orchestrates server-authoritative checkout quote calculation, PostgreSQL DB-clock expiration,
 * HMAC integrity signing, and atomic persistence inside one write-capable {@code REPEATABLE READ}
 * tenant transaction without reserving stock or coupon capacity.
 */
@Service
public class CheckoutQuoteService {

    private final TenantTransactionExecutor transactions;
    private final TenantDirectory tenantDirectory;
    private final CheckoutShippingCalculationService shippingCalculationService;
    private final CartJdbcRepository cartRepository;
    private final CheckoutQuoteJdbcRepository quoteRepository;
    private final CheckoutQuoteIntegrityCodec integrityCodec;
    private final CheckoutCursorCodec cursorCodec;
    private final GuestCartCookieHelper cookieHelper;
    private final PublicRateLimiter publicRateLimiter;
    private final QuoteRateLimitProperties rateLimitProps;
    private final EntitlementChecker entitlementChecker;

    public CheckoutQuoteService(
            TenantTransactionExecutor transactions,
            TenantDirectory tenantDirectory,
            CheckoutShippingCalculationService shippingCalculationService,
            CartJdbcRepository cartRepository,
            CheckoutQuoteJdbcRepository quoteRepository,
            CheckoutQuoteIntegrityCodec integrityCodec,
            CheckoutCursorCodec cursorCodec,
            GuestCartCookieHelper cookieHelper,
            PublicRateLimiter publicRateLimiter,
            CheckoutProperties checkoutProperties) {
        this(
                transactions,
                tenantDirectory,
                shippingCalculationService,
                cartRepository,
                quoteRepository,
                integrityCodec,
                cursorCodec,
                cookieHelper,
                publicRateLimiter,
                checkoutProperties,
                null,
                false);
    }

    @Autowired
    public CheckoutQuoteService(
            TenantTransactionExecutor transactions,
            TenantDirectory tenantDirectory,
            CheckoutShippingCalculationService shippingCalculationService,
            CartJdbcRepository cartRepository,
            CheckoutQuoteJdbcRepository quoteRepository,
            CheckoutQuoteIntegrityCodec integrityCodec,
            CheckoutCursorCodec cursorCodec,
            GuestCartCookieHelper cookieHelper,
            PublicRateLimiter publicRateLimiter,
            CheckoutProperties checkoutProperties,
            EntitlementChecker entitlementChecker) {
        this(
                transactions,
                tenantDirectory,
                shippingCalculationService,
                cartRepository,
                quoteRepository,
                integrityCodec,
                cursorCodec,
                cookieHelper,
                publicRateLimiter,
                checkoutProperties,
                Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null"),
                true);
    }

    private CheckoutQuoteService(
            TenantTransactionExecutor transactions,
            TenantDirectory tenantDirectory,
            CheckoutShippingCalculationService shippingCalculationService,
            CartJdbcRepository cartRepository,
            CheckoutQuoteJdbcRepository quoteRepository,
            CheckoutQuoteIntegrityCodec integrityCodec,
            CheckoutCursorCodec cursorCodec,
            GuestCartCookieHelper cookieHelper,
            PublicRateLimiter publicRateLimiter,
            CheckoutProperties checkoutProperties,
            EntitlementChecker entitlementChecker,
            boolean entitlementEnforced) {
        this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.shippingCalculationService =
                Objects.requireNonNull(shippingCalculationService, "shippingCalculationService must not be null");
        this.cartRepository = Objects.requireNonNull(cartRepository, "cartRepository must not be null");
        this.quoteRepository = Objects.requireNonNull(quoteRepository, "quoteRepository must not be null");
        this.integrityCodec = Objects.requireNonNull(integrityCodec, "integrityCodec must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.cookieHelper = Objects.requireNonNull(cookieHelper, "cookieHelper must not be null");
        this.publicRateLimiter = Objects.requireNonNull(publicRateLimiter, "publicRateLimiter must not be null");
        this.rateLimitProps = Objects.requireNonNull(checkoutProperties, "checkoutProperties must not be null")
                .quoteRateLimit();
        this.entitlementChecker = entitlementChecker;
    }

    public CheckoutQuoteResponse createQuote(
            AuthenticatedActor actor,
            UUID tenantId,
            CreateCheckoutQuoteRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");

        publicRateLimiter.checkTenantIpLimit(
                "checkout-quote",
                tenantId,
                httpRequest,
                rateLimitProps.maxRequestsPerIp(),
                rateLimitProps.window(),
                rateLimitProps.outagePolicy());

        assertShopperOrGuest(actor, tenantId);
        validateRequestShape(actor, request);

        String rawGuestToken = actor == null ? readAndValidateGuestCookie(httpRequest, httpResponse) : null;
        AddressSnapshotData guestAddress = actor == null ? toGuestAddressSnapshot(request.guestAddress()) : null;

        try {
            return transactions.executeInTenantWriteRepeatableReadTransaction(
                    tenantId, () -> createQuoteInTx(actor, tenantId, request, rawGuestToken, guestAddress));
        } catch (ConcurrencyFailureException ex) {
            throw CommerceOsException.conflict("Checkout state changed concurrently; retry quote creation.");
        } catch (CommerceOsException ex) {
            if (actor == null && ex.errorCode() == ApiErrorCode.AUTHENTICATION_REQUIRED) {
                cookieHelper.clearGuestCookie(httpResponse);
            }
            throw ex;
        }
    }

    private CheckoutQuoteResponse createQuoteInTx(
            AuthenticatedActor actor,
            UUID tenantId,
            CreateCheckoutQuoteRequest request,
            String rawGuestToken,
            AddressSnapshotData guestAddress) {
        // Global lock order: tenants (FOR SHARE) -> customers (FOR SHARE) -> carts (FOR SHARE).
        assertTenantEligible(tenantId);
        String guestTokenHash = actor == null ? requireActiveGuestTokenHash(tenantId, rawGuestToken) : null;

        ShippingCalculation calc = shippingCalculationService.calculate(
                tenantId,
                actor != null ? actor.userId() : null,
                rawGuestToken,
                request.cartVersion(),
                request.addressId(),
                guestAddress,
                request.paymentMethod());

        Cart lockedCart = cartRepository
                .lockByIdForShare(tenantId, calc.context().cart().cartId())
                .orElseThrow(() -> CommerceOsException.notFound("Active cart was not found."));
        Instant createdAt = quoteRepository.dbClockNow(tenantId).truncatedTo(ChronoUnit.MICROS);
        assertLockedCartMatchesRequest(lockedCart, actor, request.cartVersion(), createdAt);

        Instant expiresAt = createdAt.plus(CheckoutQuoteSnapshot.QUOTE_LIFETIME);
        UUID quoteId = UUID.randomUUID();
        CheckoutQuoteSnapshot snapshot = CheckoutQuoteSnapshotFactory.fromCalculation(
                quoteId, CheckoutQuoteIntegrityCodec.KEY_ID, calc, guestTokenHash, createdAt, expiresAt);
        String quoteHash = integrityCodec.sign(snapshot);

        CheckoutQuote entity = new CheckoutQuote(
                quoteId,
                tenantId,
                snapshot.identity().cartId(),
                snapshot.identity().cartVersion(),
                snapshot.identity().customerId(),
                snapshot.identity().guestCartTokenHash(),
                snapshot.coupon() == null ? null : snapshot.coupon().couponId(),
                snapshot.shipping().shippingZoneId(),
                snapshot.taxContext().currency(),
                integrityCodec.serializeComponents(snapshot),
                snapshot.payment().codFeePaise(),
                snapshot.totals().grandTotalPaise(),
                integrityCodec.serializeAddress(snapshot.deliveryAddress()),
                snapshot.taxContext().taxPolicyVersion(),
                expiresAt,
                quoteHash,
                CheckoutQuoteStatus.ACTIVE,
                createdAt,
                null);
        quoteRepository.insert(entity);
        return toResponse(snapshot);
    }

    private void assertTenantEligible(UUID tenantId) {
        TenantRecord tenant = tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenant was not found."));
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
            entitlementChecker.requireActiveEntitlementAccess(tenantId);
        }
    }

    private String requireActiveGuestTokenHash(UUID tenantId, String rawGuestToken) {
        String guestTokenHash = cursorCodec.hmacHex("guest-cart:" + rawGuestToken);
        Instant preCheckNow = quoteRepository.dbClockNow(tenantId);
        Cart guestCart = cartRepository
                .findByGuestTokenHash(tenantId, guestTokenHash)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.AUTHENTICATION_REQUIRED, "Guest cart token is invalid or expired."));
        if (guestCart.status() != CartStatus.ACTIVE || guestCart.isExpiredAt(preCheckNow)) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Guest cart token is invalid or expired.");
        }
        return guestTokenHash;
    }

    private static void assertLockedCartMatchesRequest(
            Cart lockedCart, AuthenticatedActor actor, long expectedVersion, Instant now) {
        if (lockedCart.status() != CartStatus.ACTIVE || lockedCart.isExpiredAt(now)) {
            if (actor == null) {
                throw CommerceOsException.of(
                        ApiErrorCode.AUTHENTICATION_REQUIRED, "Guest cart token is invalid or expired.");
            }
            throw CommerceOsException.conflict("Shopping cart is no longer active.");
        }
        if (lockedCart.version() != expectedVersion) {
            throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Cart version changed.");
        }
    }

    private String readAndValidateGuestCookie(HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        Optional<String> raw;
        try {
            raw = cookieHelper.readRawGuestToken(httpRequest);
        } catch (CommerceOsException ex) {
            cookieHelper.clearGuestCookie(httpResponse);
            throw ex;
        }
        if (raw.isEmpty() || !CartInputPolicy.isPlausibleGuestToken(raw.get())) {
            if (raw.isPresent()) {
                cookieHelper.clearGuestCookie(httpResponse);
            }
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Guest cart token is missing or invalid.");
        }
        return raw.get();
    }

    private static void validateRequestShape(AuthenticatedActor actor, CreateCheckoutQuoteRequest request) {
        if (actor != null) {
            if (request.addressId() == null) {
                throw CommerceOsException.validationFailed(
                        "addressId is required for authenticated checkout.",
                        List.of(new FieldViolation("/addressId", "addressId is required.", "REQUIRED")));
            }
            if (request.guestAddress() != null) {
                throw CommerceOsException.validationFailed(
                        "guestAddress must not be supplied for authenticated checkout.",
                        List.of(new FieldViolation(
                                "/guestAddress",
                                "guestAddress is not allowed for authenticated shoppers.",
                                "FORBIDDEN")));
            }
            return;
        }
        if (request.guestAddress() == null) {
            throw CommerceOsException.validationFailed(
                    "guestAddress is required for guest checkout.",
                    List.of(new FieldViolation("/guestAddress", "guestAddress is required.", "REQUIRED")));
        }
        if (request.addressId() != null) {
            throw CommerceOsException.validationFailed(
                    "addressId must not be supplied for guest checkout.",
                    List.of(new FieldViolation(
                            "/addressId", "addressId is not allowed for guest checkout.", "FORBIDDEN")));
        }
    }

    private static AddressSnapshotData toGuestAddressSnapshot(GuestAddressInput input) {
        return new AddressSnapshotData(
                null,
                null,
                null,
                input.recipientName(),
                input.phone(),
                input.line1(),
                input.line2(),
                input.city(),
                input.stateCode(),
                input.postalCode(),
                input.country());
    }

    private static void assertShopperOrGuest(AuthenticatedActor actor, UUID tenantId) {
        if (actor == null) {
            return;
        }
        if (actor.audience() != AuthAudience.SHOPPER) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Only shopper or storefront guest sessions may create quotes.");
        }
        if (actor.authState() != AuthSessionState.AUTHENTICATED) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Shopper session is not active.");
        }
        if (actor.tenantId() != null && !actor.tenantId().equals(tenantId)) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Shopper session belongs to a different storefront tenant.");
        }
    }

    private static CheckoutQuoteResponse toResponse(CheckoutQuoteSnapshot s) {
        String currency = s.taxContext().currency();
        List<CheckoutQuoteLineView> items =
                s.lines().stream().map(line -> toLineView(line, currency)).toList();
        QuoteAddressSnapshot addr = s.deliveryAddress();
        CheckoutQuoteAddressView addressView = new CheckoutQuoteAddressView(
                addr.addressId(),
                addr.recipientName(),
                addr.phone(),
                addr.line1(),
                addr.line2(),
                addr.city(),
                addr.stateCode(),
                addr.postalCode(),
                addr.country());
        CheckoutQuoteCouponView couponView = s.coupon() == null
                ? null
                : new CheckoutQuoteCouponView(
                        s.coupon().couponId(),
                        s.coupon().normalizedCode(),
                        s.coupon().discountType(),
                        Money.ofMinor(s.coupon().merchandiseDiscountPaise(), currency),
                        s.coupon().freeShippingBenefit());
        var tot = s.totals();
        var ctx = s.taxContext();
        return new CheckoutQuoteResponse(
                s.identity().quoteId(),
                s.identity().cartId(),
                s.identity().cartVersion(),
                s.identity().ownershipType() == CheckoutQuoteSnapshot.OwnershipType.GUEST,
                s.payment().paymentMethod() == QuotePaymentMethod.COD ? PaymentMethod.COD : PaymentMethod.PREPAID,
                currency,
                s.coupon() == null ? null : s.coupon().normalizedCode(),
                couponView,
                items,
                addressView,
                Money.ofMinor(tot.configuredMerchandiseSubtotalPaise(), currency),
                Money.ofMinor(tot.totalMerchandiseDiscountPaise(), currency),
                Money.ofMinor(tot.merchandisePayablePaise(), currency),
                Money.ofMinor(s.shipping().shippingBeforeDiscountPaise(), currency),
                Money.ofMinor(s.shipping().shippingDiscountPaise(), currency),
                Money.ofMinor(tot.shippingPayablePaise(), currency),
                Money.ofMinor(s.payment().codFeePaise(), currency),
                Money.ofMinor(tot.codPayablePaise(), currency),
                Money.ofMinor(tot.aggregateTaxablePaise(), currency),
                new CheckoutQuoteGstSummaryView(
                        Money.ofMinor(tot.cgstPaise(), currency),
                        Money.ofMinor(tot.sgstPaise(), currency),
                        Money.ofMinor(tot.utgstPaise(), currency),
                        Money.ofMinor(tot.igstPaise(), currency),
                        Money.ofMinor(tot.totalGstPaise(), currency),
                        ctx.gstRegistrationType(),
                        ctx.taxInclusivePricing(),
                        ctx.supplyType()),
                Money.ofMinor(tot.totalGstPaise(), currency),
                Money.ofMinor(tot.grandTotalPaise(), currency),
                s.lifecycle().createdAt(),
                s.lifecycle().expiresAt());
    }

    private static CheckoutQuoteLineView toLineView(QuoteLineSnapshot line, String currency) {
        List<CheckoutQuoteAddonView> addons = line.addons().stream()
                .map(a -> new CheckoutQuoteAddonView(
                        a.addonId(),
                        a.code(),
                        a.type(),
                        a.label(),
                        a.normalizedValue(),
                        Money.ofMinor(a.unitPricePaise(), currency)))
                .toList();
        QuoteTaxBreakdown tb = line.taxBreakdown();
        return new CheckoutQuoteLineView(
                line.lineId(),
                line.productId(),
                line.productTitle(),
                line.variantId(),
                line.sku(),
                line.optionSignature(),
                line.quantity(),
                addons,
                Money.ofMinor(line.baseUnitPricePaise(), currency),
                Money.ofMinor(line.addonUnitTotalPaise(), currency),
                Money.ofMinor(line.configuredUnitPricePaise(), currency),
                Money.ofMinor(line.extendedLineAmountPaise(), currency),
                Money.ofMinor(line.totalDiscountPaise(), currency),
                Money.ofMinor(line.taxableAmountPaise(), currency),
                new CheckoutQuoteLineTaxView(
                        Money.ofMinor(tb.cgstPaise(), currency),
                        Money.ofMinor(tb.sgstPaise(), currency),
                        Money.ofMinor(tb.utgstPaise(), currency),
                        Money.ofMinor(tb.igstPaise(), currency),
                        Money.ofMinor(tb.totalTaxPaise(), currency),
                        tb.gstRateBps()),
                Money.ofMinor(line.finalLinePayablePaise(), currency));
    }
}
