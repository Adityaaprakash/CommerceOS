package com.commerceos.checkout.domain;

import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteAddonSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteAddressSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteCouponConditionsSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteCouponSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteIdentity;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLifecycleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLineSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteOriginSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePaymentSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePromotionRuleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteShippingSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxBreakdown;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxContextSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTaxRuleSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteTotalsSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteWeightSlabSnapshot;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Deterministic, versioned, length-prefixed UTF-8 canonical serializer for {@link CheckoutQuoteSnapshot}.
 *
 * <p>Contract (v1):
 * <ul>
 *   <li>Fixed domain header {@code commerceos.checkout.quote.canonical.v1}.</li>
 *   <li>Fixed field order across all snapshot sections.</li>
 *   <li>Explicit null sentinel ({@code N;}) distinct from present values ({@code V:...}).</li>
 *   <li>Length-prefixed UTF-8 string encoding ({@code S:<byteLen>:<utf8Bytes>;}) preserving
 *       exact personalization strings (including {@code "00"} and {@code "07"}).</li>
 *   <li>Exact integer paise and integer gram encodings; explicit second+nanosecond instants.</li>
 *   <li>Deterministic sorting for non-semantic collections (lines by {@code lineId}, add-ons by
 *       {@code (addonId, code, type, normalizedValue)}, slabs by {@code minimumExclusiveGrams},
 *       line ID sets lexicographically, and promotion rules by {@code (ruleType, productId, collectionId)}).</li>
 * </ul>
 */
public final class CheckoutQuoteCanonicalizer {

    private static final String CANONICAL_DOMAIN_HEADER = "commerceos.checkout.quote.canonical.v1";

    private CheckoutQuoteCanonicalizer() {}

    public static byte[] canonicalize(CheckoutQuoteSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        if (snapshot.snapshotFormatVersion() != CheckoutQuoteSnapshot.CURRENT_SNAPSHOT_FORMAT_VERSION) {
            throw new IllegalArgumentException(
                    "Unsupported snapshotFormatVersion: " + snapshot.snapshotFormatVersion());
        }
        if (snapshot.integrityFormatVersion() != CheckoutQuoteSnapshot.CURRENT_INTEGRITY_FORMAT_VERSION) {
            throw new IllegalArgumentException(
                    "Unsupported integrityFormatVersion: " + snapshot.integrityFormatVersion());
        }

        CanonicalBuffer buf = new CanonicalBuffer();
        buf.raw(CANONICAL_DOMAIN_HEADER);
        buf.intVal("snapshotFormatVersion", snapshot.snapshotFormatVersion());
        buf.intVal("integrityFormatVersion", snapshot.integrityFormatVersion());
        buf.str("keyId", snapshot.keyId());

        appendIdentity(buf, snapshot.identity());
        appendLines(buf, snapshot.lines());
        appendAddress(buf, snapshot.deliveryAddress());
        appendOrigin(buf, snapshot.stockOrigin());
        appendShipping(buf, snapshot.shipping());
        appendCoupon(buf, snapshot.coupon());
        appendPayment(buf, snapshot.payment());
        appendTaxContext(buf, snapshot.taxContext());
        appendTotals(buf, snapshot.totals());
        appendLifecycle(buf, snapshot.lifecycle());
        return buf.toBytes();
    }

    private static void appendIdentity(CanonicalBuffer buf, QuoteIdentity id) {
        buf.uuid("id.quoteId", id.quoteId());
        buf.uuid("id.tenantId", id.tenantId());
        buf.uuid("id.cartId", id.cartId());
        buf.longVal("id.cartVersion", id.cartVersion());
        buf.str("id.ownershipType", id.ownershipType().name());
        buf.uuid("id.customerId", id.customerId());
        buf.str("id.guestCartTokenHash", id.guestCartTokenHash());
    }

    private static void appendLines(CanonicalBuffer buf, List<QuoteLineSnapshot> lines) {
        List<QuoteLineSnapshot> sorted = lines.stream()
                .sorted(Comparator.comparing(QuoteLineSnapshot::lineId)
                        .thenComparing(QuoteLineSnapshot::variantId)
                        .thenComparing(QuoteLineSnapshot::configurationHash))
                .toList();
        buf.intVal("lines.count", sorted.size());
        for (QuoteLineSnapshot line : sorted) {
            buf.str("line.id", line.lineId());
            buf.uuid("line.productId", line.productId());
            buf.str("line.productSlug", line.productSlug());
            buf.uuid("line.variantId", line.variantId());
            buf.str("line.sku", line.sku());
            buf.str("line.productTitle", line.productTitle());
            buf.str("line.optionSignature", line.optionSignature());
            buf.str("line.configurationHash", line.configurationHash());
            buf.intVal("line.quantity", line.quantity());
            buf.longVal("line.baseUnitPricePaise", line.baseUnitPricePaise());
            appendAddons(buf, line.addons());
            buf.longVal("line.addonUnitTotalPaise", line.addonUnitTotalPaise());
            buf.longVal("line.configuredUnitPricePaise", line.configuredUnitPricePaise());
            buf.longVal("line.extendedLineAmountPaise", line.extendedLineAmountPaise());
            buf.longVal("line.lineDiscountPaise", line.lineDiscountPaise());
            buf.longVal("line.allocatedOrderDiscountPaise", line.allocatedOrderDiscountPaise());
            buf.longVal("line.totalDiscountPaise", line.totalDiscountPaise());
            buf.longVal("line.taxableAmountPaise", line.taxableAmountPaise());
            buf.str("line.taxClass", line.taxClass().name());
            buf.str("line.hsnCode", line.hsnCode());
            appendTaxRule(buf, "line.taxRule", line.appliedTaxRule());
            appendTaxBreakdown(buf, "line.tax", line.taxBreakdown());
            buf.longVal("line.finalLinePayablePaise", line.finalLinePayablePaise());
            buf.boolVal("line.codAllowed", line.codAllowed());
        }
    }

    private static void appendAddons(CanonicalBuffer buf, List<QuoteAddonSnapshot> addons) {
        List<QuoteAddonSnapshot> sorted = addons.stream()
                .sorted(Comparator.comparing(
                                (QuoteAddonSnapshot a) -> a.addonId().toString())
                        .thenComparing(QuoteAddonSnapshot::code)
                        .thenComparing(a -> a.type().name())
                        .thenComparing(QuoteAddonSnapshot::normalizedValue))
                .toList();
        buf.intVal("addons.count", sorted.size());
        for (QuoteAddonSnapshot addon : sorted) {
            buf.uuid("addon.id", addon.addonId());
            buf.str("addon.code", addon.code());
            buf.str("addon.type", addon.type().name());
            buf.str("addon.label", addon.label());
            buf.str("addon.value", addon.normalizedValue());
            buf.longVal("addon.unitPricePaise", addon.unitPricePaise());
            buf.uuid("addon.componentVariantId", addon.componentVariantId());
            buf.str("addon.componentSku", addon.componentSku());
        }
    }

    private static void appendAddress(CanonicalBuffer buf, QuoteAddressSnapshot addr) {
        buf.uuid("addr.addressId", addr.addressId());
        buf.uuid("addr.customerId", addr.customerId());
        buf.nullableLong("addr.addressVersion", addr.addressVersion());
        buf.str("addr.recipientName", addr.recipientName());
        buf.str("addr.phone", addr.phone());
        buf.str("addr.line1", addr.line1());
        buf.str("addr.line2", addr.line2());
        buf.str("addr.city", addr.city());
        buf.str("addr.stateCode", addr.stateCode());
        buf.str("addr.postalCode", addr.postalCode());
        buf.str("addr.country", addr.country());
    }

    private static void appendOrigin(CanonicalBuffer buf, QuoteOriginSnapshot origin) {
        buf.uuid("origin.locationId", origin.locationId());
        buf.str("origin.code", origin.code());
        buf.str("origin.name", origin.name());
        buf.str("origin.addressLine1", origin.addressLine1());
        buf.str("origin.addressLine2", origin.addressLine2());
        buf.str("origin.city", origin.city());
        buf.str("origin.stateCode", origin.stateCode());
        buf.str("origin.postalCode", origin.postalCode());
        buf.str("origin.countryCode", origin.countryCode());
        buf.longVal("origin.version", origin.version());
    }

    private static void appendShipping(CanonicalBuffer buf, QuoteShippingSnapshot s) {
        buf.uuid("ship.zoneId", s.shippingZoneId());
        buf.longVal("ship.zoneVersion", s.shippingZoneVersion());
        buf.str("ship.method", s.method().name());
        buf.longVal("ship.flatChargePaise", s.flatChargePaise());
        List<QuoteWeightSlabSnapshot> slabs = s.slabs().stream()
                .sorted(Comparator.comparingInt(QuoteWeightSlabSnapshot::minimumExclusiveGrams))
                .toList();
        buf.intVal("ship.slabs.count", slabs.size());
        for (QuoteWeightSlabSnapshot slab : slabs) {
            buf.intVal("ship.slab.min", slab.minimumExclusiveGrams());
            buf.intVal("ship.slab.max", slab.maximumInclusiveGrams());
            buf.longVal("ship.slab.charge", slab.chargePaise());
        }
        buf.nullableLong("ship.threshold", s.freeShippingThresholdPaise());
        buf.boolVal("ship.thresholdReached", s.thresholdReached());
        buf.intVal("ship.weightGrams", s.shipmentWeightGrams());
        if (s.selectedSlab() == null) {
            buf.nullTag("ship.selectedSlab");
        } else {
            buf.presentTag("ship.selectedSlab");
            buf.intVal("ship.sel.min", s.selectedSlab().minimumExclusiveGrams());
            buf.intVal("ship.sel.max", s.selectedSlab().maximumInclusiveGrams());
            buf.longVal("ship.sel.charge", s.selectedSlab().chargePaise());
        }
        buf.longVal("ship.beforeDiscount", s.shippingBeforeDiscountPaise());
        buf.longVal("ship.discount", s.shippingDiscountPaise());
        buf.longVal("ship.net", s.netShippingPaise());
        buf.longVal("ship.taxable", s.shippingTaxablePaise());
        appendTaxBreakdown(buf, "ship.tax", s.shippingTaxBreakdown());
        buf.longVal("ship.payable", s.shippingPayablePaise());
        buf.uuid("ship.configuredTaxRuleId", s.configuredShippingTaxRuleId());
        appendTaxRule(buf, "ship.taxRule", s.appliedShippingTaxRule());
    }

    private static void appendCoupon(CanonicalBuffer buf, QuoteCouponSnapshot c) {
        if (c == null) {
            buf.nullTag("coupon");
            return;
        }
        buf.presentTag("coupon");
        buf.uuid("coupon.id", c.couponId());
        buf.str("coupon.code", c.normalizedCode());
        buf.longVal("coupon.version", c.couponVersion());
        buf.str("coupon.type", c.discountType().name());
        buf.longVal("coupon.eligibleBasis", c.eligibleBasisPaise());
        buf.longVal("coupon.merchandiseDiscount", c.merchandiseDiscountPaise());
        buf.boolVal("coupon.freeShipping", c.freeShippingBenefit());
        appendStringList(buf, "coupon.eligibleLines", c.eligibleLineIds());
        appendStringList(buf, "coupon.excludedLines", c.excludedLineIds());
        QuoteCouponConditionsSnapshot cond = c.eligibilityConditions();
        buf.nullableLong("coupon.cond.amount", cond.discountAmountPaise());
        buf.nullableInt("coupon.cond.rateBps", cond.discountRateBps());
        buf.nullableLong("coupon.cond.maxDiscount", cond.maxDiscountPaise());
        buf.nullableLong("coupon.cond.minSubtotal", cond.minSubtotalPaise());
        buf.instant("coupon.cond.validFrom", cond.validFrom());
        buf.instant("coupon.cond.validUntil", cond.validUntil());
        buf.nullableInt("coupon.cond.usageCap", cond.usageCap());
        buf.nullableInt("coupon.cond.perCustomerCap", cond.perCustomerCap());
        buf.boolVal("coupon.cond.appliesToAll", cond.appliesToAll());
        buf.boolVal("coupon.cond.verifiedReq", cond.verifiedCustomerRequired());
        List<QuotePromotionRuleSnapshot> rules = cond.promotionRules().stream()
                .sorted(Comparator.comparing(
                                (QuotePromotionRuleSnapshot r) -> r.ruleType().name())
                        .thenComparing(
                                r -> r.productId() == null ? "" : r.productId().toString())
                        .thenComparing(r ->
                                r.collectionId() == null ? "" : r.collectionId().toString()))
                .toList();
        buf.intVal("coupon.cond.rules.count", rules.size());
        for (QuotePromotionRuleSnapshot rule : rules) {
            buf.str("coupon.rule.type", rule.ruleType().name());
            buf.uuid("coupon.rule.productId", rule.productId());
            buf.uuid("coupon.rule.collectionId", rule.collectionId());
        }
    }

    private static void appendPayment(CanonicalBuffer buf, QuotePaymentSnapshot p) {
        buf.str("pay.method", p.paymentMethod().name());
        buf.boolVal("pay.storeCodEnabled", p.storeCodEnabled());
        buf.boolVal("pay.zoneCodEnabled", p.zoneCodEnabled());
        buf.boolVal("pay.codEligible", p.codEligible());
        buf.longVal("pay.configuredCodFee", p.configuredCodFeePaise());
        buf.nullableLong("pay.codMin", p.codMinimumPaise());
        buf.nullableLong("pay.codMax", p.codMaximumPaise());
        buf.boolVal("pay.allowCustomItems", p.allowCustomItems());
        buf.longVal("pay.codFee", p.codFeePaise());
        buf.longVal("pay.codTaxable", p.codTaxablePaise());
        appendTaxBreakdown(buf, "pay.codTax", p.codTaxBreakdown());
        buf.longVal("pay.codPayable", p.codPayablePaise());
        buf.uuid("pay.configuredCodTaxRuleId", p.configuredCodTaxRuleId());
        appendTaxRule(buf, "pay.codTaxRule", p.appliedCodTaxRule());
    }

    private static void appendTaxContext(CanonicalBuffer buf, QuoteTaxContextSnapshot ctx) {
        buf.str("taxCtx.currency", ctx.currency());
        buf.str("taxCtx.gstReg", ctx.gstRegistrationType().name());
        buf.boolVal("taxCtx.inclusive", ctx.taxInclusivePricing());
        buf.longVal("taxCtx.policyVersion", ctx.taxPolicyVersion());
        buf.str("taxCtx.originState", ctx.originStateCode());
        buf.str("taxCtx.destState", ctx.destinationStateCode());
        buf.str("taxCtx.supplyType", ctx.supplyType().name());
        buf.str("taxCtx.stateCompType", ctx.stateComponentType().name());
        buf.boolVal("taxCtx.estimated", ctx.taxEstimated());
    }

    private static void appendTotals(CanonicalBuffer buf, QuoteTotalsSnapshot t) {
        buf.longVal("tot.baseMerch", t.baseMerchandiseSubtotalPaise());
        buf.longVal("tot.addons", t.addonSubtotalPaise());
        buf.longVal("tot.cfgMerch", t.configuredMerchandiseSubtotalPaise());
        buf.longVal("tot.lineDisc", t.totalLineDiscountPaise());
        buf.longVal("tot.orderDisc", t.totalOrderDiscountPaise());
        buf.longVal("tot.merchDisc", t.totalMerchandiseDiscountPaise());
        buf.longVal("tot.merchTaxable", t.totalMerchandiseTaxablePaise());
        buf.longVal("tot.merchPayable", t.merchandisePayablePaise());
        buf.longVal("tot.ancTaxable", t.ancillaryTaxablePaise());
        buf.longVal("tot.aggTaxable", t.aggregateTaxablePaise());
        buf.longVal("tot.cgst", t.cgstPaise());
        buf.longVal("tot.sgst", t.sgstPaise());
        buf.longVal("tot.utgst", t.utgstPaise());
        buf.longVal("tot.igst", t.igstPaise());
        buf.longVal("tot.totalGst", t.totalGstPaise());
        buf.longVal("tot.shipPayable", t.shippingPayablePaise());
        buf.longVal("tot.codPayable", t.codPayablePaise());
        buf.longVal("tot.grandTotal", t.grandTotalPaise());
    }

    private static void appendLifecycle(CanonicalBuffer buf, QuoteLifecycleSnapshot lc) {
        buf.instant("life.createdAt", lc.createdAt());
        buf.instant("life.expiresAt", lc.expiresAt());
    }

    private static void appendTaxRule(CanonicalBuffer buf, String prefix, QuoteTaxRuleSnapshot r) {
        if (r == null) {
            buf.nullTag(prefix);
            return;
        }
        buf.presentTag(prefix);
        buf.uuid(prefix + ".id", r.ruleId());
        buf.longVal(prefix + ".version", r.version());
        buf.str(prefix + ".taxClass", r.taxClass().name());
        buf.str(prefix + ".hsn", r.ruleHsnCode());
        buf.intVal(prefix + ".rateBps", r.gstRateBps());
        buf.instant(prefix + ".effectiveFrom", r.effectiveFrom());
        buf.instant(prefix + ".effectiveTo", r.effectiveTo());
    }

    private static void appendTaxBreakdown(CanonicalBuffer buf, String prefix, QuoteTaxBreakdown tb) {
        buf.longVal(prefix + ".cgst", tb.cgstPaise());
        buf.longVal(prefix + ".sgst", tb.sgstPaise());
        buf.longVal(prefix + ".utgst", tb.utgstPaise());
        buf.longVal(prefix + ".igst", tb.igstPaise());
        buf.longVal(prefix + ".total", tb.totalTaxPaise());
        buf.intVal(prefix + ".rateBps", tb.gstRateBps());
        buf.str(prefix + ".supplyType", tb.supplyType().name());
        buf.str(prefix + ".stateComp", tb.stateComponentType().name());
        buf.str(prefix + ".treatment", tb.taxTreatment().name());
        buf.boolVal(prefix + ".inclusive", tb.taxInclusive());
        buf.boolVal(prefix + ".estimated", tb.taxEstimated());
    }

    private static void appendStringList(CanonicalBuffer buf, String label, List<String> values) {
        List<String> sorted = values.stream().sorted().toList();
        buf.intVal(label + ".count", sorted.size());
        for (String v : sorted) {
            buf.str(label + ".item", v);
        }
    }

    private static final class CanonicalBuffer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(2048);

        void raw(String literal) {
            byte[] bytes = literal.getBytes(StandardCharsets.UTF_8);
            out.writeBytes(bytes);
            out.write('\n');
        }

        void nullTag(String field) {
            raw(field + "=N;");
        }

        void presentTag(String field) {
            raw(field + "=P;");
        }

        void str(String field, String value) {
            if (value == null) {
                nullTag(field);
                return;
            }
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            byte[] header = (field + "=S:" + utf8.length + ":").getBytes(StandardCharsets.UTF_8);
            out.writeBytes(header);
            out.writeBytes(utf8);
            out.write(';');
            out.write('\n');
        }

        void uuid(String field, UUID value) {
            if (value == null) {
                nullTag(field);
                return;
            }
            raw(field + "=U:" + value + ";");
        }

        void intVal(String field, int value) {
            raw(field + "=I:" + value + ";");
        }

        void nullableInt(String field, Integer value) {
            if (value == null) {
                nullTag(field);
                return;
            }
            intVal(field, value);
        }

        void longVal(String field, long value) {
            raw(field + "=L:" + value + ";");
        }

        void nullableLong(String field, Long value) {
            if (value == null) {
                nullTag(field);
                return;
            }
            longVal(field, value);
        }

        void boolVal(String field, boolean value) {
            raw(field + "=B:" + (value ? "1" : "0") + ";");
        }

        void instant(String field, Instant value) {
            if (value == null) {
                nullTag(field);
                return;
            }
            raw(field + "=T:" + value.getEpochSecond() + "." + value.getNano() + ";");
        }

        byte[] toBytes() {
            return out.toByteArray();
        }
    }
}
