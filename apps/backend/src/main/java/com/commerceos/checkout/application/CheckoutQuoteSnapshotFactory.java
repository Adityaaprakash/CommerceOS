package com.commerceos.checkout.application;

import com.commerceos.checkout.application.CheckoutShippingCalculationService.LineCatalogDetail;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.PaymentMethod;
import com.commerceos.checkout.application.CheckoutShippingCalculationService.ShippingCalculation;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.OwnershipType;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteAddonSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteAddressSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteCouponConditionsSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteCouponSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteIdentity;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLifecycleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLineSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteOriginSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePaymentMethod;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePaymentSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePromotionRuleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteShippingSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxBreakdown;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxContextSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxRuleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTotalsSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteWeightSlabSnapshot;
import com.commerceos.checkout.domain.PricingDomainModels.PricingLineResult;
import com.commerceos.checkout.domain.PricingDomainModels.TaxBreakdown;
import com.commerceos.checkout.domain.PricingDomainModels.TaxRuleSnapshot;
import com.commerceos.checkout.domain.PricingMoneyArithmetic;
import com.commerceos.checkout.domain.ShippingRatePolicy.WeightSlab;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Converts a completed {@link ShippingCalculation} into an immutable {@link CheckoutQuoteSnapshot}
 * without re-running pricing or tax rules.
 */
final class CheckoutQuoteSnapshotFactory {

    private CheckoutQuoteSnapshotFactory() {}

    static CheckoutQuoteSnapshot fromCalculation(
            UUID quoteId,
            String keyId,
            ShippingCalculation calc,
            String resolvedGuestTokenHash,
            Instant createdAt,
            Instant expiresAt) {
        Objects.requireNonNull(quoteId, "quoteId must not be null");
        Objects.requireNonNull(calc, "calc must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");

        var ctx = calc.context();
        var cart = ctx.cart();
        String guestHash = cart.guestCart()
                ? (cart.guestTokenHash() != null ? cart.guestTokenHash() : resolvedGuestTokenHash)
                : null;

        QuoteIdentity identity = new QuoteIdentity(
                quoteId,
                cart.tenantId(),
                cart.cartId(),
                cart.cartVersion(),
                cart.guestCart() ? OwnershipType.GUEST : OwnershipType.ACCOUNT,
                cart.customerId(),
                guestHash);

        List<QuoteLineSnapshot> lines = calc.merchandise().lines().stream()
                .map(line -> toLine(line, calc.lineCatalogDetails().get(line.lineId())))
                .toList();

        var dest = ctx.destination();
        QuoteAddressSnapshot address = new QuoteAddressSnapshot(
                dest.addressId(),
                dest.customerId(),
                dest.addressVersion(),
                dest.recipientName(),
                dest.phone(),
                dest.line1(),
                dest.line2(),
                dest.city(),
                dest.stateCode(),
                dest.postalCode(),
                dest.country());

        var orig = ctx.origin();
        QuoteOriginSnapshot origin = new QuoteOriginSnapshot(
                orig.id(),
                orig.code(),
                orig.name(),
                orig.addressLine1(),
                orig.addressLine2(),
                orig.city(),
                orig.stateCode(),
                orig.postalCode(),
                orig.countryCode(),
                orig.version());

        QuoteShippingSnapshot shipping = toShipping(calc);
        QuoteCouponSnapshot coupon = toCoupon(calc);
        QuotePaymentSnapshot payment = toPayment(calc);

        var merch = calc.merchandise();
        var pos = merch.placeOfSupply();
        String originGstState = pos.originGstStateCode() != null ? pos.originGstStateCode() : orig.stateCode();
        String destGstState = pos.destinationGstStateCode() != null ? pos.destinationGstStateCode() : dest.stateCode();
        QuoteTaxContextSnapshot taxContext = new QuoteTaxContextSnapshot(
                merch.currency(),
                merch.gstRegistrationType(),
                merch.taxInclusivePricing(),
                merch.taxSettingsVersion(),
                originGstState,
                destGstState,
                pos.supplyType(),
                pos.stateComponentType(),
                pos.estimated());

        long ancillaryTaxable = PricingMoneyArithmetic.checkedAdd(
                calc.shippingTax().calculation().taxableAmount().amountMinor(),
                calc.codTax().calculation().taxableAmount().amountMinor(),
                "/quote/ancillaryTaxable");
        QuoteTotalsSnapshot totals = new QuoteTotalsSnapshot(
                merch.baseMerchandiseSubtotal().amountMinor(),
                merch.addonSubtotal().amountMinor(),
                merch.configuredMerchandiseSubtotal().amountMinor(),
                merch.totalLineDiscount().amountMinor(),
                merch.totalOrderDiscount().amountMinor(),
                merch.totalDiscount().amountMinor(),
                merch.totalTaxableAmount().amountMinor(),
                merch.finalPayableAmount().amountMinor(),
                ancillaryTaxable,
                calc.totals().taxablePaise(),
                calc.totals().cgstPaise(),
                calc.totals().sgstPaise(),
                calc.totals().utgstPaise(),
                calc.totals().igstPaise(),
                calc.totals().totalGstPaise(),
                calc.shippingTax().calculation().finalPayable().amountMinor(),
                calc.codTax().calculation().finalPayable().amountMinor(),
                calc.totals().payablePaise());

        return new CheckoutQuoteSnapshot(
                CheckoutQuoteSnapshot.CURRENT_SNAPSHOT_FORMAT_VERSION,
                CheckoutQuoteSnapshot.CURRENT_INTEGRITY_FORMAT_VERSION,
                keyId,
                identity,
                lines,
                address,
                origin,
                shipping,
                coupon,
                payment,
                taxContext,
                totals,
                new QuoteLifecycleSnapshot(createdAt, expiresAt));
    }

    private static QuoteLineSnapshot toLine(PricingLineResult line, LineCatalogDetail meta) {
        List<QuoteAddonSnapshot> addons = line.addons().stream()
                .map(a -> new QuoteAddonSnapshot(
                        a.addonId(),
                        a.code(),
                        a.type(),
                        a.label(),
                        a.normalizedValue(),
                        a.unitPrice().amountMinor(),
                        a.componentVariantId(),
                        a.componentSku()))
                .toList();
        return new QuoteLineSnapshot(
                line.lineId(),
                line.productId(),
                meta != null ? meta.productSlug() : null,
                line.variantId(),
                line.sku(),
                line.productTitle(),
                meta != null ? meta.optionSignature() : null,
                line.configurationHash(),
                line.quantity(),
                line.baseUnitPrice().amountMinor(),
                addons,
                line.addonUnitTotal().amountMinor(),
                line.configuredUnitPrice().amountMinor(),
                line.extendedLineAmount().amountMinor(),
                line.lineDiscountAmount().amountMinor(),
                line.allocatedOrderDiscountAmount().amountMinor(),
                line.totalDiscountAmount().amountMinor(),
                line.taxableAmount().amountMinor(),
                line.taxClass(),
                line.hsnCode(),
                toTaxRule(line.appliedTaxRule()),
                toTaxBreakdown(line.taxBreakdown()),
                line.finalLinePayable().amountMinor(),
                meta != null && meta.codAllowed());
    }

    private static QuoteShippingSnapshot toShipping(ShippingCalculation calc) {
        var ctx = calc.context();
        var rules = ctx.shippingRules();
        List<QuoteWeightSlabSnapshot> slabs =
                rules.slabs().stream().map(CheckoutQuoteSnapshotFactory::toSlab).toList();
        var shipCalc = calc.shippingTax().calculation();
        return new QuoteShippingSnapshot(
                ctx.shippingZoneId(),
                ctx.shippingZoneVersion(),
                rules.method(),
                rules.flatChargePaise(),
                slabs,
                rules.freeShippingThresholdPaise(),
                calc.thresholdReached(),
                calc.weightGrams(),
                toSlab(calc.selectedSlab()),
                calc.shippingBeforeDiscountPaise(),
                calc.shippingDiscountPaise(),
                calc.shippingAfterDiscountPaise(),
                shipCalc.taxableAmount().amountMinor(),
                toTaxBreakdown(shipCalc.taxBreakdown()),
                shipCalc.finalPayable().amountMinor(),
                rules.shippingTaxRuleId(),
                toTaxRule(calc.shippingTax().rule()));
    }

    private static QuoteCouponSnapshot toCoupon(ShippingCalculation calc) {
        var c = calc.coupon();
        if (c == null) {
            return null;
        }
        var cond = c.conditions();
        List<QuotePromotionRuleSnapshot> promoRules = cond == null
                ? List.of()
                : cond.rules().stream()
                        .map(r -> new QuotePromotionRuleSnapshot(r.ruleType(), r.productId(), r.collectionId()))
                        .toList();
        QuoteCouponConditionsSnapshot condSnapshot = cond == null
                ? new QuoteCouponConditionsSnapshot(
                        null, null, null, null, null, null, null, null, true, false, promoRules)
                : new QuoteCouponConditionsSnapshot(
                        cond.discountAmountPaise(),
                        cond.discountRateBps(),
                        cond.maxDiscountPaise(),
                        cond.minSubtotalPaise(),
                        cond.validFrom(),
                        cond.validUntil(),
                        cond.usageCap(),
                        cond.perCustomerCap(),
                        cond.appliesToAll(),
                        cond.verifiedCustomerRequired(),
                        promoRules);
        return new QuoteCouponSnapshot(
                c.couponId(),
                c.normalizedCode(),
                c.couponVersion(),
                c.discountType(),
                c.eligibleBasis().amountMinor(),
                c.discountAmount().amountMinor(),
                c.discountType() == com.commerceos.checkout.domain.CouponDiscountType.FREE_SHIPPING,
                c.eligibleLineIds(),
                c.excludedLineIds(),
                condSnapshot);
    }

    private static QuotePaymentSnapshot toPayment(ShippingCalculation calc) {
        var rules = calc.context().shippingRules();
        var codCalc = calc.codTax().calculation();
        return new QuotePaymentSnapshot(
                calc.paymentMethod() == PaymentMethod.COD ? QuotePaymentMethod.COD : QuotePaymentMethod.PREPAID,
                calc.storeCodEnabled(),
                rules.codEnabled(),
                calc.codEligible(),
                rules.codFeePaise(),
                rules.codMinimumPaise(),
                rules.codMaximumPaise(),
                rules.allowCustomItems(),
                calc.codFeePaise(),
                codCalc.taxableAmount().amountMinor(),
                toTaxBreakdown(codCalc.taxBreakdown()),
                codCalc.finalPayable().amountMinor(),
                rules.codTaxRuleId(),
                toTaxRule(calc.codTax().rule()));
    }

    private static QuoteWeightSlabSnapshot toSlab(WeightSlab slab) {
        if (slab == null) {
            return null;
        }
        return new QuoteWeightSlabSnapshot(
                slab.minimumExclusiveGrams(), slab.maximumInclusiveGrams(), slab.chargePaise());
    }

    private static QuoteTaxRuleSnapshot toTaxRule(TaxRuleSnapshot rule) {
        if (rule == null) {
            return null;
        }
        return new QuoteTaxRuleSnapshot(
                rule.ruleId(),
                rule.version(),
                rule.taxClass(),
                rule.ruleHsnCode(),
                rule.gstRateBps(),
                rule.effectiveFrom(),
                rule.effectiveTo());
    }

    private static QuoteTaxBreakdown toTaxBreakdown(TaxBreakdown tb) {
        return new QuoteTaxBreakdown(
                tb.cgst().amountMinor(),
                tb.sgst().amountMinor(),
                tb.utgst().amountMinor(),
                tb.igst().amountMinor(),
                tb.totalTax().amountMinor(),
                tb.gstRateBps(),
                tb.supplyType(),
                tb.stateComponentType(),
                tb.taxTreatment(),
                tb.taxInclusive(),
                tb.taxEstimated());
    }
}
