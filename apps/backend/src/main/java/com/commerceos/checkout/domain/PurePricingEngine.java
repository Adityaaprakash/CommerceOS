package com.commerceos.checkout.domain;

import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.domain.LargestRemainderAllocator.AllocationBasis;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.PlaceOfSupplyOutcome;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.StateTaxComponentType;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.SupplyType;
import com.commerceos.checkout.domain.PricingDomainModels.AncillaryChargeTaxResult;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PricingDomainModels.PricingLineResult;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.PricingDomainModels.PurePricingInput;
import com.commerceos.checkout.domain.PricingDomainModels.PureResolvedLineInput;
import com.commerceos.checkout.domain.PricingDomainModels.ResolvedAddonPrice;
import com.commerceos.checkout.domain.PricingDomainModels.TaxBreakdown;
import com.commerceos.checkout.domain.PricingDomainModels.TaxRuleSnapshot;
import com.commerceos.checkout.domain.PricingDomainModels.TaxTreatment;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure, side-effect-free, deterministic pricing and India GST calculation engine.
 * Consumes solely pre-resolved immutable inputs without repository, network, or clock I/O.
 */
public final class PurePricingEngine {

    public static final int MAX_LINES_PER_CALCULATION = 100;
    public static final int MAX_QUANTITY_PER_LINE = 10_000;

    private PurePricingEngine() {}

    public static PricingResult calculate(PurePricingInput input) {
        Objects.requireNonNull(input, "input must not be null");
        validateHeader(input);

        List<PreparedLine> prepared = prepareLines(input.lines());
        List<AllocationBasis> bases = prepared.stream()
                .map(p -> new AllocationBasis(
                        p.line().lineId(),
                        p.remainingAfterLineDiscountPaise(),
                        p.line().eligibleForOrderDiscount()))
                .toList();
        Map<String, Long> orderDiscountAllocations =
                LargestRemainderAllocator.allocate(bases, input.orderDiscountPaise());

        List<PricingLineResult> lineResults = new ArrayList<>(prepared.size());
        TotalsAccumulator totals = new TotalsAccumulator();
        for (PreparedLine item : prepared) {
            long orderDisc = orderDiscountAllocations.getOrDefault(item.line().lineId(), 0L);
            PricingLineResult lineResult = computeLineResult(input, item, orderDisc);
            lineResults.add(lineResult);
            totals.accumulate(item, lineResult);
        }

        boolean authoritative = input.mode() == PricingCalculationMode.CHECKOUT;

        PricingResult result = new PricingResult(
                input.tenantId(),
                Money.INR,
                input.mode(),
                input.calculatedAt(),
                authoritative,
                input.taxInclusivePricing(),
                input.gstRegistrationType(),
                input.taxSettingsVersion(),
                input.placeOfSupply(),
                List.copyOf(lineResults),
                Money.inr(totals.baseMerchandiseSubtotal),
                Money.inr(totals.addonSubtotal),
                Money.inr(totals.configuredMerchandiseSubtotal),
                Money.inr(totals.totalLineDiscount),
                Money.inr(totals.totalOrderDiscount),
                Money.inr(totals.totalDiscount),
                Money.inr(totals.totalTaxable),
                Money.inr(totals.totalCgst),
                Money.inr(totals.totalSgst),
                Money.inr(totals.totalUtgst),
                Money.inr(totals.totalIgst),
                Money.inr(totals.totalGst),
                Money.inr(totals.finalPayable),
                input.trustedDiscountReference());

        verifyAggregateReconciliation(input, result);
        return result;
    }

    /**
     * Recomputes line discount allocations and India GST taxes against an already-resolved
     * {@link PricingResult} snapshot without issuing additional catalog, tax-rule, or tenant queries.
     */
    public static PricingResult recalculateWithOrderDiscount(
            PricingResult baseline,
            long orderDiscountPaise,
            String trustedDiscountReference,
            Set<String> eligibleLineIds) {
        Objects.requireNonNull(baseline, "baseline must not be null");
        Set<String> eligible = eligibleLineIds == null ? Set.of() : eligibleLineIds;
        List<PureResolvedLineInput> resolvedLines = baseline.lines().stream()
                .map(line -> new PureResolvedLineInput(
                        line.lineId(),
                        line.productId(),
                        line.variantId(),
                        line.sku(),
                        line.productTitle(),
                        line.configurationHash(),
                        line.quantity(),
                        line.baseUnitPrice(),
                        line.addons(),
                        line.taxClass(),
                        line.hsnCode(),
                        line.appliedTaxRule(),
                        line.lineDiscountAmount().amountMinor(),
                        eligible.contains(line.lineId())))
                .toList();
        return calculate(new PurePricingInput(
                baseline.tenantId(),
                baseline.currency(),
                baseline.mode(),
                baseline.calculatedAt(),
                baseline.taxInclusivePricing(),
                baseline.gstRegistrationType(),
                baseline.taxSettingsVersion(),
                baseline.placeOfSupply(),
                resolvedLines,
                orderDiscountPaise,
                trustedDiscountReference));
    }

    /**
     * Reusable GST arithmetic for future Phase 5D shipping and COD fee calculation without duplicating
     * tax rules or rounding logic.
     */
    public static AncillaryChargeTaxResult calculateAncillaryChargeTax(
            Money chargeAmount,
            boolean taxInclusive,
            int gstRateBps,
            PlaceOfSupplyOutcome placeOfSupply,
            GstRegistrationType gstMode) {
        return calculateAncillaryChargeTax(
                chargeAmount,
                taxInclusive,
                gstRateBps,
                placeOfSupply,
                gstMode,
                gstRateBps == 0 ? ProductTaxClass.ZERO_RATED : ProductTaxClass.STANDARD);
    }

    public static AncillaryChargeTaxResult calculateAncillaryChargeTax(
            Money chargeAmount,
            boolean taxInclusive,
            int gstRateBps,
            PlaceOfSupplyOutcome placeOfSupply,
            GstRegistrationType gstMode,
            ProductTaxClass taxClass) {
        Objects.requireNonNull(taxClass, "taxClass must not be null");
        PricingMoneyArithmetic.requireInr(chargeAmount, "/ancillaryCharge");
        Objects.requireNonNull(placeOfSupply, "placeOfSupply must not be null");
        Objects.requireNonNull(gstMode, "gstMode must not be null");
        if (gstRateBps < 0 || gstRateBps > TaxRuleInputPolicy.MAX_RATE_BPS) {
            throw new IllegalArgumentException("gstRateBps out of bounds: " + gstRateBps);
        }
        TaxBreakdown breakdown = computeTaxBreakdown(
                chargeAmount.amountMinor(), gstMode, taxInclusive, gstRateBps, taxClass, placeOfSupply);
        long taxable = resolveTaxableAmount(
                chargeAmount.amountMinor(),
                gstMode,
                taxInclusive,
                breakdown.totalTax().amountMinor());
        long payable = taxInclusive
                ? chargeAmount.amountMinor()
                : PricingMoneyArithmetic.checkedAdd(
                        taxable, breakdown.totalTax().amountMinor(), "/ancillaryPayable");
        return new AncillaryChargeTaxResult(chargeAmount, Money.inr(taxable), breakdown, Money.inr(payable));
    }

    private static void validateHeader(PurePricingInput input) {
        Objects.requireNonNull(input.tenantId(), "tenantId must not be null");
        Objects.requireNonNull(input.mode(), "mode must not be null");
        Objects.requireNonNull(input.calculatedAt(), "calculatedAt must not be null");
        Objects.requireNonNull(input.gstRegistrationType(), "gstRegistrationType must not be null");
        Objects.requireNonNull(input.placeOfSupply(), "placeOfSupply must not be null");
        if (!Money.INR.equals(input.currency())) {
            throw CommerceOsException.validationFailed(
                    "Only INR currency is supported in v1.",
                    List.of(new FieldViolation("/currency", "Only INR is supported.", "UNSUPPORTED_CURRENCY")));
        }
        if (input.lines().isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "At least one pricing line is required.",
                    List.of(new FieldViolation("/lines", "Pricing lines must not be empty.", "EMPTY_LINES")));
        }
        if (input.lines().size() > MAX_LINES_PER_CALCULATION) {
            throw CommerceOsException.validationFailed(
                    "Pricing request exceeds maximum line limit.",
                    List.of(new FieldViolation(
                            "/lines",
                            "At most " + MAX_LINES_PER_CALCULATION + " lines may be priced at once.",
                            "MAX_LINES_EXCEEDED")));
        }
        PricingMoneyArithmetic.requireSafeNonNegative(input.orderDiscountPaise(), "/discount");
    }

    private static List<PreparedLine> prepareLines(List<PureResolvedLineInput> lines) {
        Set<String> seenLineIds = new LinkedHashSet<>();
        List<PreparedLine> prepared = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            PureResolvedLineInput line = lines.get(i);
            String ptr = "/lines/" + i;
            if (line == null || line.lineId() == null || line.lineId().isBlank()) {
                throw CommerceOsException.validationFailed(
                        "Line identifier is required.",
                        List.of(new FieldViolation(ptr + "/lineId", "lineId is required.", "REQUIRED")));
            }
            if (!seenLineIds.add(line.lineId())) {
                throw CommerceOsException.validationFailed(
                        "Duplicate logical lineId '" + line.lineId() + "' is rejected.",
                        List.of(new FieldViolation(ptr + "/lineId", "Duplicate lineId.", "DUPLICATE_LINE_ID")));
            }
            if (line.quantity() < 1 || line.quantity() > MAX_QUANTITY_PER_LINE) {
                throw CommerceOsException.validationFailed(
                        "Line quantity must be between 1 and " + MAX_QUANTITY_PER_LINE + ".",
                        List.of(new FieldViolation(ptr + "/quantity", "Invalid line quantity.", "INVALID_QUANTITY")));
            }
            long baseUnit = PricingMoneyArithmetic.requireInr(line.baseUnitPrice(), ptr + "/baseUnitPrice")
                    .amountMinor();
            long addonUnit = 0L;
            for (ResolvedAddonPrice addon : line.addons()) {
                long price = PricingMoneyArithmetic.requireInr(addon.unitPrice(), ptr + "/addons")
                        .amountMinor();
                addonUnit = PricingMoneyArithmetic.checkedAdd(addonUnit, price, ptr + "/addons");
            }
            long configuredUnit = PricingMoneyArithmetic.checkedAdd(baseUnit, addonUnit, ptr + "/configuredUnitPrice");
            long extended = PricingMoneyArithmetic.checkedMultiply(configuredUnit, line.quantity(), ptr + "/extended");
            long lineDisc =
                    PricingMoneyArithmetic.requireSafeNonNegative(line.lineDiscountPaise(), ptr + "/lineDiscount");
            if (lineDisc > extended) {
                throw CommerceOsException.validationFailed(
                        "Line discount exceeds extended line amount.",
                        List.of(new FieldViolation(
                                ptr + "/lineDiscount",
                                "Line discount exceeds extended amount.",
                                "DISCOUNT_EXCEEDS_ELIGIBLE_AMOUNT")));
            }
            long remaining = PricingMoneyArithmetic.checkedSubtract(extended, lineDisc, ptr + "/remaining");
            prepared.add(new PreparedLine(line, baseUnit, addonUnit, configuredUnit, extended, lineDisc, remaining));
        }
        return prepared;
    }

    private static PricingLineResult computeLineResult(
            PurePricingInput input, PreparedLine item, long allocatedOrderDiscount) {
        PureResolvedLineInput line = item.line();
        long totalLineDiscount =
                PricingMoneyArithmetic.checkedAdd(item.lineDiscountPaise(), allocatedOrderDiscount, "/lineDiscount");
        if (totalLineDiscount > item.extendedPaise()) {
            throw CommerceOsException.validationFailed(
                    "Allocated discounts exceed extended line amount.",
                    List.of(new FieldViolation(
                            "/discount", "Discount exceeds line amount.", "DISCOUNT_EXCEEDS_ELIGIBLE_AMOUNT")));
        }
        long netLineAmount =
                PricingMoneyArithmetic.checkedSubtract(item.extendedPaise(), totalLineDiscount, "/netLineAmount");

        int effectiveBps = resolveEffectiveRateBps(input.gstRegistrationType(), line.matchedRule());
        TaxBreakdown taxBreakdown = computeTaxBreakdown(
                netLineAmount,
                input.gstRegistrationType(),
                input.taxInclusivePricing(),
                effectiveBps,
                line.taxClass(),
                input.placeOfSupply());

        long taxablePaise = resolveTaxableAmount(
                netLineAmount,
                input.gstRegistrationType(),
                input.taxInclusivePricing(),
                taxBreakdown.totalTax().amountMinor());
        long finalPayable = (input.gstRegistrationType() == GstRegistrationType.REGULAR && !input.taxInclusivePricing())
                ? PricingMoneyArithmetic.checkedAdd(
                        taxablePaise, taxBreakdown.totalTax().amountMinor(), "/finalLinePayable")
                : netLineAmount;

        return new PricingLineResult(
                line.lineId(),
                line.productId(),
                line.variantId(),
                line.sku(),
                line.productTitle(),
                line.configurationHash(),
                line.quantity(),
                Money.inr(item.baseUnitPaise()),
                line.addons(),
                Money.inr(item.addonUnitPaise()),
                Money.inr(item.configuredUnitPaise()),
                Money.inr(item.extendedPaise()),
                Money.inr(item.lineDiscountPaise()),
                Money.inr(allocatedOrderDiscount),
                Money.inr(totalLineDiscount),
                Money.inr(taxablePaise),
                line.taxClass(),
                line.hsnCode(),
                input.gstRegistrationType() == GstRegistrationType.REGULAR ? line.matchedRule() : null,
                taxBreakdown,
                Money.inr(finalPayable));
    }

    private static int resolveEffectiveRateBps(GstRegistrationType gstMode, TaxRuleSnapshot matchedRule) {
        if (gstMode != GstRegistrationType.REGULAR) {
            return 0;
        }
        if (matchedRule == null) {
            throw new IllegalStateException("REGULAR GST calculation requires matched tax rule");
        }
        return matchedRule.gstRateBps();
    }

    private static TaxBreakdown computeTaxBreakdown(
            long netLineAmount,
            GstRegistrationType gstMode,
            boolean taxInclusive,
            int gstRateBps,
            ProductTaxClass taxClass,
            PlaceOfSupplyOutcome placeOfSupply) {
        if (gstMode == GstRegistrationType.UNREGISTERED) {
            return zeroTaxBreakdown(
                    SupplyType.NOT_APPLICABLE,
                    StateTaxComponentType.NONE,
                    TaxTreatment.UNREGISTERED_ZERO,
                    taxInclusive,
                    false);
        }
        if (gstMode == GstRegistrationType.COMPOSITION) {
            return zeroTaxBreakdown(
                    placeOfSupply.supplyType(),
                    StateTaxComponentType.NONE,
                    TaxTreatment.COMPOSITION_BILL_OF_SUPPLY,
                    taxInclusive,
                    false);
        }

        TaxTreatment treatment = resolveRegularTreatment(taxClass, gstRateBps);
        long totalTax;
        if (gstRateBps == 0 || netLineAmount == 0L) {
            totalTax = 0L;
        } else if (taxInclusive) {
            long taxable = PricingMoneyArithmetic.extractInclusiveTaxablePaise(netLineAmount, gstRateBps);
            totalTax = PricingMoneyArithmetic.checkedSubtract(netLineAmount, taxable, "/taxAmount");
        } else {
            totalTax = PricingMoneyArithmetic.computeExclusiveTaxPaise(netLineAmount, gstRateBps);
        }

        long cgst = 0L;
        long sgst = 0L;
        long utgst = 0L;
        long igst = 0L;
        if (totalTax > 0L) {
            if (placeOfSupply.supplyType() == SupplyType.INTER_STATE) {
                igst = totalTax;
            } else {
                cgst = PricingMoneyArithmetic.splitIntraStateCgstPaise(totalTax);
                long stateShare = PricingMoneyArithmetic.checkedSubtract(totalTax, cgst, "/stateTax");
                if (placeOfSupply.stateComponentType() == StateTaxComponentType.UTGST) {
                    utgst = stateShare;
                } else {
                    sgst = stateShare;
                }
            }
        }

        return new TaxBreakdown(
                Money.inr(cgst),
                Money.inr(sgst),
                Money.inr(utgst),
                Money.inr(igst),
                Money.inr(totalTax),
                gstRateBps,
                placeOfSupply.supplyType(),
                placeOfSupply.stateComponentType(),
                treatment,
                taxInclusive,
                placeOfSupply.estimated());
    }

    private static TaxBreakdown zeroTaxBreakdown(
            SupplyType supplyType,
            StateTaxComponentType componentType,
            TaxTreatment treatment,
            boolean taxInclusive,
            boolean estimated) {
        return new TaxBreakdown(
                Money.zeroInr(),
                Money.zeroInr(),
                Money.zeroInr(),
                Money.zeroInr(),
                Money.zeroInr(),
                0,
                supplyType,
                componentType,
                treatment,
                taxInclusive,
                estimated);
    }

    private static TaxTreatment resolveRegularTreatment(ProductTaxClass taxClass, int gstRateBps) {
        if (taxClass == ProductTaxClass.EXEMPT) {
            return TaxTreatment.REGULAR_EXEMPT;
        }
        if (taxClass == ProductTaxClass.ZERO_RATED || gstRateBps == 0) {
            return TaxTreatment.REGULAR_ZERO_RATED;
        }
        return TaxTreatment.REGULAR_TAXABLE;
    }

    private static long resolveTaxableAmount(
            long netAmount, GstRegistrationType gstMode, boolean taxInclusive, long totalTax) {
        if (gstMode == GstRegistrationType.REGULAR && taxInclusive) {
            return PricingMoneyArithmetic.checkedSubtract(netAmount, totalTax, "/taxableAmount");
        }
        return netAmount;
    }

    private static void verifyAggregateReconciliation(PurePricingInput input, PricingResult result) {
        if (result.totalOrderDiscount().amountMinor() != input.orderDiscountPaise()) {
            throw new IllegalStateException("Allocated order discount failed reconciliation");
        }
        long expectedTotalDisc = PricingMoneyArithmetic.checkedAdd(
                result.totalLineDiscount().amountMinor(),
                result.totalOrderDiscount().amountMinor(),
                "/totalDiscount");
        if (result.totalDiscount().amountMinor() != expectedTotalDisc) {
            throw new IllegalStateException("Total discount failed reconciliation");
        }
        long expectedComponentsSum = PricingMoneyArithmetic.checkedAdd(
                PricingMoneyArithmetic.checkedAdd(
                        result.totalCgst().amountMinor(), result.totalSgst().amountMinor(), "/tax"),
                PricingMoneyArithmetic.checkedAdd(
                        result.totalUtgst().amountMinor(), result.totalIgst().amountMinor(), "/tax"),
                "/tax");
        if (result.totalGst().amountMinor() != expectedComponentsSum) {
            throw new IllegalStateException("GST component totals failed reconciliation");
        }
        long expectedPayable = PricingMoneyArithmetic.checkedAdd(
                result.totalTaxableAmount().amountMinor(), result.totalGst().amountMinor(), "/finalPayable");
        if (result.finalPayableAmount().amountMinor() != expectedPayable) {
            throw new IllegalStateException("Taxable + GST failed reconciliation against finalPayable");
        }
    }

    private record PreparedLine(
            PureResolvedLineInput line,
            long baseUnitPaise,
            long addonUnitPaise,
            long configuredUnitPaise,
            long extendedPaise,
            long lineDiscountPaise,
            long remainingAfterLineDiscountPaise) {}

    private static final class TotalsAccumulator {
        long baseMerchandiseSubtotal;
        long addonSubtotal;
        long configuredMerchandiseSubtotal;
        long totalLineDiscount;
        long totalOrderDiscount;
        long totalDiscount;
        long totalTaxable;
        long totalCgst;
        long totalSgst;
        long totalUtgst;
        long totalIgst;
        long totalGst;
        long finalPayable;

        void accumulate(PreparedLine item, PricingLineResult line) {
            long qtyBase = PricingMoneyArithmetic.checkedMultiply(
                    item.baseUnitPaise(), item.line().quantity(), "/baseSubtotal");
            long qtyAddon = PricingMoneyArithmetic.checkedMultiply(
                    item.addonUnitPaise(), item.line().quantity(), "/addonSubtotal");
            baseMerchandiseSubtotal =
                    PricingMoneyArithmetic.checkedAdd(baseMerchandiseSubtotal, qtyBase, "/baseSubtotal");
            addonSubtotal = PricingMoneyArithmetic.checkedAdd(addonSubtotal, qtyAddon, "/addonSubtotal");
            configuredMerchandiseSubtotal = PricingMoneyArithmetic.checkedAdd(
                    configuredMerchandiseSubtotal, line.extendedLineAmount().amountMinor(), "/configuredSubtotal");
            totalLineDiscount = PricingMoneyArithmetic.checkedAdd(
                    totalLineDiscount, line.lineDiscountAmount().amountMinor(), "/totalLineDiscount");
            totalOrderDiscount = PricingMoneyArithmetic.checkedAdd(
                    totalOrderDiscount, line.allocatedOrderDiscountAmount().amountMinor(), "/totalOrderDiscount");
            totalDiscount = PricingMoneyArithmetic.checkedAdd(
                    totalDiscount, line.totalDiscountAmount().amountMinor(), "/totalDiscount");
            totalTaxable = PricingMoneyArithmetic.checkedAdd(
                    totalTaxable, line.taxableAmount().amountMinor(), "/totalTaxable");
            totalCgst = PricingMoneyArithmetic.checkedAdd(
                    totalCgst, line.taxBreakdown().cgst().amountMinor(), "/totalCgst");
            totalSgst = PricingMoneyArithmetic.checkedAdd(
                    totalSgst, line.taxBreakdown().sgst().amountMinor(), "/totalSgst");
            totalUtgst = PricingMoneyArithmetic.checkedAdd(
                    totalUtgst, line.taxBreakdown().utgst().amountMinor(), "/totalUtgst");
            totalIgst = PricingMoneyArithmetic.checkedAdd(
                    totalIgst, line.taxBreakdown().igst().amountMinor(), "/totalIgst");
            totalGst = PricingMoneyArithmetic.checkedAdd(
                    totalGst, line.taxBreakdown().totalTax().amountMinor(), "/totalGst");
            finalPayable = PricingMoneyArithmetic.checkedAdd(
                    finalPayable, line.finalLinePayable().amountMinor(), "/finalPayable");
        }
    }
}
