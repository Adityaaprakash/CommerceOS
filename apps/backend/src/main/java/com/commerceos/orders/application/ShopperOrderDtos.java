package com.commerceos.orders.application;

import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderOwnershipType;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Safe customer-facing order history, order detail, and verified guest-tracking contracts. */
public final class ShopperOrderDtos {

    private ShopperOrderDtos() {}

    public record ShopperOrderItemPreview(
            UUID productId,
            UUID variantId,
            String sku,
            String title,
            String optionSignature,
            int quantity,
            long lineTotalPaise) {}

    public record ShopperOrderSummaryView(
            UUID orderId,
            String orderNumber,
            OrderStatus status,
            OrderPaymentMethod paymentMethod,
            OrderOwnershipType ownershipType,
            String currency,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long taxablePaise,
            long taxPaise,
            long grandTotalPaise,
            boolean exceptionFlag,
            int totalUnits,
            List<ShopperOrderItemPreview> itemPreviews,
            Instant createdAt,
            Instant updatedAt) {}

    public record ShopperOrderPageResponse(List<ShopperOrderSummaryView> items, String nextCursor, boolean hasMore) {}

    public record ShopperOrderAddonView(
            UUID addonId,
            String addonCode,
            OrderAddonType type,
            String label,
            String inputValue,
            int quantity,
            long pricePaise,
            long taxPaise) {}

    public record ShopperOrderLineView(
            UUID itemId,
            UUID productId,
            UUID variantId,
            String productSlug,
            String sku,
            String title,
            String optionSignature,
            boolean hasAddons,
            int orderedQty,
            int cancelledQty,
            int shippedQty,
            int deliveredQty,
            int returnedQty,
            int replacementQty,
            int refundedQty,
            long unitPricePaise,
            long addonUnitTotalPaise,
            long configuredUnitPricePaise,
            long discountPaise,
            long taxablePaise,
            long taxPaise,
            long lineTotalPaise,
            List<ShopperOrderAddonView> addons) {}

    public record ShopperOrderAddressView(
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country) {}

    public record ShopperOrderStatusEventView(
            OrderStatus priorStatus, OrderStatus newStatus, String reason, Instant occurredAt) {}

    public record ShopperOrderDetailResponse(
            UUID orderId,
            String orderNumber,
            OrderStatus status,
            OrderPaymentMethod paymentMethod,
            OrderOwnershipType ownershipType,
            boolean exceptionFlag,
            String currency,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise,
            String couponCode,
            ShopperOrderAddressView deliveryAddress,
            List<ShopperOrderLineView> items,
            List<ShopperOrderStatusEventView> statusHistory,
            Instant confirmedAt,
            Instant cancelledAt,
            Instant completedAt,
            Instant createdAt,
            Instant updatedAt) {}

    public record TrackingChallengeRequest(
            @NotBlank(message = "orderNumber is required.")
            @Size(max = 40, message = "orderNumber must not exceed 40 characters.")
            @Pattern(regexp = "^[A-Za-z0-9-]+$", message = "orderNumber contains invalid characters.")
            String orderNumber,

            @NotBlank(message = "email is required.")
            @Email(message = "email must be valid.")
            @Size(max = 320, message = "email must not exceed 320 characters.")
            String email) {}

    public record TrackingChallengeResponse(boolean accepted, String message, int resendCooldownSeconds) {}

    public record TrackingVerifyRequest(
            @NotBlank(message = "orderNumber is required.")
            @Size(max = 40, message = "orderNumber must not exceed 40 characters.")
            @Pattern(regexp = "^[A-Za-z0-9-]+$", message = "orderNumber contains invalid characters.")
            String orderNumber,

            @NotBlank(message = "email is required.")
            @Email(message = "email must be valid.")
            @Size(max = 320, message = "email must not exceed 320 characters.")
            String email,

            @NotBlank(message = "code is required.")
            @Pattern(regexp = "^[0-9]{6}$", message = "code must be a 6-digit numeric verification code.")
            String code) {}
}
