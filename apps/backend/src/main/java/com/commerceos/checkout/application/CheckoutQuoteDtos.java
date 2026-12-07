package com.commerceos.checkout.application;

import com.commerceos.catalog.domain.AddonType;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.SupplyType;
import com.commerceos.shared.money.Money;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 request and shopper-safe response contracts for Phase 5D.4 checkout quote creation.
 */
public final class CheckoutQuoteDtos {

    private CheckoutQuoteDtos() {}

    @Schema(description = "Validated guest delivery address input when creating a guest checkout quote.")
    public record GuestAddressInput(
            @NotBlank(message = "recipientName is required.") @Size(max = 120)
            String recipientName,

            @NotBlank(message = "phone is required.") @Size(max = 32)
            String phone,

            @NotBlank(message = "line1 is required.") @Size(max = 200)
            String line1,

            @Size(max = 200) String line2,

            @NotBlank(message = "city is required.") @Size(max = 100)
            String city,

            @NotBlank(message = "stateCode is required.") @Size(max = 16)
            String stateCode,

            @NotBlank(message = "postalCode is required.") @Size(max = 12)
            String postalCode,

            @Size(max = 8) String country) {}

    @Schema(description = "Request to calculate and persist an immutable 10-minute checkout quote.")
    public record CreateCheckoutQuoteRequest(
            @NotNull(message = "cartVersion is required.") @Min(value = 1, message = "cartVersion must be >= 1.")
            Long cartVersion,

            UUID addressId,
            @Valid GuestAddressInput guestAddress,

            @NotNull(message = "paymentMethod is required.") PaymentMethod paymentMethod) {}

    @Schema(description = "Configured add-on selection preserved on a quoted line item.")
    public record CheckoutQuoteAddonView(
            UUID addonId, String code, AddonType type, String label, String normalizedValue, Money unitPrice) {}

    @Schema(description = "Itemized GST breakdown for a quoted line item.")
    public record CheckoutQuoteLineTaxView(
            Money cgst, Money sgst, Money utgst, Money igst, Money totalTax, int gstRateBps) {}

    @Schema(description = "Quoted merchandise line item with authoritative pricing and GST.")
    public record CheckoutQuoteLineView(
            String lineId,
            UUID productId,
            String productTitle,
            UUID variantId,
            String sku,
            String optionSignature,
            int quantity,
            List<CheckoutQuoteAddonView> addons,
            Money baseUnitPrice,
            Money addonUnitTotal,
            Money configuredUnitPrice,
            Money lineSubtotal,
            Money lineDiscount,
            Money taxableAmount,
            CheckoutQuoteLineTaxView taxBreakdown,
            Money lineTotal) {}

    @Schema(description = "Validated delivery address snapshot bound to the quote.")
    public record CheckoutQuoteAddressView(
            UUID addressId,
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country) {}

    @Schema(description = "Applied coupon benefit summary inside the checkout quote.")
    public record CheckoutQuoteCouponView(
            UUID couponId,
            String normalizedCode,
            CouponDiscountType discountType,
            Money merchandiseDiscount,
            boolean freeShippingApplied) {}

    @Schema(description = "Aggregate GST summary across merchandise, shipping, and COD fee.")
    public record CheckoutQuoteGstSummaryView(
            Money cgst,
            Money sgst,
            Money utgst,
            Money igst,
            Money totalGst,
            GstRegistrationType gstRegistrationType,
            boolean taxInclusivePricing,
            SupplyType supplyType) {}

    @Schema(description = "Shopper-safe server-authoritative checkout quote valid for 10 minutes.")
    public record CheckoutQuoteResponse(
            UUID quoteId,
            UUID cartId,
            long cartVersion,
            boolean guestCart,
            PaymentMethod paymentMethod,
            String currency,
            String appliedCouponCode,
            CheckoutQuoteCouponView coupon,
            List<CheckoutQuoteLineView> items,
            CheckoutQuoteAddressView deliveryAddress,
            Money merchandiseSubtotal,
            Money merchandiseDiscount,
            Money merchandisePayable,
            Money shippingBeforeDiscount,
            Money shippingDiscount,
            Money shippingPayable,
            Money codFee,
            Money codPayable,
            Money totalTaxableAmount,
            CheckoutQuoteGstSummaryView gstBreakdown,
            Money totalGst,
            Money grandTotalPayable,
            Instant createdAt,
            Instant expiresAt) {}
}
