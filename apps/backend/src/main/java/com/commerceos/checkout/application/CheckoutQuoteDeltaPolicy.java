package com.commerceos.checkout.application;

import com.commerceos.checkout.domain.CheckoutQuoteSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuoteLineSnapshot;
import com.commerceos.checkout.domain.CheckoutQuoteSnapshot.QuotePaymentMethod;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Pure policy detecting any material drift between a shopper's quoted snapshot and a fresh
 * server-authoritative calculation inside the checkout placement transaction, failing closed
 * with actionable {@code 409 QUOTE_CHANGED} deltas rather than silently altering charges.
 */
final class CheckoutQuoteDeltaPolicy {

    private CheckoutQuoteDeltaPolicy() {}

    static void assertUnchanged(CheckoutQuoteSnapshot quoted, CheckoutQuoteSnapshot fresh) {
        Objects.requireNonNull(quoted, "quoted must not be null");
        Objects.requireNonNull(fresh, "fresh must not be null");

        List<FieldViolation> violations = new ArrayList<>();
        compareTotals(quoted, fresh, violations);
        comparePayment(quoted, fresh, violations);
        compareOriginAndShipping(quoted, fresh, violations);
        compareCoupon(quoted, fresh, violations);
        compareLines(quoted.lines(), fresh.lines(), violations);

        if (!violations.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.QUOTE_CHANGED,
                    "Checkout pricing or availability changed since your quote was created. Refresh your quote to review updated totals.",
                    violations);
        }
    }

    private static void compareTotals(
            CheckoutQuoteSnapshot quoted, CheckoutQuoteSnapshot fresh, List<FieldViolation> violations) {
        var qt = quoted.totals();
        var ft = fresh.totals();
        addAmountDelta(
                violations,
                "/grandTotalPaise",
                "PRICE_CHANGED",
                "Grand total",
                qt.grandTotalPaise(),
                ft.grandTotalPaise());
        addAmountDelta(
                violations,
                "/merchandiseTaxablePaise",
                "PRICE_CHANGED",
                "Merchandise taxable amount",
                qt.totalMerchandiseTaxablePaise(),
                ft.totalMerchandiseTaxablePaise());
        addAmountDelta(
                violations,
                "/merchandiseDiscountPaise",
                "COUPON_CHANGED",
                "Discount",
                qt.totalMerchandiseDiscountPaise(),
                ft.totalMerchandiseDiscountPaise());
        addAmountDelta(
                violations,
                "/shippingPayablePaise",
                "SHIPPING_CHANGED",
                "Shipping charge",
                qt.shippingPayablePaise(),
                ft.shippingPayablePaise());
        addAmountDelta(
                violations, "/totalGstPaise", "TAX_CHANGED", "Total GST", qt.totalGstPaise(), ft.totalGstPaise());
        addAmountDelta(
                violations,
                "/codPayablePaise",
                "PAYMENT_CHANGED",
                "COD payable",
                qt.codPayablePaise(),
                ft.codPayablePaise());
    }

    private static void comparePayment(
            CheckoutQuoteSnapshot quoted, CheckoutQuoteSnapshot fresh, List<FieldViolation> violations) {
        var qp = quoted.payment();
        var fp = fresh.payment();
        if (qp.paymentMethod() != fp.paymentMethod()) {
            violations.add(new FieldViolation(
                    "/paymentMethod", "Payment method changed since quote creation.", "PAYMENT_METHOD_CHANGED"));
        }
        addAmountDelta(violations, "/codFeePaise", "PAYMENT_CHANGED", "COD fee", qp.codFeePaise(), fp.codFeePaise());
        if (qp.paymentMethod() == QuotePaymentMethod.COD && !fp.codEligible()) {
            violations.add(new FieldViolation(
                    "/paymentMethod", "Cash on Delivery is no longer eligible for this checkout.", "COD_NOT_ELIGIBLE"));
        }
        if (!Objects.equals(qp.configuredCodTaxRuleId(), fp.configuredCodTaxRuleId())) {
            violations.add(
                    new FieldViolation("/codTaxRule", "COD tax rule changed since quote creation.", "TAX_CHANGED"));
        }
    }

    private static void compareOriginAndShipping(
            CheckoutQuoteSnapshot quoted, CheckoutQuoteSnapshot fresh, List<FieldViolation> violations) {
        if (!quoted.stockOrigin().locationId().equals(fresh.stockOrigin().locationId())
                || quoted.stockOrigin().version() != fresh.stockOrigin().version()) {
            violations.add(
                    new FieldViolation("/origin", "Dispatch origin changed since quote creation.", "ORIGIN_CHANGED"));
        }
        if (!quoted.shipping().shippingZoneId().equals(fresh.shipping().shippingZoneId())
                || quoted.shipping().shippingZoneVersion() != fresh.shipping().shippingZoneVersion()) {
            violations.add(new FieldViolation(
                    "/shippingZone", "Shipping zone rules changed since quote creation.", "SHIPPING_CHANGED"));
        }
        if (quoted.taxContext().taxPolicyVersion() != fresh.taxContext().taxPolicyVersion()
                || quoted.taxContext().supplyType() != fresh.taxContext().supplyType()) {
            violations.add(new FieldViolation(
                    "/taxContext", "GST tax configuration changed since quote creation.", "TAX_CHANGED"));
        }
    }

    private static void compareCoupon(
            CheckoutQuoteSnapshot quoted, CheckoutQuoteSnapshot fresh, List<FieldViolation> violations) {
        var qc = quoted.coupon();
        var fc = fresh.coupon();
        if (qc == null && fc == null) {
            return;
        }
        if (qc == null
                || fc == null
                || !qc.couponId().equals(fc.couponId())
                || qc.couponVersion() != fc.couponVersion()
                || qc.merchandiseDiscountPaise() != fc.merchandiseDiscountPaise()
                || qc.freeShippingBenefit() != fc.freeShippingBenefit()) {
            violations.add(new FieldViolation(
                    "/coupon", "Coupon discount or eligibility changed since quote creation.", "COUPON_CHANGED"));
        }
    }

    private static void compareLines(
            List<QuoteLineSnapshot> quotedLines, List<QuoteLineSnapshot> freshLines, List<FieldViolation> violations) {
        if (quotedLines.size() != freshLines.size()) {
            violations.add(
                    new FieldViolation("/lines", "Cart item count changed since quote creation.", "LINE_CHANGED"));
            return;
        }
        Map<String, QuoteLineSnapshot> freshById =
                freshLines.stream().collect(Collectors.toMap(QuoteLineSnapshot::lineId, Function.identity()));
        for (int i = 0; i < quotedLines.size(); i++) {
            QuoteLineSnapshot ql = quotedLines.get(i);
            QuoteLineSnapshot fl = freshById.get(ql.lineId());
            if (fl == null
                    || !ql.variantId().equals(fl.variantId())
                    || ql.quantity() != fl.quantity()
                    || !ql.configurationHash().equals(fl.configurationHash())) {
                violations.add(new FieldViolation(
                        "/lines/" + i, "Line item configuration changed since quote creation.", "LINE_CHANGED"));
                continue;
            }
            addAmountDelta(
                    violations,
                    "/lines/" + i + "/baseUnitPricePaise",
                    "PRICE_CHANGED",
                    "Unit price",
                    ql.baseUnitPricePaise(),
                    fl.baseUnitPricePaise());
            addAmountDelta(
                    violations,
                    "/lines/" + i + "/addonUnitTotalPaise",
                    "PRICE_CHANGED",
                    "Add-on price",
                    ql.addonUnitTotalPaise(),
                    fl.addonUnitTotalPaise());
            addAmountDelta(
                    violations,
                    "/lines/" + i + "/finalLinePayablePaise",
                    "PRICE_CHANGED",
                    "Line total",
                    ql.finalLinePayablePaise(),
                    fl.finalLinePayablePaise());
        }
    }

    private static void addAmountDelta(
            List<FieldViolation> violations,
            String pointer,
            String code,
            String label,
            long previousPaise,
            long currentPaise) {
        if (previousPaise != currentPaise) {
            violations.add(new FieldViolation(
                    pointer, label + " changed from " + previousPaise + " paise to " + currentPaise + " paise.", code));
        }
    }
}
