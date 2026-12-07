package com.commerceos.orders.application;

import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderOwnershipType;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.shared.audit.ActorType;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** OpenAPI-safe merchant order summary, detail, snapshot, and pagination DTOs. */
public final class MerchantOrderDtos {

    private MerchantOrderDtos() {}

    @Schema(description = "Merchant order summary row for cursor-paginated order management lists.")
    public record MerchantOrderSummaryView(
            UUID orderId,
            String orderNumber,
            OrderStatus status,
            OrderPaymentMethod paymentMethod,
            OrderOwnershipType ownershipType,
            UUID customerId,
            boolean historicalCustomerExcluded,
            String currency,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long taxablePaise,
            long taxPaise,
            long grandTotalPaise,
            boolean exceptionFlag,
            Instant reservationExpiresAt,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Keyset cursor paginated merchant orders page.")
    public record MerchantOrderPageResponse(List<MerchantOrderSummaryView> items, String nextCursor, boolean hasMore) {}

    public record MerchantOrderContactView(String recipientName, String email, String phone, String ownershipType) {}

    public record MerchantOrderAddressView(
            UUID addressId,
            Long addressVersion,
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country) {}

    public record MerchantOrderPolicyView(
            int snapshotFormatVersion,
            UUID originLocationId,
            Long originVersion,
            String originStateCode,
            UUID shippingZoneId,
            Long shippingZoneVersion,
            String shippingMethod,
            Long taxPolicyVersion,
            String supplyType,
            String stateComponentType,
            Boolean taxInclusivePricing,
            String gstRegistrationType,
            UUID couponId,
            String couponCode) {}

    public record MerchantOrderAddonView(
            UUID addonId,
            UUID addonDefinitionId,
            String addonCode,
            OrderAddonType type,
            String label,
            String inputValue,
            int quantity,
            long pricePaise,
            long taxPaise,
            UUID componentVariantId,
            int componentUnitsPerItem) {}

    public record MerchantOrderLineView(
            UUID itemId,
            UUID productId,
            UUID variantId,
            String cartLineId,
            String productSlug,
            String sku,
            String title,
            String optionSignature,
            String hsnCode,
            String taxClass,
            UUID taxRuleId,
            Long taxRuleVersion,
            int gstRateBps,
            boolean codAllowed,
            int orderedQty,
            int allocatedQty,
            int cancelledQty,
            int shippedQty,
            int deliveredQty,
            int returnedQty,
            int replacementQty,
            int refundedQty,
            long unitPricePaise,
            long addonUnitTotalPaise,
            long configuredUnitPricePaise,
            long addonTotalPaise,
            long lineSubtotalPaise,
            long discountPaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long shippingPaise,
            long lineTotalPaise,
            List<MerchantOrderAddonView> addons) {}

    public record MerchantOrderHistoryView(
            UUID id,
            OrderStatus priorStatus,
            OrderStatus newStatus,
            String actor,
            ActorType actorType,
            String reason,
            Instant occurredAt,
            String correlationId) {}

    @Schema(description = "Full immutable merchant order detail view without sensitive credential hashes.")
    public record MerchantOrderDetailResponse(
            UUID orderId,
            String orderNumber,
            OrderStatus status,
            OrderPaymentMethod paymentMethod,
            OrderOwnershipType ownershipType,
            UUID customerId,
            UUID quoteId,
            UUID couponId,
            UUID stockReservationGroupId,
            UUID couponRedemptionId,
            boolean historicalCustomerExcluded,
            boolean testOrder,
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
            MerchantOrderContactView contact,
            MerchantOrderAddressView shippingAddress,
            MerchantOrderPolicyView policy,
            List<MerchantOrderLineView> items,
            List<MerchantOrderHistoryView> statusHistory,
            Instant reservationExpiresAt,
            Instant confirmedAt,
            Instant expiredAt,
            Instant cancelledAt,
            Instant completedAt,
            Instant anonymizedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}
}
