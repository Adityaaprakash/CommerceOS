package com.commerceos.checkout.application;

import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.orders.application.OrderReadService.OrderDetailProjection;
import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderOwnershipType;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.domain.CodCollectionStatus;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Request, response, and internal execution DTOs for storefront atomic checkout order placement
 * and order status queries.
 */
public final class CheckoutOrderDtos {

    private CheckoutOrderDtos() {}

    public record PlaceOrderRequest(
            @NotNull(message = "quoteId is required.") UUID quoteId,

            @Size(max = 320, message = "contactEmail cannot exceed 320 characters.")
            String contactEmail,

            @Size(max = 24, message = "contactPhone cannot exceed 24 characters.")
            String contactPhone,

            PaymentMethod paymentMethod) {

        public PlaceOrderRequest(UUID quoteId, String contactEmail, String contactPhone) {
            this(quoteId, contactEmail, contactPhone, null);
        }
    }

    public record OrderSummaryAddonView(
            UUID addonId,
            String addonCode,
            OrderAddonType type,
            String label,
            String inputValue,
            int quantity,
            long pricePaise,
            long taxPaise) {}

    public record OrderSummaryLineView(
            UUID itemId,
            UUID productId,
            UUID variantId,
            String sku,
            String title,
            String optionSignature,
            int quantity,
            long unitPricePaise,
            long addonUnitTotalPaise,
            long configuredUnitPricePaise,
            long discountPaise,
            long taxablePaise,
            long lineTotalPaise,
            List<OrderSummaryAddonView> addons) {}

    public record OrderPlacementResponse(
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
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise,
            CodCollectionStatus codCollectionStatus,
            UUID couponId,
            Instant reservationExpiresAt,
            boolean idempotentReplay,
            boolean guestAccessGranted,
            Instant placedAt,
            List<OrderSummaryLineView> items) {

        public static OrderPlacementResponse fromProjection(
                OrderDetailProjection detail, boolean idempotentReplay, boolean guestAccessGranted) {
            return fromProjection(detail, idempotentReplay, guestAccessGranted, null);
        }

        public static OrderPlacementResponse fromProjection(
                OrderDetailProjection detail,
                boolean idempotentReplay,
                boolean guestAccessGranted,
                CodCollectionStatus codCollectionStatus) {
            var order = detail.order();
            List<OrderSummaryLineView> lineViews = detail.items().stream()
                    .map(item -> {
                        var addons = detail.addonsByItemId().getOrDefault(item.id(), List.of()).stream()
                                .map(a -> new OrderSummaryAddonView(
                                        a.id(),
                                        a.addonCodeSnapshot(),
                                        a.type(),
                                        a.labelSnapshot(),
                                        a.inputValue(),
                                        a.quantity(),
                                        a.pricePaise(),
                                        a.taxPaise()))
                                .toList();
                        return new OrderSummaryLineView(
                                item.id(),
                                item.productId(),
                                item.variantId(),
                                item.skuSnapshot(),
                                item.titleSnapshot(),
                                item.optionSignatureSnapshot(),
                                item.orderedQty(),
                                item.unitPricePaise(),
                                item.addonUnitTotalPaise(),
                                item.configuredUnitPricePaise(),
                                item.discountPaise(),
                                item.taxablePaise(),
                                item.lineTotalPaise(),
                                addons);
                    })
                    .toList();
            return new OrderPlacementResponse(
                    order.id(),
                    order.displayNumber().value(),
                    order.status(),
                    order.paymentMethod(),
                    order.ownershipType(),
                    order.currency(),
                    order.subtotalPaise(),
                    order.discountPaise(),
                    order.shippingPaise(),
                    order.shippingDiscountPaise(),
                    order.codFeePaise(),
                    order.taxablePaise(),
                    order.cgstPaise(),
                    order.sgstPaise(),
                    order.utgstPaise(),
                    order.igstPaise(),
                    order.taxPaise(),
                    order.grandTotalPaise(),
                    codCollectionStatus,
                    order.couponId(),
                    order.reservationExpiresAt(),
                    idempotentReplay,
                    guestAccessGranted,
                    order.createdAt(),
                    lineViews);
        }
    }

    public record OrderPlacementExecution(
            OrderPlacementResponse response, String rawGuestOrderToken, boolean clearGuestCartCookie) {}
}
