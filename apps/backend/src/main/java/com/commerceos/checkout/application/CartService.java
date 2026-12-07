package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogAddonDtos.ValidatedProductConfiguration;
import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.ResolvedVariantConfigurationLine;
import com.commerceos.checkout.application.CartAssemblyHelper.ResolvedCartData;
import com.commerceos.checkout.application.CartDtos.AddCartItemRequest;
import com.commerceos.checkout.application.CartDtos.ApplyCartCouponRequest;
import com.commerceos.checkout.application.CartDtos.CartResponse;
import com.commerceos.checkout.application.CartDtos.UpdateCartItemQuantityRequest;
import com.commerceos.checkout.application.CouponEvaluator.CouponEvaluationResult;
import com.commerceos.checkout.application.CouponEvaluator.CouponProbeContext;
import com.commerceos.checkout.application.PricingModels.PricingLineCommand;
import com.commerceos.checkout.domain.Cart;
import com.commerceos.checkout.domain.CartInputPolicy;
import com.commerceos.checkout.domain.CartItem;
import com.commerceos.checkout.domain.CartMergePolicy;
import com.commerceos.checkout.domain.CartMergePolicy.MergeAllocationResult;
import com.commerceos.checkout.domain.CartMergePolicy.MergeCandidate;
import com.commerceos.checkout.domain.CartMergePolicy.RetainedMergedLine;
import com.commerceos.checkout.domain.CartStatus;
import com.commerceos.checkout.domain.CartStoredSelection;
import com.commerceos.checkout.internal.config.CheckoutProperties;
import com.commerceos.checkout.internal.config.CheckoutProperties.CartProperties;
import com.commerceos.checkout.internal.config.GuestCartCookieHelper;
import com.commerceos.checkout.internal.persistence.CartJdbcRepository;
import com.commerceos.checkout.internal.persistence.CheckoutCursorCodec;
import com.commerceos.checkout.internal.ratelimit.RedisCouponProbeRateLimiter;
import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.CustomerCheckoutSummary;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.ShopperCartLoginMergePort;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Authoritative shopping cart application service supporting anonymous opaque-token guest carts,
 * authenticated account carts, quantity-only updates, shared component stock checks, preview
 * pricing &amp; non-consuming coupon probe protection, and deterministic login-time cart merging.
 */
@Service
public class CartService implements CartReadFacade, ShopperCartLoginMergePort {

    private final CartJdbcRepository cartRepository;
    private final CartAssemblyHelper assemblyHelper;
    private final CatalogReadFacade catalogReadFacade;
    private final CustomerReadFacade customerReadFacade;
    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final CheckoutCursorCodec cursorCodec;
    private final GuestCartCookieHelper cookieHelper;
    private final RedisCouponProbeRateLimiter probeRateLimiter;
    private final CartProperties cartProps;

    public CartService(
            CartJdbcRepository cartRepository,
            CartAssemblyHelper assemblyHelper,
            CatalogReadFacade catalogReadFacade,
            CustomerReadFacade customerReadFacade,
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            CheckoutCursorCodec cursorCodec,
            GuestCartCookieHelper cookieHelper,
            RedisCouponProbeRateLimiter probeRateLimiter,
            CheckoutProperties checkoutProperties) {
        this.cartRepository = Objects.requireNonNull(cartRepository, "cartRepository must not be null");
        this.assemblyHelper = Objects.requireNonNull(assemblyHelper, "assemblyHelper must not be null");
        this.catalogReadFacade = Objects.requireNonNull(catalogReadFacade, "catalogReadFacade must not be null");
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.cursorCodec = Objects.requireNonNull(cursorCodec, "cursorCodec must not be null");
        this.cookieHelper = Objects.requireNonNull(cookieHelper, "cookieHelper must not be null");
        this.probeRateLimiter = Objects.requireNonNull(probeRateLimiter, "probeRateLimiter must not be null");
        this.cartProps = Objects.requireNonNull(checkoutProperties, "checkoutProperties must not be null")
                .cart();
    }

    public CartResponse getCart(
            AuthenticatedActor actor, UUID tenantId, HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        assertShopperOrGuest(actor, tenantId);
        Optional<String> rawGuestToken = actor == null ? readCookieSafe(httpRequest, httpResponse) : Optional.empty();
        if (actor == null && rawGuestToken.isPresent() && !CartInputPolicy.isPlausibleGuestToken(rawGuestToken.get())) {
            cookieHelper.clearGuestCookie(httpResponse);
            throw invalidGuestToken();
        }
        try {
            return tenantTxExecutor.executeInTenantRepeatableReadTransaction(tenantId, () -> {
                requireActiveStorefrontTenant(tenantId);
                Instant dbNow = cartRepository.dbClockNow(tenantId);
                if (actor != null) {
                    CustomerCheckoutSummary customer = customerReadFacade
                            .findActiveCustomerForShopper(tenantId, actor.userId())
                            .orElseThrow(() -> CommerceOsException.forbidden("Customer account is inactive."));
                    Optional<Cart> cartOpt = cartRepository.findActiveByCustomerId(tenantId, customer.customerId());
                    if (cartOpt.isEmpty() || cartOpt.get().isExpiredAt(dbNow)) {
                        return assemblyHelper.buildEmptyCartResponse(tenantId, dbNow);
                    }
                    Cart cart = cartOpt.get();
                    List<CartItem> items = cartRepository.findItemsByCartId(tenantId, cart.id());
                    return assemblyHelper.buildCartResponse(cart, items, dbNow, List.of());
                }
                if (rawGuestToken.isEmpty()) {
                    return assemblyHelper.buildEmptyCartResponse(tenantId, dbNow);
                }
                Cart guestCart = requireActiveGuestCartRead(tenantId, rawGuestToken.get(), dbNow);
                List<CartItem> items = cartRepository.findItemsByCartId(tenantId, guestCart.id());
                return assemblyHelper.buildCartResponse(guestCart, items, dbNow, List.of());
            });
        } catch (CommerceOsException ex) {
            if (actor == null && ex.errorCode() == ApiErrorCode.AUTHENTICATION_REQUIRED) {
                cookieHelper.clearGuestCookie(httpResponse);
            }
            throw ex;
        }
    }

    public CartResponse addItem(
            AuthenticatedActor actor,
            UUID tenantId,
            AddCartItemRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        assertShopperOrGuest(actor, tenantId);
        int requestedQty =
                CartInputPolicy.validateQuantity(request.quantity(), "/quantity", cartProps.maxQuantityPerLine());

        Optional<String> existingGuestToken =
                actor == null ? readCookieSafe(httpRequest, httpResponse) : Optional.empty();
        if (actor == null
                && existingGuestToken.isPresent()
                && !CartInputPolicy.isPlausibleGuestToken(existingGuestToken.get())) {
            cookieHelper.clearGuestCookie(httpResponse);
            throw invalidGuestToken();
        }

        AddItemOutcome outcome;
        try {
            outcome = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                requireActiveStorefrontTenant(tenantId);
                Instant dbNow = cartRepository.dbClockNow(tenantId);
                ValidatedProductConfiguration validatedCfg = catalogReadFacade.validateVariantConfiguration(
                        tenantId, request.variantId(), request.selections(), true);

                CartResolution resolved = actor != null
                        ? lockOrCreateAccountCart(tenantId, actor.userId(), dbNow)
                        : lockOrCreateGuestCart(tenantId, existingGuestToken.orElse(null), dbNow);
                Cart lockedCart = resolved.cart();

                List<CartItem> existingItems = cartRepository.findItemsByCartId(tenantId, lockedCart.id());
                List<CartItem> proposed = applyAddToProposedItems(
                        tenantId, lockedCart.id(), validatedCfg, requestedQty, existingItems, dbNow);

                assemblyHelper.assertAggregateStockAvailable(tenantId, proposed);
                persistAddedOrIncrementedItem(
                        tenantId, lockedCart.id(), validatedCfg, requestedQty, existingItems, dbNow);

                List<CartItem> updatedItems = cartRepository.findItemsByCartId(tenantId, lockedCart.id());
                Cart bumped = touchAndRevalidateCoupon(lockedCart, updatedItems, dbNow);
                CartResponse response = assemblyHelper.buildCartResponse(bumped, updatedItems, dbNow, List.of());
                return new AddItemOutcome(response, resolved.freshRawGuestToken());
            });
        } catch (CommerceOsException ex) {
            if (actor == null && ex.errorCode() == ApiErrorCode.AUTHENTICATION_REQUIRED) {
                cookieHelper.clearGuestCookie(httpResponse);
            }
            throw ex;
        }

        if (outcome.freshGuestToken() != null) {
            cookieHelper.writeGuestCookie(httpResponse, outcome.freshGuestToken(), cartProps.guestCartTtl());
        }
        return outcome.response();
    }

    public CartResponse updateItemQuantity(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID itemId,
            long expectedCartVersion,
            UpdateCartItemQuantityRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(itemId, "itemId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        assertShopperOrGuest(actor, tenantId);
        int targetQty =
                CartInputPolicy.validateQuantity(request.quantity(), "/quantity", cartProps.maxQuantityPerLine());
        String guestToken = actor == null ? requireGuestCookieToken(httpRequest, httpResponse) : null;

        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                requireActiveStorefrontTenant(tenantId);
                Instant dbNow = cartRepository.dbClockNow(tenantId);
                Cart lockedCart = lockRequiredActiveCart(tenantId, actor, guestToken, dbNow);
                if (lockedCart.version() != expectedCartVersion) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED,
                            "Cart was modified concurrently. Refresh and retry with current ETag.");
                }

                List<CartItem> existingItems = cartRepository.findItemsByCartId(tenantId, lockedCart.id());
                CartItem target = existingItems.stream()
                        .filter(i -> i.id().equals(itemId))
                        .findFirst()
                        .orElseThrow(() -> CommerceOsException.notFound("Cart item was not found."));

                catalogReadFacade.validateVariantConfiguration(
                        tenantId,
                        target.variantId(),
                        CartAssemblyHelper.toSelectionInputs(target.configuration()),
                        true);

                List<CartItem> proposed = replaceQuantityInList(existingItems, itemId, targetQty, dbNow);
                int totalUnits = proposed.stream().mapToInt(CartItem::quantity).sum();
                CartInputPolicy.validateCartBounds(
                        proposed.size(), totalUnits, cartProps.maxLinesPerCart(), cartProps.maxUnitsPerCart());
                assemblyHelper.assertAggregateStockAvailable(tenantId, proposed);

                cartRepository.updateItemQuantity(tenantId, lockedCart.id(), itemId, targetQty, dbNow);
                List<CartItem> updatedItems = cartRepository.findItemsByCartId(tenantId, lockedCart.id());
                Cart bumped = touchAndRevalidateCoupon(lockedCart, updatedItems, dbNow);
                return assemblyHelper.buildCartResponse(bumped, updatedItems, dbNow, List.of());
            });
        } catch (CommerceOsException ex) {
            if (actor == null && ex.errorCode() == ApiErrorCode.AUTHENTICATION_REQUIRED) {
                cookieHelper.clearGuestCookie(httpResponse);
            }
            throw ex;
        }
    }

    public CartResponse removeItem(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID itemId,
            Long optionalExpectedVersion,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(itemId, "itemId must not be null");
        assertShopperOrGuest(actor, tenantId);
        String guestToken = actor == null ? requireGuestCookieToken(httpRequest, httpResponse) : null;

        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                requireActiveStorefrontTenant(tenantId);
                Instant dbNow = cartRepository.dbClockNow(tenantId);
                Cart lockedCart = lockRequiredActiveCart(tenantId, actor, guestToken, dbNow);
                if (optionalExpectedVersion != null && lockedCart.version() != optionalExpectedVersion) {
                    throw CommerceOsException.of(
                            ApiErrorCode.PRECONDITION_FAILED,
                            "Cart was modified concurrently. Refresh and retry with current ETag.");
                }
                int deleted = cartRepository.deleteItem(tenantId, lockedCart.id(), itemId);
                if (deleted == 0) {
                    throw CommerceOsException.notFound("Cart item was not found.");
                }
                List<CartItem> remaining = cartRepository.findItemsByCartId(tenantId, lockedCart.id());
                Cart bumped = touchAndRevalidateCoupon(lockedCart, remaining, dbNow);
                return assemblyHelper.buildCartResponse(bumped, remaining, dbNow, List.of());
            });
        } catch (CommerceOsException ex) {
            if (actor == null && ex.errorCode() == ApiErrorCode.AUTHENTICATION_REQUIRED) {
                cookieHelper.clearGuestCookie(httpResponse);
            }
            throw ex;
        }
    }

    public CartResponse clearCart(
            AuthenticatedActor actor, UUID tenantId, HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        assertShopperOrGuest(actor, tenantId);
        String guestToken = actor == null ? requireGuestCookieToken(httpRequest, httpResponse) : null;

        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                requireActiveStorefrontTenant(tenantId);
                Instant dbNow = cartRepository.dbClockNow(tenantId);
                Cart lockedCart = lockRequiredActiveCart(tenantId, actor, guestToken, dbNow);
                cartRepository.deleteAllItemsForCart(tenantId, lockedCart.id());
                Cart cleared = cartRepository.updateCartCouponAndBump(
                        tenantId, lockedCart.id(), null, resolveNewExpiry(lockedCart, dbNow), dbNow);
                return assemblyHelper.buildCartResponse(cleared, List.of(), dbNow, List.of());
            });
        } catch (CommerceOsException ex) {
            if (actor == null && ex.errorCode() == ApiErrorCode.AUTHENTICATION_REQUIRED) {
                cookieHelper.clearGuestCookie(httpResponse);
            }
            throw ex;
        }
    }

    public CartResponse applyCoupon(
            AuthenticatedActor actor,
            UUID tenantId,
            ApplyCartCouponRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(request, "request must not be null");
        assertShopperOrGuest(actor, tenantId);
        String guestToken = actor == null ? requireGuestCookieToken(httpRequest, httpResponse) : null;

        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                requireActiveStorefrontTenant(tenantId);
                Instant dbNow = cartRepository.dbClockNow(tenantId);
                Cart lockedCart = lockRequiredActiveCart(tenantId, actor, guestToken, dbNow);

                // Guest probes always rate-limit by tenant+IP (actorKey=null) to resist guest-token rotation.
                String probeActorKey = lockedCart.customerId() != null ? "shopper:" + lockedCart.customerId() : null;
                CouponProbeContext probeContext = new CouponProbeContext(probeActorKey, httpRequest);

                List<CartItem> items = cartRepository.findItemsByCartId(tenantId, lockedCart.id());
                ResolvedCartData resolved = assemblyHelper.resolveCatalogAndInventory(tenantId, items);
                List<PricingLineCommand> pricingLines = buildValidPricingLines(items, resolved);
                if (pricingLines.isEmpty()) {
                    probeRateLimiter.checkProbeLimit(tenantId, probeActorKey, httpRequest);
                    throw CommerceOsException.of(
                            ApiErrorCode.COUPON_INVALID, "Add an eligible item to your cart before applying a coupon.");
                }

                CouponEvaluationResult eval = assemblyHelper.tryEvaluateCouponForLines(
                        tenantId,
                        request.couponCode(),
                        lockedCart.customerId(),
                        pricingLines,
                        dbNow,
                        probeContext,
                        true);
                Cart updated = cartRepository.updateCartCouponAndBump(
                        tenantId, lockedCart.id(), eval.normalizedCode(), resolveNewExpiry(lockedCart, dbNow), dbNow);
                return assemblyHelper.buildCartResponse(updated, items, dbNow, List.of());
            });
        } catch (CommerceOsException ex) {
            if (actor == null && ex.errorCode() == ApiErrorCode.AUTHENTICATION_REQUIRED) {
                cookieHelper.clearGuestCookie(httpResponse);
            }
            throw ex;
        }
    }

    public CartResponse removeCoupon(
            AuthenticatedActor actor, UUID tenantId, HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        assertShopperOrGuest(actor, tenantId);
        String guestToken = actor == null ? requireGuestCookieToken(httpRequest, httpResponse) : null;

        try {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                requireActiveStorefrontTenant(tenantId);
                Instant dbNow = cartRepository.dbClockNow(tenantId);
                Cart lockedCart = lockRequiredActiveCart(tenantId, actor, guestToken, dbNow);
                Cart updated = cartRepository.updateCartCouponAndBump(
                        tenantId, lockedCart.id(), null, resolveNewExpiry(lockedCart, dbNow), dbNow);
                List<CartItem> items = cartRepository.findItemsByCartId(tenantId, lockedCart.id());
                return assemblyHelper.buildCartResponse(updated, items, dbNow, List.of());
            });
        } catch (CommerceOsException ex) {
            if (actor == null && ex.errorCode() == ApiErrorCode.AUTHENTICATION_REQUIRED) {
                cookieHelper.clearGuestCookie(httpResponse);
            }
            throw ex;
        }
    }

    @Override
    public Optional<CheckoutCartSnapshot> findActiveCartSnapshot(
            UUID tenantId, UUID shopperIdentityId, String rawGuestCartToken) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if ((shopperIdentityId == null) == (rawGuestCartToken == null)) {
            throw new IllegalArgumentException("Specify either shopperIdentityId or rawGuestCartToken.");
        }
        return tenantTxExecutor.executeInTenantRepeatableReadTransaction(tenantId, () -> {
            requireActiveStorefrontTenant(tenantId);
            Instant dbNow = cartRepository.dbClockNow(tenantId);
            Optional<Cart> cartOpt;
            if (shopperIdentityId != null) {
                Optional<CustomerCheckoutSummary> cust =
                        customerReadFacade.findActiveCustomerForShopper(tenantId, shopperIdentityId);
                if (cust.isEmpty()) {
                    return Optional.empty();
                }
                cartOpt = cartRepository.findActiveByCustomerId(
                        tenantId, cust.get().customerId());
            } else {
                if (!CartInputPolicy.isPlausibleGuestToken(rawGuestCartToken)) {
                    return Optional.empty();
                }
                cartOpt = cartRepository.findByGuestTokenHash(tenantId, hashGuestToken(rawGuestCartToken));
            }
            if (cartOpt.isEmpty()) {
                return Optional.empty();
            }
            Cart cart = cartOpt.get();
            if (cart.status() != CartStatus.ACTIVE || cart.isExpiredAt(dbNow)) {
                return Optional.empty();
            }
            List<CartItem> items = cartRepository.findItemsByCartId(tenantId, cart.id());
            ResolvedCartData resolved = assemblyHelper.resolveCatalogAndInventory(tenantId, items);
            List<CheckoutCartLineSnapshot> lineSnapshots = new ArrayList<>(items.size());
            int unavailableLineCount = 0;
            for (int i = 0; i < items.size(); i++) {
                CartItem item = items.get(i);
                ResolvedVariantConfigurationLine cat = resolved.catalogLines().get(i);
                if (!cat.valid() || cat.configuration() == null) {
                    unavailableLineCount++;
                    continue;
                }
                lineSnapshots.add(new CheckoutCartLineSnapshot(
                        item.id(),
                        cat.product().id(),
                        item.variantId(),
                        cat.variant().sku(),
                        item.quantity(),
                        cat.configuration().configurationHash(),
                        CartAssemblyHelper.toStoredSelections(cat.configuration()),
                        CartAssemblyHelper.toSelectionInputs(item.configuration()),
                        cat.configuration().componentRequirements()));
            }
            return Optional.of(new CheckoutCartSnapshot(
                    cart.id(),
                    tenantId,
                    cart.isGuest(),
                    cart.customerId(),
                    cart.guestTokenHash(),
                    cart.version(),
                    cart.appliedCouponCode(),
                    unavailableLineCount,
                    lineSnapshots));
        });
    }

    public CartResponse retryGuestCartMerge(
            AuthenticatedActor actor, UUID tenantId, HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (actor == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTHENTICATION_REQUIRED, "Sign in as a shopper before merging a guest cart.");
        }
        assertShopperOrGuest(actor, tenantId);
        CartMergeSummary summary = mergeGuestCartOnLogin(tenantId, actor.userId(), null, httpRequest, httpResponse);
        return tenantTxExecutor.executeInTenantRepeatableReadTransaction(tenantId, () -> {
            requireActiveStorefrontTenant(tenantId);
            Instant dbNow = cartRepository.dbClockNow(tenantId);
            CustomerCheckoutSummary customer = customerReadFacade
                    .findActiveCustomerForShopper(tenantId, actor.userId())
                    .orElseThrow(() -> CommerceOsException.forbidden("Customer account is inactive."));
            Optional<Cart> cartOpt = cartRepository.findActiveByCustomerId(tenantId, customer.customerId());
            if (cartOpt.isEmpty() || cartOpt.get().isExpiredAt(dbNow)) {
                return assemblyHelper.buildEmptyCartResponse(tenantId, dbNow);
            }
            Cart cart = cartOpt.get();
            List<CartItem> items = cartRepository.findItemsByCartId(tenantId, cart.id());
            return assemblyHelper.buildCartResponse(cart, items, dbNow, summary.warnings());
        });
    }

    @Override
    public CartMergeSummary mergeGuestCartOnLogin(
            UUID tenantId,
            UUID shopperIdentityId,
            String explicitRawGuestToken,
            HttpServletRequest request,
            HttpServletResponse response) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shopperIdentityId, "shopperIdentityId must not be null");

        String rawToken = explicitRawGuestToken != null
                ? explicitRawGuestToken
                : cookieHelper.readRawGuestToken(request).orElse(null);
        if (rawToken == null || rawToken.isBlank()) {
            return CartMergeSummary.empty();
        }
        if (!CartInputPolicy.isPlausibleGuestToken(rawToken)) {
            cookieHelper.clearGuestCookie(response);
            return new CartMergeSummary(true, false, null, 0L, List.of(), true);
        }

        String tokenHash = hashGuestToken(rawToken);
        CartMergeSummary summary = tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> mergeGuestCartInTx(tenantId, shopperIdentityId, tokenHash));

        if (summary.guestTokenCleared()) {
            cookieHelper.clearGuestCookie(response);
        }
        return summary;
    }

    private CartMergeSummary mergeGuestCartInTx(UUID tenantId, UUID shopperIdentityId, String guestTokenHash) {
        requireActiveStorefrontTenant(tenantId);
        Instant dbNow = cartRepository.dbClockNow(tenantId);

        Optional<CustomerCheckoutSummary> customerOpt =
                customerReadFacade.findActiveCustomerLockedForShareByShopperId(tenantId, shopperIdentityId);
        if (customerOpt.isEmpty()) {
            return CartMergeSummary.empty();
        }
        UUID customerId = customerOpt.get().customerId();

        Optional<Cart> preGuest = cartRepository.findByGuestTokenHash(tenantId, guestTokenHash);
        if (preGuest.isEmpty()) {
            return new CartMergeSummary(true, false, null, 0L, List.of(), true);
        }

        UUID targetAccountCartId = ensureActiveAccountCartId(tenantId, customerId, dbNow);
        UUID guestCartId = preGuest.get().id();

        List<Cart> lockedCarts =
                cartRepository.lockByIdsAscendingForUpdate(tenantId, List.of(targetAccountCartId, guestCartId));
        Cart lockedAccount = lockedCarts.stream()
                .filter(c -> c.id().equals(targetAccountCartId))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Target account cart vanished after creation."));
        Cart lockedGuest = lockedCarts.stream()
                .filter(c -> c.id().equals(guestCartId))
                .findFirst()
                .orElse(null);

        if (lockedGuest == null || !lockedGuest.isGuest()) {
            return new CartMergeSummary(true, false, lockedAccount.id(), lockedAccount.version(), List.of(), true);
        }
        if (lockedGuest.status() == CartStatus.MERGED) {
            boolean alreadySameAccount = lockedAccount.id().equals(lockedGuest.mergedIntoCartId());
            if (alreadySameAccount) {
                return new CartMergeSummary(true, false, lockedAccount.id(), lockedAccount.version(), List.of(), true);
            }
            return new CartMergeSummary(true, false, null, 0L, List.of(), true);
        }
        if (lockedGuest.status() != CartStatus.ACTIVE || lockedGuest.isExpiredAt(dbNow)) {
            if (lockedGuest.status() == CartStatus.ACTIVE && lockedGuest.isExpiredAt(dbNow)) {
                cartRepository.expireCart(tenantId, lockedGuest.id(), dbNow);
            }
            return new CartMergeSummary(true, false, lockedAccount.id(), lockedAccount.version(), List.of(), true);
        }

        return performDeterministicMerge(tenantId, lockedAccount, lockedGuest, dbNow);
    }

    private CartMergeSummary performDeterministicMerge(
            UUID tenantId, Cart lockedAccount, Cart lockedGuest, Instant dbNow) {
        List<CartItem> accountItems = cartRepository.findItemsByCartId(tenantId, lockedAccount.id());
        List<CartItem> guestItems = cartRepository.findItemsByCartId(tenantId, lockedGuest.id());

        List<CartItem> combinedForResolution = new ArrayList<>(accountItems.size() + guestItems.size());
        combinedForResolution.addAll(accountItems);
        combinedForResolution.addAll(guestItems);

        ResolvedCartData resolved = assemblyHelper.resolveCatalogAndInventory(tenantId, combinedForResolution);
        List<MergeCandidate> candidates = buildOrderedMergeCandidates(accountItems, guestItems, resolved);

        Map<UUID, Integer> availableMap = new LinkedHashMap<>();
        resolved.inventoryByVariant().forEach((varId, snap) -> availableMap.put(varId, Math.max(0, snap.available())));

        MergeAllocationResult allocation = CartMergePolicy.allocateMerge(
                candidates,
                availableMap,
                cartProps.maxQuantityPerLine(),
                cartProps.maxLinesPerCart(),
                cartProps.maxUnitsPerCart());

        List<CartMergeWarning> allWarnings = new ArrayList<>(allocation.warnings());
        syncMergedAccountItems(tenantId, lockedAccount.id(), accountItems, allocation.retainedLines(), dbNow);

        String winningCoupon = selectMergedCoupon(lockedAccount, lockedGuest, allWarnings);
        List<CartItem> mergedItems = cartRepository.findItemsByCartId(tenantId, lockedAccount.id());
        ResolvedCartData mergedResolved = assemblyHelper.resolveCatalogAndInventory(tenantId, mergedItems);
        List<PricingLineCommand> pricingLines = buildValidPricingLines(mergedItems, mergedResolved);

        String validatedCoupon = null;
        if (winningCoupon != null) {
            CouponEvaluationResult eval = assemblyHelper.tryEvaluateCouponForLines(
                    tenantId, winningCoupon, lockedAccount.customerId(), pricingLines, dbNow, null, false);
            if (eval != null) {
                validatedCoupon = eval.normalizedCode();
            } else {
                allWarnings.add(new CartMergeWarning(
                        "",
                        null,
                        null,
                        "COUPON_REMOVED",
                        0,
                        0,
                        "Coupon '" + winningCoupon + "' is no longer eligible on the merged cart and was removed."));
            }
        }

        Cart updatedAccount = cartRepository.updateCartCouponAndBump(
                tenantId, lockedAccount.id(), validatedCoupon, dbNow.plus(cartProps.accountCartTtl()), dbNow);

        cartRepository.deleteAllItemsForCart(tenantId, lockedGuest.id());
        cartRepository.markMergedGuestCart(tenantId, lockedGuest.id(), updatedAccount.id(), dbNow);

        return new CartMergeSummary(true, true, updatedAccount.id(), updatedAccount.version(), allWarnings, true);
    }

    private List<MergeCandidate> buildOrderedMergeCandidates(
            List<CartItem> accountItems, List<CartItem> guestItems, ResolvedCartData resolved) {
        record LineKey(UUID variantId, String configHash) {}
        Map<LineKey, MergeCandidate> mergedByKey = new LinkedHashMap<>();

        for (int i = 0; i < accountItems.size(); i++) {
            CartItem item = accountItems.get(i);
            ResolvedVariantConfigurationLine cat = resolved.catalogLines().get(i);
            LineKey key = new LineKey(item.variantId(), canonicalConfigHash(item, cat));
            mergedByKey.merge(key, toCandidate(item, cat, true, item.quantity(), 0), CartService::combineCandidates);
        }

        int offset = accountItems.size();
        for (int i = 0; i < guestItems.size(); i++) {
            CartItem item = guestItems.get(i);
            ResolvedVariantConfigurationLine cat = resolved.catalogLines().get(offset + i);
            LineKey key = new LineKey(item.variantId(), canonicalConfigHash(item, cat));
            MergeCandidate guestCandidate = toCandidate(item, cat, false, 0, item.quantity());
            mergedByKey.merge(key, guestCandidate, CartService::combineCandidates);
        }
        return List.copyOf(mergedByKey.values());
    }

    private static String canonicalConfigHash(CartItem item, ResolvedVariantConfigurationLine cat) {
        return (cat.valid() && cat.configuration() != null)
                ? cat.configuration().configurationHash()
                : item.configurationHash();
    }

    private static MergeCandidate toCandidate(
            CartItem item, ResolvedVariantConfigurationLine cat, boolean existedInAccount, int accQty, int guestQty) {
        List<CartStoredSelection> cfg = (cat.valid() && cat.configuration() != null)
                ? CartAssemblyHelper.toStoredSelections(cat.configuration())
                : item.configuration();
        String label = cat.product() != null ? cat.product().title() : "Selected item";
        String configHash = canonicalConfigHash(item, cat);
        return new MergeCandidate(
                item.id().toString(),
                item.productId(),
                item.variantId(),
                configHash,
                cfg,
                cat.valid(),
                cat.reasonCode(),
                label,
                existedInAccount,
                accQty,
                guestQty,
                CartAssemblyHelper.toComponentDemandUnits(cat.configuration()));
    }

    private static MergeCandidate combineCandidates(MergeCandidate first, MergeCandidate second) {
        boolean valid = first.validConfiguration() && second.validConfiguration();
        String invalidCode = !first.validConfiguration() ? first.invalidReasonCode() : second.invalidReasonCode();
        return new MergeCandidate(
                first.lineId(),
                first.productId(),
                first.variantId(),
                first.configurationHash(),
                first.configuration(),
                valid,
                invalidCode,
                first.itemLabel(),
                first.existedInAccount() || second.existedInAccount(),
                Math.addExact(first.accountQuantity(), second.accountQuantity()),
                Math.addExact(first.guestQuantity(), second.guestQuantity()),
                first.componentRequirements());
    }

    private void syncMergedAccountItems(
            UUID tenantId,
            UUID accountCartId,
            List<CartItem> existingAccountItems,
            List<RetainedMergedLine> retainedLines,
            Instant now) {
        Map<String, CartItem> existingByKey = new LinkedHashMap<>();
        for (CartItem item : existingAccountItems) {
            existingByKey.put(item.variantId() + "|" + item.configurationHash(), item);
        }

        Map<String, RetainedMergedLine> retainedByKey = new LinkedHashMap<>();
        for (RetainedMergedLine line : retainedLines) {
            retainedByKey.put(line.variantId() + "|" + line.configurationHash(), line);
        }

        for (CartItem item : existingAccountItems) {
            String key = item.variantId() + "|" + item.configurationHash();
            if (!retainedByKey.containsKey(key)) {
                cartRepository.deleteItem(tenantId, accountCartId, item.id());
            }
        }

        for (RetainedMergedLine line : retainedLines) {
            String key = line.variantId() + "|" + line.configurationHash();
            CartItem existing = existingByKey.get(key);
            if (existing != null) {
                if (existing.quantity() != line.quantity()) {
                    cartRepository.updateItemQuantity(tenantId, accountCartId, existing.id(), line.quantity(), now);
                }
            } else {
                cartRepository.insertItem(new CartItem(
                        UUID.randomUUID(),
                        tenantId,
                        accountCartId,
                        line.productId(),
                        line.variantId(),
                        line.configuration(),
                        line.configurationHash(),
                        line.quantity(),
                        1L,
                        now,
                        now));
            }
        }
    }

    private static String selectMergedCoupon(Cart accountCart, Cart guestCart, List<CartMergeWarning> warnings) {
        String accCode = accountCart.appliedCouponCode();
        String guestCode = guestCart.appliedCouponCode();
        if (accCode == null) {
            return guestCode;
        }
        if (guestCode != null && !accCode.equalsIgnoreCase(guestCode)) {
            warnings.add(new CartMergeWarning(
                    "",
                    null,
                    null,
                    "COUPON_REMOVED",
                    0,
                    0,
                    "Account coupon '" + accCode + "' was preserved and guest coupon '" + guestCode
                            + "' was replaced."));
        }
        return accCode;
    }

    private UUID ensureActiveAccountCartId(UUID tenantId, UUID customerId, Instant now) {
        Optional<Cart> existing = cartRepository.findActiveByCustomerId(tenantId, customerId);
        if (existing.isPresent()) {
            Cart cart = existing.get();
            if (!cart.isExpiredAt(now)) {
                return cart.id();
            }
            Optional<Cart> lockedExp = cartRepository.lockByIdForUpdate(tenantId, cart.id());
            if (lockedExp.isPresent()
                    && lockedExp.get().status() == CartStatus.ACTIVE
                    && lockedExp.get().isExpiredAt(now)) {
                cartRepository.expireCart(tenantId, cart.id(), now);
            } else if (lockedExp.isPresent() && lockedExp.get().status() == CartStatus.ACTIVE) {
                return lockedExp.get().id();
            }
        }
        Cart fresh = new Cart(
                UUID.randomUUID(),
                tenantId,
                customerId,
                null,
                CartStatus.ACTIVE,
                null,
                null,
                null,
                null,
                now.plus(cartProps.accountCartTtl()),
                1L,
                now,
                now);
        return cartRepository
                .insertActiveCartIfAbsent(fresh)
                .map(Cart::id)
                .orElseGet(() -> cartRepository
                        .findActiveByCustomerId(tenantId, customerId)
                        .map(Cart::id)
                        .orElseThrow(
                                () -> new IllegalStateException("Concurrent account cart initialization failed.")));
    }

    private record CartResolution(Cart cart, String freshRawGuestToken) {}

    private record AddItemOutcome(CartResponse response, String freshGuestToken) {}

    private CartResolution lockOrCreateAccountCart(UUID tenantId, UUID shopperIdentityId, Instant now) {
        CustomerCheckoutSummary customer = customerReadFacade
                .findActiveCustomerLockedForShareByShopperId(tenantId, shopperIdentityId)
                .orElseThrow(() -> CommerceOsException.forbidden("Customer account is inactive or unavailable."));
        Optional<Cart> existing = cartRepository.lockActiveByCustomerIdForUpdate(tenantId, customer.customerId());
        if (existing.isPresent()) {
            Cart c = existing.get();
            if (!c.isExpiredAt(now)) {
                return new CartResolution(c, null);
            }
            cartRepository.expireCart(tenantId, c.id(), now);
        }
        Cart fresh = new Cart(
                UUID.randomUUID(),
                tenantId,
                customer.customerId(),
                null,
                CartStatus.ACTIVE,
                null,
                null,
                null,
                null,
                now.plus(cartProps.accountCartTtl()),
                1L,
                now,
                now);
        Optional<Cart> inserted = cartRepository.insertActiveCartIfAbsent(fresh);
        if (inserted.isPresent()) {
            return new CartResolution(inserted.get(), null);
        }
        Cart winner = cartRepository
                .lockActiveByCustomerIdForUpdate(tenantId, customer.customerId())
                .orElseThrow(() -> new IllegalStateException("Account cart initialization race failed."));
        return new CartResolution(winner, null);
    }

    private CartResolution lockOrCreateGuestCart(UUID tenantId, String existingRawToken, Instant now) {
        if (existingRawToken != null) {
            return new CartResolution(lockRequiredActiveGuestCart(tenantId, existingRawToken, now), null);
        }
        String freshRaw = CartInputPolicy.generateOpaqueGuestToken();
        Cart fresh = new Cart(
                UUID.randomUUID(),
                tenantId,
                null,
                hashGuestToken(freshRaw),
                CartStatus.ACTIVE,
                null,
                null,
                null,
                null,
                now.plus(cartProps.guestCartTtl()),
                1L,
                now,
                now);
        Cart inserted = cartRepository
                .insertActiveCartIfAbsent(fresh)
                .orElseThrow(() -> new IllegalStateException("Guest cart initialization collision."));
        return new CartResolution(inserted, freshRaw);
    }

    private Cart lockRequiredActiveCart(UUID tenantId, AuthenticatedActor actor, String rawGuestToken, Instant now) {
        if (actor != null) {
            CustomerCheckoutSummary customer = customerReadFacade
                    .findActiveCustomerLockedForShareByShopperId(tenantId, actor.userId())
                    .orElseThrow(() -> CommerceOsException.forbidden("Customer account is inactive or unavailable."));
            Cart cart = cartRepository
                    .lockActiveByCustomerIdForUpdate(tenantId, customer.customerId())
                    .orElseThrow(() -> CommerceOsException.notFound("Shopping cart was not found."));
            if (cart.isExpiredAt(now)) {
                throw CommerceOsException.notFound("Shopping cart has expired.");
            }
            return cart;
        }
        return lockRequiredActiveGuestCart(tenantId, rawGuestToken, now);
    }

    private Cart requireActiveGuestCartRead(UUID tenantId, String rawGuestToken, Instant now) {
        String hash = hashGuestToken(rawGuestToken);
        Cart cart = cartRepository.findByGuestTokenHash(tenantId, hash).orElseThrow(CartService::invalidGuestToken);
        if (cart.status() != CartStatus.ACTIVE || cart.isExpiredAt(now)) {
            throw invalidGuestToken();
        }
        return cart;
    }

    private Cart lockRequiredActiveGuestCart(UUID tenantId, String rawGuestToken, Instant now) {
        if (!CartInputPolicy.isPlausibleGuestToken(rawGuestToken)) {
            throw invalidGuestToken();
        }
        String hash = hashGuestToken(rawGuestToken);
        Cart cart = cartRepository
                .lockByGuestTokenHashForUpdate(tenantId, hash)
                .orElseThrow(CartService::invalidGuestToken);
        if (cart.status() != CartStatus.ACTIVE || cart.isExpiredAt(now)) {
            throw invalidGuestToken();
        }
        return cart;
    }

    private Cart touchAndRevalidateCoupon(Cart lockedCart, List<CartItem> items, Instant now) {
        String nextCoupon = lockedCart.appliedCouponCode();
        if (nextCoupon != null) {
            if (items.isEmpty()) {
                nextCoupon = null;
            } else {
                ResolvedCartData resolved = assemblyHelper.resolveCatalogAndInventory(lockedCart.tenantId(), items);
                List<PricingLineCommand> pricingLines = buildValidPricingLines(items, resolved);
                CouponEvaluationResult eval = assemblyHelper.tryEvaluateCouponForLines(
                        lockedCart.tenantId(), nextCoupon, lockedCart.customerId(), pricingLines, now, null, false);
                if (eval == null) {
                    nextCoupon = null;
                } else {
                    nextCoupon = eval.normalizedCode();
                }
            }
        }
        return cartRepository.updateCartCouponAndBump(
                lockedCart.tenantId(), lockedCart.id(), nextCoupon, resolveNewExpiry(lockedCart, now), now);
    }

    private Instant resolveNewExpiry(Cart cart, Instant now) {
        return cart.isGuest() ? now.plus(cartProps.guestCartTtl()) : now.plus(cartProps.accountCartTtl());
    }

    private List<CartItem> applyAddToProposedItems(
            UUID tenantId,
            UUID cartId,
            ValidatedProductConfiguration cfg,
            int addQty,
            List<CartItem> existingItems,
            Instant now) {
        List<CartItem> proposed = new ArrayList<>(existingItems.size() + 1);
        boolean matched = false;
        for (CartItem item : existingItems) {
            if (item.variantId().equals(cfg.variantId())
                    && item.configurationHash().equals(cfg.configurationHash())) {
                matched = true;
                int mergedQty = CartInputPolicy.checkedAddQuantity(
                        item.quantity(), addQty, "/quantity", cartProps.maxQuantityPerLine());
                proposed.add(new CartItem(
                        item.id(),
                        item.tenantId(),
                        item.cartId(),
                        item.productId(),
                        item.variantId(),
                        item.configuration(),
                        item.configurationHash(),
                        mergedQty,
                        item.version() + 1,
                        item.createdAt(),
                        now));
            } else {
                proposed.add(item);
            }
        }
        if (!matched) {
            proposed.add(new CartItem(
                    UUID.randomUUID(),
                    tenantId,
                    cartId,
                    cfg.productId(),
                    cfg.variantId(),
                    CartAssemblyHelper.toStoredSelections(cfg),
                    cfg.configurationHash(),
                    addQty,
                    1L,
                    now,
                    now));
        }
        int totalUnits = proposed.stream().mapToInt(CartItem::quantity).sum();
        CartInputPolicy.validateCartBounds(
                proposed.size(), totalUnits, cartProps.maxLinesPerCart(), cartProps.maxUnitsPerCart());
        return proposed;
    }

    private void persistAddedOrIncrementedItem(
            UUID tenantId,
            UUID cartId,
            ValidatedProductConfiguration cfg,
            int addQty,
            List<CartItem> existingItems,
            Instant now) {
        for (CartItem item : existingItems) {
            if (item.variantId().equals(cfg.variantId())
                    && item.configurationHash().equals(cfg.configurationHash())) {
                int mergedQty = CartInputPolicy.checkedAddQuantity(
                        item.quantity(), addQty, "/quantity", cartProps.maxQuantityPerLine());
                cartRepository.updateItemQuantity(tenantId, cartId, item.id(), mergedQty, now);
                return;
            }
        }
        cartRepository.insertItem(new CartItem(
                UUID.randomUUID(),
                tenantId,
                cartId,
                cfg.productId(),
                cfg.variantId(),
                CartAssemblyHelper.toStoredSelections(cfg),
                cfg.configurationHash(),
                addQty,
                1L,
                now,
                now));
    }

    private static List<CartItem> replaceQuantityInList(List<CartItem> items, UUID itemId, int quantity, Instant now) {
        List<CartItem> out = new ArrayList<>(items.size());
        for (CartItem item : items) {
            if (item.id().equals(itemId)) {
                out.add(new CartItem(
                        item.id(),
                        item.tenantId(),
                        item.cartId(),
                        item.productId(),
                        item.variantId(),
                        item.configuration(),
                        item.configurationHash(),
                        quantity,
                        item.version() + 1,
                        item.createdAt(),
                        now));
            } else {
                out.add(item);
            }
        }
        return out;
    }

    private static List<PricingLineCommand> buildValidPricingLines(List<CartItem> items, ResolvedCartData resolved) {
        List<PricingLineCommand> lines = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            CartItem item = items.get(i);
            ResolvedVariantConfigurationLine catLine = resolved.catalogLines().get(i);
            if (!catLine.valid()) {
                continue;
            }
            lines.add(new PricingLineCommand(
                    item.id().toString(),
                    catLine.product().id(),
                    item.variantId(),
                    item.quantity(),
                    CartAssemblyHelper.toSelectionInputs(item.configuration())));
        }
        return lines;
    }

    private Optional<String> readCookieSafe(HttpServletRequest req, HttpServletResponse res) {
        try {
            return cookieHelper.readRawGuestToken(req);
        } catch (CommerceOsException ex) {
            cookieHelper.clearGuestCookie(res);
            throw ex;
        }
    }

    private String requireGuestCookieToken(HttpServletRequest req, HttpServletResponse res) {
        String token = readCookieSafe(req, res).orElse(null);
        if (!CartInputPolicy.isPlausibleGuestToken(token)) {
            cookieHelper.clearGuestCookie(res);
            throw invalidGuestToken();
        }
        return token;
    }

    private String hashGuestToken(String rawGuestToken) {
        return cursorCodec.hmacHex("guest-cart:" + rawGuestToken);
    }

    private void requireActiveStorefrontTenant(UUID tenantId) {
        TenantRecord tenant = tenantDirectory
                .findTenantById(tenantId)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenant was not found."));
        if (tenant.status() != TenantStatus.ACTIVE || !tenant.storefrontPublished()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenant is not active or published.");
        }
    }

    private static void assertShopperOrGuest(AuthenticatedActor actor, UUID tenantId) {
        if (actor == null) {
            return;
        }
        if (actor.audience() != AuthAudience.SHOPPER) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Only shopper or storefront guest sessions may access carts.");
        }
        if (actor.authState() != AuthSessionState.AUTHENTICATED) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Shopper session is not active.");
        }
        if (actor.tenantId() != null && !actor.tenantId().equals(tenantId)) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Shopper session belongs to a different storefront tenant.");
        }
    }

    private static CommerceOsException invalidGuestToken() {
        return CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Guest cart token is invalid or expired.");
    }
}
