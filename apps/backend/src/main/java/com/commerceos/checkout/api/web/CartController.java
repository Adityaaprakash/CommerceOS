package com.commerceos.checkout.api.web;

import com.commerceos.checkout.application.CartDtos.AddCartItemRequest;
import com.commerceos.checkout.application.CartDtos.ApplyCartCouponRequest;
import com.commerceos.checkout.application.CartDtos.CartResponse;
import com.commerceos.checkout.application.CartDtos.UpdateCartItemQuantityRequest;
import com.commerceos.checkout.application.CartService;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.web.TenantRequestHeaders;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Ownership-aware storefront shopping cart endpoints supporting anonymous opaque-cookie guest
 * carts and authenticated shopper account carts with CSRF protection and private cache control.
 */
@RestController
@RequestMapping("/api/v1/cart")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Tag(
        name = "Shopping Cart",
        description = "Tenant-scoped guest and authenticated shopping cart operations, pricing preview, and coupons")
public class CartController {

    private final CartService cartService;

    public CartController(CartService cartService) {
        this.cartService = Objects.requireNonNull(cartService, "cartService must not be null");
    }

    @GetMapping
    @Operation(summary = "Get active shopping cart with server pricing preview and availability status")
    public ResponseEntity<CartResponse> getCart(
            @AuthenticationPrincipal AuthenticatedActor actor,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CartResponse response = cartService.getCart(actor, tenantId, httpRequest, httpResponse);
        return buildCartResponse(response);
    }

    @PostMapping("/items")
    @Operation(summary = "Add a configured variant to the active cart (accumulating identical configurations)")
    public ResponseEntity<CartResponse> addItem(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody AddCartItemRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CartResponse response = cartService.addItem(actor, tenantId, request, httpRequest, httpResponse);
        return buildCartResponse(response);
    }

    @PatchMapping("/items/{itemId}")
    @Operation(summary = "Quantity-only update for an existing cart line (requires If-Match cart ETag)")
    public ResponseEntity<CartResponse> updateItemQuantity(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID itemId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            @Valid @RequestBody UpdateCartItemQuantityRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        long expectedVersion = TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch);
        CartResponse response = cartService.updateItemQuantity(
                actor, tenantId, itemId, expectedVersion, request, httpRequest, httpResponse);
        return buildCartResponse(response);
    }

    @DeleteMapping("/items/{itemId}")
    @Operation(summary = "Remove a line item from the active cart")
    public ResponseEntity<CartResponse> removeItem(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @PathVariable UUID itemId,
            @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = false)
                    @RequestHeader(value = "If-Match", required = false)
                    String ifMatch,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        Long optionalVersion = ifMatch != null ? TenantRequestHeaders.parseRequiredIfMatchVersion(ifMatch) : null;
        CartResponse response =
                cartService.removeItem(actor, tenantId, itemId, optionalVersion, httpRequest, httpResponse);
        return buildCartResponse(response);
    }

    @DeleteMapping
    @Operation(summary = "Clear all line items and any coupon from the active cart")
    public ResponseEntity<CartResponse> clearCart(
            @AuthenticationPrincipal AuthenticatedActor actor,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CartResponse response = cartService.clearCart(actor, tenantId, httpRequest, httpResponse);
        return buildCartResponse(response);
    }

    @PutMapping("/coupon")
    @Operation(summary = "Apply a coupon code to the cart preview (rate-limited, consumes no capacity)")
    public ResponseEntity<CartResponse> applyCoupon(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @Valid @RequestBody ApplyCartCouponRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CartResponse response = cartService.applyCoupon(actor, tenantId, request, httpRequest, httpResponse);
        return buildCartResponse(response);
    }

    @DeleteMapping("/coupon")
    @Operation(summary = "Remove the associated coupon code from the cart")
    public ResponseEntity<CartResponse> removeCoupon(
            @AuthenticationPrincipal AuthenticatedActor actor,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CartResponse response = cartService.removeCoupon(actor, tenantId, httpRequest, httpResponse);
        return buildCartResponse(response);
    }

    @PostMapping("/merge")
    @Operation(summary = "Retry or apply guest cookie cart merge into the authenticated shopper account cart")
    public ResponseEntity<CartResponse> retryMerge(
            @AuthenticationPrincipal AuthenticatedActor actor,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        UUID tenantId = TenantContextHolder.requireCurrentTenantId();
        CartResponse response = cartService.retryGuestCartMerge(actor, tenantId, httpRequest, httpResponse);
        return buildCartResponse(response);
    }

    private static ResponseEntity<CartResponse> buildCartResponse(CartResponse response) {
        ResponseEntity.BodyBuilder builder =
                ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate());
        if (response.version() >= 1L) {
            builder.eTag(Long.toString(response.version()));
        }
        return builder.body(response);
    }
}
