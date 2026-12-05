package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.shared.money.Money;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Immutable OpenAPI request/response contracts for Phase 5C guest &amp; account shopping carts.
 * Client-supplied prices, discounts, tax amounts, stock quantities, and config hashes are never accepted.
 */
public final class CartDtos {

    private CartDtos() {}

    @Schema(description = "Add an item (with optional add-on selections) to the active shopping cart.")
    public record AddCartItemRequest(
            @NotNull(message = "variantId is required.") UUID variantId,

            @NotNull(message = "quantity is required.")
            @Min(value = 1, message = "quantity must be at least 1.")
            @Max(value = 50, message = "quantity exceeds maximum permitted per line.")
            Integer quantity,

            @Size(max = 20, message = "At most 20 add-on selections are permitted.")
            List<@Valid AddonSelectionInput> selections) {}

    @Schema(description = "Quantity-only update for an existing cart line (configuration edits replace the line).")
    public record UpdateCartItemQuantityRequest(
            @NotNull(message = "quantity is required.")
            @Min(value = 1, message = "quantity must be at least 1.")
            @Max(value = 50, message = "quantity exceeds maximum permitted per line.")
            Integer quantity) {}

    @Schema(description = "Apply or replace the single coupon code associated with the cart.")
    public record ApplyCartCouponRequest(
            @NotBlank(message = "couponCode is required.")
            @Size(min = 3, max = 32, message = "couponCode must be between 3 and 32 characters.")
            String couponCode) {}

    @Schema(description = "Validated add-on selection rendered inside a cart item response.")
    public record CartSelectionView(
            UUID addonId,
            String code,
            AddonType type,
            String labelSnapshot,
            String normalizedValue,
            long unitPriceDeltaPaise,
            UUID componentVariantId) {}

    @Schema(description = "Machine-readable non-fatal cart advisory/merge warning.")
    public record CartWarningView(
            String itemId,
            UUID productId,
            UUID variantId,
            String reasonCode,
            int requestedQuantity,
            int retainedQuantity,
            String message) {}

    @Schema(description = "Single configured cart line item priced server-side.")
    public record CartItemResponse(
            UUID itemId,
            UUID productId,
            String productTitle,
            String productSlug,
            UUID variantId,
            String sku,
            String optionSignature,
            int quantity,
            String configurationHash,
            List<CartSelectionView> selections,
            Money baseUnitPrice,
            Money addonUnitDelta,
            Money configuredUnitPrice,
            Money lineSubtotal,
            Money lineDiscount,
            Money estimatedLineTax,
            Money estimatedLineTotal,
            boolean available,
            Integer availableQuantity,
            long version) {}

    @Schema(description = "Current coupon preview status without consuming global or customer capacity.")
    public record CartCouponEvaluationSummary(
            String appliedCode,
            boolean eligible,
            CouponDiscountType discountType,
            Money eligibleBasis,
            Money discountAmount,
            String rejectionReason) {}

    @Schema(description = "Server-authoritative cart snapshot with estimated preview totals and warnings.")
    public record CartResponse(
            UUID cartId,
            boolean guestCart,
            String status,
            long version,
            Instant expiresAt,
            String appliedCouponCode,
            CartCouponEvaluationSummary coupon,
            List<CartItemResponse> items,
            int totalUnits,
            Money merchandiseSubtotal,
            Money discountTotal,
            Money estimatedTaxTotal,
            Money estimatedGrandTotal,
            String gstRegistrationType,
            String pricingMode,
            boolean pricingAuthoritativeEstimate,
            List<CartWarningView> warnings) {}
}
