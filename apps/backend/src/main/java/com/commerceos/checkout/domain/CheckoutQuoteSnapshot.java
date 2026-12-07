package com.commerceos.checkout.domain;

import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.StateTaxComponentType;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.SupplyType;
import com.commerceos.checkout.domain.PricingDomainModels.TaxTreatment;
import com.commerceos.checkout.domain.ShippingRatePolicy.Method;
import com.commerceos.shared.money.Money;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Complete, immutable, versioned checkout quote snapshot capturing all material pricing, tax,
 * shipping, coupon, COD, delivery, stock-origin, ownership, and lifecycle state.
 */
public record CheckoutQuoteSnapshot(
        int snapshotFormatVersion,
        int integrityFormatVersion,
        String keyId,
        QuoteIdentity identity,
        List<QuoteLineSnapshot> lines,
        QuoteAddressSnapshot deliveryAddress,
        QuoteOriginSnapshot stockOrigin,
        QuoteShippingSnapshot shipping,
        QuoteCouponSnapshot coupon,
        QuotePaymentSnapshot payment,
        QuoteTaxContextSnapshot taxContext,
        QuoteTotalsSnapshot totals,
        QuoteLifecycleSnapshot lifecycle) {

    public static final int CURRENT_SNAPSHOT_FORMAT_VERSION = 1;
    public static final int CURRENT_INTEGRITY_FORMAT_VERSION = 1;
    public static final Duration QUOTE_LIFETIME = Duration.ofMinutes(10);
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");

    public CheckoutQuoteSnapshot {
        if (snapshotFormatVersion != CURRENT_SNAPSHOT_FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported quote snapshotFormatVersion: " + snapshotFormatVersion);
        }
        if (integrityFormatVersion != CURRENT_INTEGRITY_FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported quote integrityFormatVersion: " + integrityFormatVersion);
        }
        if (keyId == null || keyId.isBlank()) {
            throw new IllegalArgumentException("keyId must not be blank");
        }
        Objects.requireNonNull(identity, "identity must not be null");
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("Quote snapshot requires at least one line");
        }
        lines = List.copyOf(lines);
        Objects.requireNonNull(deliveryAddress, "deliveryAddress must not be null");
        Objects.requireNonNull(stockOrigin, "stockOrigin must not be null");
        Objects.requireNonNull(shipping, "shipping must not be null");
        Objects.requireNonNull(payment, "payment must not be null");
        Objects.requireNonNull(taxContext, "taxContext must not be null");
        Objects.requireNonNull(totals, "totals must not be null");
        Objects.requireNonNull(lifecycle, "lifecycle must not be null");
        validateInvariants(identity, deliveryAddress, shipping, coupon, payment, taxContext, totals, lifecycle);
    }

    private static void validateInvariants(
            QuoteIdentity identity,
            QuoteAddressSnapshot address,
            QuoteShippingSnapshot shipping,
            QuoteCouponSnapshot coupon,
            QuotePaymentSnapshot payment,
            QuoteTaxContextSnapshot taxContext,
            QuoteTotalsSnapshot totals,
            QuoteLifecycleSnapshot lifecycle) {
        if (!Money.INR.equals(taxContext.currency())) {
            throw new IllegalArgumentException("Unsupported quote currency: " + taxContext.currency());
        }
        validateOwnershipAndLifecycle(identity, address, shipping, coupon, payment, totals, lifecycle);
        validateTotalsReconciliation(totals);
    }

    private static void validateOwnershipAndLifecycle(
            QuoteIdentity identity,
            QuoteAddressSnapshot address,
            QuoteShippingSnapshot shipping,
            QuoteCouponSnapshot coupon,
            QuotePaymentSnapshot payment,
            QuoteTotalsSnapshot totals,
            QuoteLifecycleSnapshot lifecycle) {
        if (identity.ownershipType() == OwnershipType.GUEST && address.addressId() != null) {
            throw new IllegalArgumentException("Guest quote cannot bind a saved addressId");
        }
        if (identity.ownershipType() == OwnershipType.ACCOUNT
                && (address.customerId() == null || !address.customerId().equals(identity.customerId()))) {
            throw new IllegalArgumentException("Account quote address customerId mismatch");
        }
        if (!lifecycle.expiresAt().equals(lifecycle.createdAt().plus(QUOTE_LIFETIME))) {
            throw new IllegalArgumentException("Quote expiresAt must be exactly 10 minutes after createdAt");
        }
        if (shipping.shippingPayablePaise() != totals.shippingPayablePaise()
                || payment.codPayablePaise() != totals.codPayablePaise()) {
            throw new IllegalArgumentException("Ancillary payable mismatch in quote totals");
        }
        if (coupon != null
                && coupon.freeShippingBenefit() != (coupon.discountType() == CouponDiscountType.FREE_SHIPPING)) {
            throw new IllegalArgumentException("Coupon freeShippingBenefit mismatch");
        }
    }

    private static void validateTotalsReconciliation(QuoteTotalsSnapshot totals) {
        long gstSum = PricingMoneyArithmetic.checkedAdd(
                PricingMoneyArithmetic.checkedAdd(totals.cgstPaise(), totals.sgstPaise(), "/totals/gst"),
                PricingMoneyArithmetic.checkedAdd(totals.utgstPaise(), totals.igstPaise(), "/totals/gst"),
                "/totals/gst");
        if (gstSum != totals.totalGstPaise()) {
            throw new IllegalArgumentException("GST components do not reconcile with totalGstPaise");
        }
        if (PricingMoneyArithmetic.checkedAdd(totals.aggregateTaxablePaise(), totals.totalGstPaise(), "/totals/grand")
                != totals.grandTotalPaise()) {
            throw new IllegalArgumentException("Aggregate taxable plus GST does not reconcile with grandTotalPaise");
        }
        long payableSum = PricingMoneyArithmetic.checkedAdd(
                totals.merchandisePayablePaise(),
                PricingMoneyArithmetic.checkedAdd(
                        totals.shippingPayablePaise(), totals.codPayablePaise(), "/totals/payable"),
                "/totals/payable");
        if (payableSum != totals.grandTotalPaise()) {
            throw new IllegalArgumentException("Component payables do not reconcile with grandTotalPaise");
        }
    }

    public enum OwnershipType {
        GUEST,
        ACCOUNT
    }

    public enum QuotePaymentMethod {
        PREPAID,
        COD
    }

    public record QuoteIdentity(
            UUID quoteId,
            UUID tenantId,
            UUID cartId,
            long cartVersion,
            OwnershipType ownershipType,
            UUID customerId,
            String guestCartTokenHash) {

        public QuoteIdentity {
            Objects.requireNonNull(quoteId, "quoteId must not be null");
            Objects.requireNonNull(tenantId, "tenantId must not be null");
            Objects.requireNonNull(cartId, "cartId must not be null");
            if (cartVersion < 1L) {
                throw new IllegalArgumentException("cartVersion must be >= 1");
            }
            Objects.requireNonNull(ownershipType, "ownershipType must not be null");
            if (ownershipType == OwnershipType.GUEST) {
                if (customerId != null
                        || guestCartTokenHash == null
                        || !HEX64.matcher(guestCartTokenHash).matches()) {
                    throw new IllegalArgumentException(
                            "Guest quote identity requires guestCartTokenHash and null customerId");
                }
            } else if (customerId == null || guestCartTokenHash != null) {
                throw new IllegalArgumentException(
                        "Account quote identity requires customerId and null guestCartTokenHash");
            }
        }
    }

    public record QuoteAddonSnapshot(
            UUID addonId,
            String code,
            AddonType type,
            String label,
            String normalizedValue,
            long unitPricePaise,
            UUID componentVariantId,
            String componentSku) {

        public QuoteAddonSnapshot {
            Objects.requireNonNull(addonId, "addonId must not be null");
            Objects.requireNonNull(code, "code must not be null");
            Objects.requireNonNull(type, "type must not be null");
            Objects.requireNonNull(label, "label must not be null");
            Objects.requireNonNull(normalizedValue, "normalizedValue must not be null");
            PricingMoneyArithmetic.requireSafeNonNegative(unitPricePaise, "/addons/unitPricePaise");
        }
    }

    public record QuoteTaxRuleSnapshot(
            UUID ruleId,
            long version,
            ProductTaxClass taxClass,
            String ruleHsnCode,
            int gstRateBps,
            Instant effectiveFrom,
            Instant effectiveTo) {

        public QuoteTaxRuleSnapshot {
            Objects.requireNonNull(ruleId, "ruleId must not be null");
            if (version < 1L) {
                throw new IllegalArgumentException("Tax rule version must be >= 1");
            }
            Objects.requireNonNull(taxClass, "taxClass must not be null");
            if (gstRateBps < 0 || gstRateBps > TaxRuleInputPolicy.MAX_RATE_BPS) {
                throw new IllegalArgumentException("gstRateBps out of bounds");
            }
            Objects.requireNonNull(effectiveFrom, "effectiveFrom must not be null");
        }
    }

    public record QuoteTaxBreakdown(
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long totalTaxPaise,
            int gstRateBps,
            SupplyType supplyType,
            StateTaxComponentType stateComponentType,
            TaxTreatment taxTreatment,
            boolean taxInclusive,
            boolean taxEstimated) {

        public QuoteTaxBreakdown {
            PricingMoneyArithmetic.requireSafeNonNegative(cgstPaise, "/tax/cgst");
            PricingMoneyArithmetic.requireSafeNonNegative(sgstPaise, "/tax/sgst");
            PricingMoneyArithmetic.requireSafeNonNegative(utgstPaise, "/tax/utgst");
            PricingMoneyArithmetic.requireSafeNonNegative(igstPaise, "/tax/igst");
            PricingMoneyArithmetic.requireSafeNonNegative(totalTaxPaise, "/tax/total");
            if (gstRateBps < 0 || gstRateBps > TaxRuleInputPolicy.MAX_RATE_BPS) {
                throw new IllegalArgumentException("gstRateBps out of bounds");
            }
            Objects.requireNonNull(supplyType, "supplyType must not be null");
            Objects.requireNonNull(stateComponentType, "stateComponentType must not be null");
            Objects.requireNonNull(taxTreatment, "taxTreatment must not be null");
            long sum = cgstPaise + sgstPaise + utgstPaise + igstPaise;
            if (sum != totalTaxPaise) {
                throw new IllegalArgumentException("Tax breakdown components do not sum to totalTaxPaise");
            }
        }
    }

    public record QuoteLineSnapshot(
            String lineId,
            UUID productId,
            String productSlug,
            UUID variantId,
            String sku,
            String productTitle,
            String optionSignature,
            String configurationHash,
            int quantity,
            long baseUnitPricePaise,
            List<QuoteAddonSnapshot> addons,
            long addonUnitTotalPaise,
            long configuredUnitPricePaise,
            long extendedLineAmountPaise,
            long lineDiscountPaise,
            long allocatedOrderDiscountPaise,
            long totalDiscountPaise,
            long taxableAmountPaise,
            ProductTaxClass taxClass,
            String hsnCode,
            QuoteTaxRuleSnapshot appliedTaxRule,
            QuoteTaxBreakdown taxBreakdown,
            long finalLinePayablePaise,
            boolean codAllowed) {

        public QuoteLineSnapshot {
            if (lineId == null || lineId.isBlank()) {
                throw new IllegalArgumentException("lineId must not be blank");
            }
            Objects.requireNonNull(productId, "productId must not be null");
            Objects.requireNonNull(variantId, "variantId must not be null");
            Objects.requireNonNull(sku, "sku must not be null");
            Objects.requireNonNull(productTitle, "productTitle must not be null");
            Objects.requireNonNull(configurationHash, "configurationHash must not be null");
            if (quantity < 1) {
                throw new IllegalArgumentException("quantity must be >= 1");
            }
            PricingMoneyArithmetic.requireSafeNonNegative(baseUnitPricePaise, "/line/baseUnitPrice");
            addons = addons == null ? List.of() : List.copyOf(addons);
            PricingMoneyArithmetic.requireSafeNonNegative(addonUnitTotalPaise, "/line/addonUnitTotal");
            PricingMoneyArithmetic.requireSafeNonNegative(configuredUnitPricePaise, "/line/configuredUnitPrice");
            PricingMoneyArithmetic.requireSafeNonNegative(extendedLineAmountPaise, "/line/extendedAmount");
            PricingMoneyArithmetic.requireSafeNonNegative(lineDiscountPaise, "/line/lineDiscount");
            PricingMoneyArithmetic.requireSafeNonNegative(allocatedOrderDiscountPaise, "/line/orderDiscount");
            PricingMoneyArithmetic.requireSafeNonNegative(totalDiscountPaise, "/line/totalDiscount");
            PricingMoneyArithmetic.requireSafeNonNegative(taxableAmountPaise, "/line/taxableAmount");
            Objects.requireNonNull(taxClass, "taxClass must not be null");
            Objects.requireNonNull(taxBreakdown, "taxBreakdown must not be null");
            PricingMoneyArithmetic.requireSafeNonNegative(finalLinePayablePaise, "/line/finalPayable");
        }
    }

    public record QuoteAddressSnapshot(
            UUID addressId,
            UUID customerId,
            Long addressVersion,
            String recipientName,
            String phone,
            String line1,
            String line2,
            String city,
            String stateCode,
            String postalCode,
            String country) {

        public QuoteAddressSnapshot {
            Objects.requireNonNull(recipientName, "recipientName must not be null");
            Objects.requireNonNull(phone, "phone must not be null");
            Objects.requireNonNull(line1, "line1 must not be null");
            Objects.requireNonNull(city, "city must not be null");
            Objects.requireNonNull(stateCode, "stateCode must not be null");
            Objects.requireNonNull(postalCode, "postalCode must not be null");
            Objects.requireNonNull(country, "country must not be null");
        }
    }

    public record QuoteOriginSnapshot(
            UUID locationId,
            String code,
            String name,
            String addressLine1,
            String addressLine2,
            String city,
            String stateCode,
            String postalCode,
            String countryCode,
            long version) {

        public QuoteOriginSnapshot {
            Objects.requireNonNull(locationId, "locationId must not be null");
            Objects.requireNonNull(code, "code must not be null");
            Objects.requireNonNull(name, "name must not be null");
            Objects.requireNonNull(addressLine1, "addressLine1 must not be null");
            Objects.requireNonNull(city, "city must not be null");
            Objects.requireNonNull(stateCode, "stateCode must not be null");
            Objects.requireNonNull(postalCode, "postalCode must not be null");
            Objects.requireNonNull(countryCode, "countryCode must not be null");
            if (version < 1L) {
                throw new IllegalArgumentException("Origin version must be >= 1");
            }
        }
    }

    public record QuoteWeightSlabSnapshot(int minimumExclusiveGrams, int maximumInclusiveGrams, long chargePaise) {
        public QuoteWeightSlabSnapshot {
            if (minimumExclusiveGrams < 0 || maximumInclusiveGrams <= minimumExclusiveGrams) {
                throw new IllegalArgumentException("Invalid shipping weight slab bounds");
            }
            PricingMoneyArithmetic.requireSafeNonNegative(chargePaise, "/shipping/slab/chargePaise");
        }
    }

    public record QuoteShippingSnapshot(
            UUID shippingZoneId,
            long shippingZoneVersion,
            Method method,
            long flatChargePaise,
            List<QuoteWeightSlabSnapshot> slabs,
            Long freeShippingThresholdPaise,
            boolean thresholdReached,
            int shipmentWeightGrams,
            QuoteWeightSlabSnapshot selectedSlab,
            long shippingBeforeDiscountPaise,
            long shippingDiscountPaise,
            long netShippingPaise,
            long shippingTaxablePaise,
            QuoteTaxBreakdown shippingTaxBreakdown,
            long shippingPayablePaise,
            UUID configuredShippingTaxRuleId,
            QuoteTaxRuleSnapshot appliedShippingTaxRule) {

        public QuoteShippingSnapshot {
            Objects.requireNonNull(shippingZoneId, "shippingZoneId must not be null");
            if (shippingZoneVersion < 1L) {
                throw new IllegalArgumentException("shippingZoneVersion must be >= 1");
            }
            Objects.requireNonNull(method, "method must not be null");
            PricingMoneyArithmetic.requireSafeNonNegative(flatChargePaise, "/shipping/flatCharge");
            slabs = slabs == null ? List.of() : List.copyOf(slabs);
            if (freeShippingThresholdPaise != null) {
                PricingMoneyArithmetic.requireSafeNonNegative(
                        freeShippingThresholdPaise, "/shipping/freeShippingThreshold");
            }
            if (shipmentWeightGrams <= 0) {
                throw new IllegalArgumentException("shipmentWeightGrams must be positive");
            }
            PricingMoneyArithmetic.requireSafeNonNegative(shippingBeforeDiscountPaise, "/shipping/beforeDiscount");
            PricingMoneyArithmetic.requireSafeNonNegative(shippingDiscountPaise, "/shipping/discount");
            PricingMoneyArithmetic.requireSafeNonNegative(netShippingPaise, "/shipping/net");
            PricingMoneyArithmetic.requireSafeNonNegative(shippingTaxablePaise, "/shipping/taxable");
            Objects.requireNonNull(shippingTaxBreakdown, "shippingTaxBreakdown must not be null");
            PricingMoneyArithmetic.requireSafeNonNegative(shippingPayablePaise, "/shipping/payable");
        }
    }

    public record QuotePromotionRuleSnapshot(PromotionRuleType ruleType, UUID productId, UUID collectionId) {
        public QuotePromotionRuleSnapshot {
            Objects.requireNonNull(ruleType, "ruleType must not be null");
        }
    }

    public record QuoteCouponConditionsSnapshot(
            Long discountAmountPaise,
            Integer discountRateBps,
            Long maxDiscountPaise,
            Long minSubtotalPaise,
            Instant validFrom,
            Instant validUntil,
            Integer usageCap,
            Integer perCustomerCap,
            boolean appliesToAll,
            boolean verifiedCustomerRequired,
            List<QuotePromotionRuleSnapshot> promotionRules) {

        public QuoteCouponConditionsSnapshot {
            if (discountAmountPaise != null) {
                PricingMoneyArithmetic.requireSafeNonNegative(discountAmountPaise, "/coupon/discountAmount");
            }
            if (maxDiscountPaise != null) {
                PricingMoneyArithmetic.requireSafeNonNegative(maxDiscountPaise, "/coupon/maxDiscount");
            }
            if (minSubtotalPaise != null) {
                PricingMoneyArithmetic.requireSafeNonNegative(minSubtotalPaise, "/coupon/minSubtotal");
            }
            promotionRules = promotionRules == null ? List.of() : List.copyOf(promotionRules);
        }
    }

    public record QuoteCouponSnapshot(
            UUID couponId,
            String normalizedCode,
            long couponVersion,
            CouponDiscountType discountType,
            long eligibleBasisPaise,
            long merchandiseDiscountPaise,
            boolean freeShippingBenefit,
            List<String> eligibleLineIds,
            List<String> excludedLineIds,
            QuoteCouponConditionsSnapshot eligibilityConditions) {

        public QuoteCouponSnapshot {
            Objects.requireNonNull(couponId, "couponId must not be null");
            Objects.requireNonNull(normalizedCode, "normalizedCode must not be null");
            if (couponVersion < 1L) {
                throw new IllegalArgumentException("couponVersion must be >= 1");
            }
            Objects.requireNonNull(discountType, "discountType must not be null");
            PricingMoneyArithmetic.requireSafeNonNegative(eligibleBasisPaise, "/coupon/eligibleBasis");
            PricingMoneyArithmetic.requireSafeNonNegative(merchandiseDiscountPaise, "/coupon/merchandiseDiscount");
            eligibleLineIds = eligibleLineIds == null ? List.of() : List.copyOf(eligibleLineIds);
            excludedLineIds = excludedLineIds == null ? List.of() : List.copyOf(excludedLineIds);
            Objects.requireNonNull(eligibilityConditions, "eligibilityConditions must not be null");
        }
    }

    public record QuotePaymentSnapshot(
            QuotePaymentMethod paymentMethod,
            boolean storeCodEnabled,
            boolean zoneCodEnabled,
            boolean codEligible,
            long configuredCodFeePaise,
            Long codMinimumPaise,
            Long codMaximumPaise,
            boolean allowCustomItems,
            long codFeePaise,
            long codTaxablePaise,
            QuoteTaxBreakdown codTaxBreakdown,
            long codPayablePaise,
            UUID configuredCodTaxRuleId,
            QuoteTaxRuleSnapshot appliedCodTaxRule) {

        public QuotePaymentSnapshot {
            Objects.requireNonNull(paymentMethod, "paymentMethod must not be null");
            PricingMoneyArithmetic.requireSafeNonNegative(configuredCodFeePaise, "/payment/configuredCodFee");
            if (codMinimumPaise != null) {
                PricingMoneyArithmetic.requireSafeNonNegative(codMinimumPaise, "/payment/codMinimum");
            }
            if (codMaximumPaise != null) {
                PricingMoneyArithmetic.requireSafeNonNegative(codMaximumPaise, "/payment/codMaximum");
            }
            PricingMoneyArithmetic.requireSafeNonNegative(codFeePaise, "/payment/codFee");
            if (paymentMethod == QuotePaymentMethod.PREPAID && codFeePaise != 0L) {
                throw new IllegalArgumentException("Prepaid quote must have zero codFeePaise");
            }
            PricingMoneyArithmetic.requireSafeNonNegative(codTaxablePaise, "/payment/codTaxable");
            Objects.requireNonNull(codTaxBreakdown, "codTaxBreakdown must not be null");
            PricingMoneyArithmetic.requireSafeNonNegative(codPayablePaise, "/payment/codPayable");
        }
    }

    public record QuoteTaxContextSnapshot(
            String currency,
            GstRegistrationType gstRegistrationType,
            boolean taxInclusivePricing,
            long taxPolicyVersion,
            String originStateCode,
            String destinationStateCode,
            SupplyType supplyType,
            StateTaxComponentType stateComponentType,
            boolean taxEstimated) {

        public QuoteTaxContextSnapshot {
            Objects.requireNonNull(currency, "currency must not be null");
            Objects.requireNonNull(gstRegistrationType, "gstRegistrationType must not be null");
            if (taxPolicyVersion < 1L) {
                throw new IllegalArgumentException("taxPolicyVersion must be >= 1");
            }
            Objects.requireNonNull(originStateCode, "originStateCode must not be null");
            Objects.requireNonNull(destinationStateCode, "destinationStateCode must not be null");
            Objects.requireNonNull(supplyType, "supplyType must not be null");
            Objects.requireNonNull(stateComponentType, "stateComponentType must not be null");
        }
    }

    public record QuoteTotalsSnapshot(
            long baseMerchandiseSubtotalPaise,
            long addonSubtotalPaise,
            long configuredMerchandiseSubtotalPaise,
            long totalLineDiscountPaise,
            long totalOrderDiscountPaise,
            long totalMerchandiseDiscountPaise,
            long totalMerchandiseTaxablePaise,
            long merchandisePayablePaise,
            long ancillaryTaxablePaise,
            long aggregateTaxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long totalGstPaise,
            long shippingPayablePaise,
            long codPayablePaise,
            long grandTotalPaise) {

        public QuoteTotalsSnapshot {
            PricingMoneyArithmetic.requireSafeNonNegative(baseMerchandiseSubtotalPaise, "/totals/baseMerchandise");
            PricingMoneyArithmetic.requireSafeNonNegative(addonSubtotalPaise, "/totals/addonSubtotal");
            PricingMoneyArithmetic.requireSafeNonNegative(
                    configuredMerchandiseSubtotalPaise, "/totals/configuredMerchandise");
            PricingMoneyArithmetic.requireSafeNonNegative(totalLineDiscountPaise, "/totals/lineDiscount");
            PricingMoneyArithmetic.requireSafeNonNegative(totalOrderDiscountPaise, "/totals/orderDiscount");
            PricingMoneyArithmetic.requireSafeNonNegative(totalMerchandiseDiscountPaise, "/totals/merchandiseDiscount");
            PricingMoneyArithmetic.requireSafeNonNegative(totalMerchandiseTaxablePaise, "/totals/merchandiseTaxable");
            PricingMoneyArithmetic.requireSafeNonNegative(merchandisePayablePaise, "/totals/merchandisePayable");
            PricingMoneyArithmetic.requireSafeNonNegative(ancillaryTaxablePaise, "/totals/ancillaryTaxable");
            PricingMoneyArithmetic.requireSafeNonNegative(aggregateTaxablePaise, "/totals/aggregateTaxable");
            PricingMoneyArithmetic.requireSafeNonNegative(cgstPaise, "/totals/cgst");
            PricingMoneyArithmetic.requireSafeNonNegative(sgstPaise, "/totals/sgst");
            PricingMoneyArithmetic.requireSafeNonNegative(utgstPaise, "/totals/utgst");
            PricingMoneyArithmetic.requireSafeNonNegative(igstPaise, "/totals/igst");
            PricingMoneyArithmetic.requireSafeNonNegative(totalGstPaise, "/totals/totalGst");
            PricingMoneyArithmetic.requireSafeNonNegative(shippingPayablePaise, "/totals/shippingPayable");
            PricingMoneyArithmetic.requireSafeNonNegative(codPayablePaise, "/totals/codPayable");
            PricingMoneyArithmetic.requireSafeNonNegative(grandTotalPaise, "/totals/grandTotal");
        }
    }

    public record QuoteLifecycleSnapshot(Instant createdAt, Instant expiresAt) {
        public QuoteLifecycleSnapshot {
            Objects.requireNonNull(createdAt, "createdAt must not be null");
            Objects.requireNonNull(expiresAt, "expiresAt must not be null");
            if (!expiresAt.isAfter(createdAt)) {
                throw new IllegalArgumentException("expiresAt must be after createdAt");
            }
        }
    }
}
