package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.domain.LargestRemainderAllocator;
import com.commerceos.checkout.domain.LargestRemainderAllocator.AllocationBasis;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.PlaceOfSupplyOutcome;
import com.commerceos.checkout.domain.PricingDomainModels.AncillaryChargeTaxResult;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PricingDomainModels.PricingLineResult;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.PricingDomainModels.PurePricingInput;
import com.commerceos.checkout.domain.PricingDomainModels.PureResolvedLineInput;
import com.commerceos.checkout.domain.PricingDomainModels.ResolvedAddonPrice;
import com.commerceos.checkout.domain.PricingDomainModels.TaxRuleSnapshot;
import com.commerceos.checkout.domain.PricingDomainModels.TaxTreatment;
import com.commerceos.checkout.domain.PricingMoneyArithmetic;
import com.commerceos.checkout.domain.PurePricingEngine;
import com.commerceos.checkout.domain.TaxRule;
import com.commerceos.checkout.domain.TaxRuleMatcher;
import com.commerceos.checkout.domain.TaxRuleStatus;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.tenancy.application.GstinValidator;
import com.commerceos.tenancy.application.IndiaStateCode;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import com.commerceos.tenancy.application.TenantModels.TenantTaxSettings;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic unit, golden-vector (Vectors A-V), and seeded property-invariant tests for the
 * Phase 5A pricing and India GST engine.
 */
class PricingAndGstDomainUnitTests {

    private static final Instant T0 = Instant.parse("2026-12-03T10:00:00Z");
    private static final UUID TENANT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Test
    void gstinValidatorAndIndiaStateRegistryValidateFormatChecksumAndUtgstJurisdictions() {
        String validKaGstin = validGstin("29ABCDE1234F1Z");
        List<FieldViolation> okViolations = new ArrayList<>();
        String normalized =
                GstinValidator.normalizeAndValidate(" " + validKaGstin.toLowerCase() + " ", "/gstin", okViolations);
        assertThat(okViolations).isEmpty();
        assertThat(normalized).isEqualTo(validKaGstin);
        assertThat(GstinValidator.maskGstin(normalized)).startsWith("29**********");

        // Bad check digit rejected.
        String badChecksum = validKaGstin.substring(0, 14) + (validKaGstin.charAt(14) == '0' ? '1' : '0');
        List<FieldViolation> badViolations = new ArrayList<>();
        GstinValidator.normalizeAndValidate(badChecksum, "/gstin", badViolations);
        assertThat(badViolations).extracting(FieldViolation::code).containsExactly("INVALID_GSTIN_CHECKSUM");

        // State 97 (Other Territory) rejected for GSTIN.
        List<FieldViolation> otViolations = new ArrayList<>();
        GstinValidator.normalizeAndValidate(validGstin("97ABCDE1234F1Z"), "/gstin", otViolations);
        assertThat(otViolations).extracting(FieldViolation::code).containsExactly("INVALID_GSTIN_STATE");

        // State code normalization and UTGST vs SGST mapping.
        assertThat(IndiaStateCode.resolve("KA")).contains(IndiaStateCode.KARNATAKA);
        assertThat(IndiaStateCode.resolve("29")).contains(IndiaStateCode.KARNATAKA);
        assertThat(IndiaStateCode.resolve("OR")).contains(IndiaStateCode.ODISHA);
        assertThat(IndiaStateCode.resolve("DD")).contains(IndiaStateCode.DADRA_NAGAR_HAVELI_DAMAN_DIU);
        assertThat(IndiaStateCode.CHANDIGARH.isUtgstJurisdiction()).isTrue();
        assertThat(IndiaStateCode.LADAKH.isUtgstJurisdiction()).isTrue();
        assertThat(IndiaStateCode.DELHI.isUtgstJurisdiction()).isFalse();
        assertThat(IndiaStateCode.PUDUCHERRY.isUtgstJurisdiction()).isFalse();
        assertThat(IndiaStateCode.JAMMU_AND_KASHMIR.isUtgstJurisdiction()).isFalse();
    }

    @Test
    void goldenVectorsAtoFTaxExclusiveInclusiveUnregisteredCompositionAndUtgst() {
        // Vector A: Tax-Exclusive Intra-State (100000 @ 18% -> CGST 9000, SGST 9000, payable 118000)
        PricingResult vectorA = PurePricingEngine.calculate(singleLineInput(
                100_000L, 1, 1800, false, GstRegistrationType.REGULAR, intraStateSgst("29", "KA"), 0L, 0L));
        assertThat(vectorA.totalTaxableAmount()).isEqualTo(Money.inr(100_000L));
        assertThat(vectorA.totalCgst()).isEqualTo(Money.inr(9_000L));
        assertThat(vectorA.totalSgst()).isEqualTo(Money.inr(9_000L));
        assertThat(vectorA.totalUtgst()).isEqualTo(Money.zeroInr());
        assertThat(vectorA.totalIgst()).isEqualTo(Money.zeroInr());
        assertThat(vectorA.totalGst()).isEqualTo(Money.inr(18_000L));
        assertThat(vectorA.finalPayableAmount()).isEqualTo(Money.inr(118_000L));

        // Vector B: Tax-Exclusive Inter-State (100000 @ 18% -> IGST 18000, payable 118000)
        PricingResult vectorB = PurePricingEngine.calculate(
                singleLineInput(100_000L, 1, 1800, false, GstRegistrationType.REGULAR, interState("29", "27"), 0L, 0L));
        assertThat(vectorB.totalTaxableAmount()).isEqualTo(Money.inr(100_000L));
        assertThat(vectorB.totalCgst()).isEqualTo(Money.zeroInr());
        assertThat(vectorB.totalSgst()).isEqualTo(Money.zeroInr());
        assertThat(vectorB.totalIgst()).isEqualTo(Money.inr(18_000L));
        assertThat(vectorB.totalGst()).isEqualTo(Money.inr(18_000L));
        assertThat(vectorB.finalPayableAmount()).isEqualTo(Money.inr(118_000L));

        // Vector C: Tax-Inclusive Intra-State (118000 @ 18% -> taxable 100000, CGST 9000, SGST 9000)
        PricingResult vectorC = PurePricingEngine.calculate(singleLineInput(
                118_000L, 1, 1800, true, GstRegistrationType.REGULAR, intraStateSgst("29", "29"), 0L, 0L));
        assertThat(vectorC.totalTaxableAmount()).isEqualTo(Money.inr(100_000L));
        assertThat(vectorC.totalCgst()).isEqualTo(Money.inr(9_000L));
        assertThat(vectorC.totalSgst()).isEqualTo(Money.inr(9_000L));
        assertThat(vectorC.totalGst()).isEqualTo(Money.inr(18_000L));
        assertThat(vectorC.finalPayableAmount()).isEqualTo(Money.inr(118_000L));

        // Vector D: Tax-Inclusive Inter-State (118000 @ 18% -> taxable 100000, IGST 18000)
        PricingResult vectorD = PurePricingEngine.calculate(
                singleLineInput(118_000L, 1, 1800, true, GstRegistrationType.REGULAR, interState("29", "27"), 0L, 0L));
        assertThat(vectorD.totalTaxableAmount()).isEqualTo(Money.inr(100_000L));
        assertThat(vectorD.totalIgst()).isEqualTo(Money.inr(18_000L));
        assertThat(vectorD.finalPayableAmount()).isEqualTo(Money.inr(118_000L));

        // Intra-state UT without legislature -> CGST + UTGST (Chandigarh 04)
        PlaceOfSupplyOutcome utPos = PlaceOfSupplyPolicy.determine(regularSettings("04"), "CH", "04", true);
        PricingResult utResult = PurePricingEngine.calculate(
                singleLineInput(118_000L, 1, 1800, true, GstRegistrationType.REGULAR, utPos, 0L, 0L));
        assertThat(utResult.totalCgst()).isEqualTo(Money.inr(9_000L));
        assertThat(utResult.totalSgst()).isEqualTo(Money.zeroInr());
        assertThat(utResult.totalUtgst()).isEqualTo(Money.inr(9_000L));

        // Vector E: UNREGISTERED zero GST (selling 129900 remains 129900, zero extracted tax)
        PlaceOfSupplyOutcome unregPos = PlaceOfSupplyPolicy.determine(unregisteredSettings(), null, "29", true);
        PricingResult vectorE = PurePricingEngine.calculate(
                singleLineInput(129_900L, 1, 0, true, GstRegistrationType.UNREGISTERED, unregPos, 0L, 0L));
        assertThat(vectorE.totalGst()).isEqualTo(Money.zeroInr());
        assertThat(vectorE.totalTaxableAmount()).isEqualTo(Money.inr(129_900L));
        assertThat(vectorE.finalPayableAmount()).isEqualTo(Money.inr(129_900L));
        assertThat(vectorE.lines().getFirst().taxBreakdown().taxTreatment()).isEqualTo(TaxTreatment.UNREGISTERED_ZERO);

        // Vector F: COMPOSITION intra-state Bill of Supply (0 customer GST) and inter-state fail-safe rejection
        TenantTaxSettings compSettings = compositionSettings("29");
        PlaceOfSupplyOutcome compIntra = PlaceOfSupplyPolicy.determine(compSettings, "29", "KA", true);
        PricingResult vectorF = PurePricingEngine.calculate(
                singleLineInput(129_900L, 1, 0, true, GstRegistrationType.COMPOSITION, compIntra, 0L, 0L));
        assertThat(vectorF.totalGst()).isEqualTo(Money.zeroInr());
        assertThat(vectorF.finalPayableAmount()).isEqualTo(Money.inr(129_900L));
        assertThat(vectorF.lines().getFirst().taxBreakdown().taxTreatment())
                .isEqualTo(TaxTreatment.COMPOSITION_BILL_OF_SUPPLY);
        assertThatThrownBy(() -> PlaceOfSupplyPolicy.determine(compSettings, "29", "27", true))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.UNSUPPORTED_TAX_SCENARIO);
    }

    @Test
    void goldenVectorsGtoNAddOnsLargestRemainderMixedRatesDiscountAndRounding() {
        // Vector G: Product with TEXT + OPTION_COMPONENT add-ons, qty 2 -> unit 159900, extended 319800, 12% excl
        List<ResolvedAddonPrice> addons = List.of(
                new ResolvedAddonPrice(
                        UUID.randomUUID(), "name", AddonType.TEXT, "Name", "MESSI", Money.inr(20_000L), null, null),
                new ResolvedAddonPrice(
                        UUID.randomUUID(),
                        "patch",
                        AddonType.OPTION_COMPONENT,
                        "League Patch",
                        "SELECTED",
                        Money.inr(10_000L),
                        UUID.randomUUID(),
                        "PATCH-1"));
        PureResolvedLineInput lineG = new PureResolvedLineInput(
                "line-g",
                UUID.randomUUID(),
                UUID.randomUUID(),
                "JERSEY-1",
                "Home Jersey",
                "hash-g",
                2,
                Money.inr(129_900L),
                addons,
                ProductTaxClass.STANDARD,
                "61091000",
                snapshot(1200),
                0L,
                true);
        PricingResult vectorG = PurePricingEngine.calculate(new PurePricingInput(
                TENANT_ID,
                Money.INR,
                PricingCalculationMode.CHECKOUT,
                T0,
                false,
                GstRegistrationType.REGULAR,
                1L,
                intraStateSgst("29", "29"),
                List.of(lineG),
                0L,
                null));
        assertThat(vectorG.lines().getFirst().configuredUnitPrice()).isEqualTo(Money.inr(159_900L));
        assertThat(vectorG.lines().getFirst().extendedLineAmount()).isEqualTo(Money.inr(319_800L));
        assertThat(vectorG.totalGst()).isEqualTo(Money.inr(38_376L));
        assertThat(vectorG.finalPayableAmount()).isEqualTo(Money.inr(358_176L));

        // Vector H: Largest Remainder (10000, 20000, 30000 -> discount 1000 -> 167, 333, 500)
        Map<String, Long> allocH = LargestRemainderAllocator.allocate(
                List.of(
                        new AllocationBasis("A", 10_000L, true),
                        new AllocationBasis("B", 20_000L, true),
                        new AllocationBasis("C", 30_000L, true)),
                1_000L);
        assertThat(allocH).containsExactly(Map.entry("A", 167L), Map.entry("B", 333L), Map.entry("C", 500L));

        // Vector I: Equal Remainders + Input Order Independence (discount 1 across 3 equal lines)
        Map<String, Long> allocI1 = LargestRemainderAllocator.allocate(
                List.of(
                        new AllocationBasis("line-1", 10_000L, true),
                        new AllocationBasis("line-2", 10_000L, true),
                        new AllocationBasis("line-3", 10_000L, true)),
                1L);
        Map<String, Long> allocI2 = LargestRemainderAllocator.allocate(
                List.of(
                        new AllocationBasis("line-3", 10_000L, true),
                        new AllocationBasis("line-1", 10_000L, true),
                        new AllocationBasis("line-2", 10_000L, true)),
                1L);
        assertThat(allocI1)
                .containsEntry("line-1", 1L)
                .containsEntry("line-2", 0L)
                .containsEntry("line-3", 0L);
        assertThat(allocI2).isEqualTo(allocI1);

        // Vector J: Mixed Tax Rules (100000 @ 5% + 50000 @ 18% -> total tax 14000, payable 164000)
        PricingResult vectorJ = PurePricingEngine.calculate(new PurePricingInput(
                TENANT_ID,
                Money.INR,
                PricingCalculationMode.CHECKOUT,
                T0,
                false,
                GstRegistrationType.REGULAR,
                1L,
                interState("29", "27"),
                List.of(line("A", 100_000L, 1, 500, 0L, true), line("B", 50_000L, 1, 1800, 0L, true)),
                0L,
                null));
        assertThat(vectorJ.totalTaxableAmount()).isEqualTo(Money.inr(150_000L));
        assertThat(vectorJ.totalGst()).isEqualTo(Money.inr(14_000L));
        assertThat(vectorJ.finalPayableAmount()).isEqualTo(Money.inr(164_000L));

        // Vector K: Discount Before Tax (exclusive 100000, discount 10000, 18% -> taxable 90000, GST 16200, payable
        // 106200)
        PricingResult vectorK = PurePricingEngine.calculate(singleLineInput(
                100_000L, 1, 1800, false, GstRegistrationType.REGULAR, interState("29", "27"), 10_000L, 0L));
        assertThat(vectorK.totalTaxableAmount()).isEqualTo(Money.inr(90_000L));
        assertThat(vectorK.totalGst()).isEqualTo(Money.inr(16_200L));
        assertThat(vectorK.finalPayableAmount()).isEqualTo(Money.inr(106_200L));

        // Vector L: Inclusive Discount (inclusive 118000, discount 11800, 18% -> taxable 90000, GST 16200, payable
        // 106200)
        PricingResult vectorL = PurePricingEngine.calculate(singleLineInput(
                118_000L, 1, 1800, true, GstRegistrationType.REGULAR, interState("29", "27"), 0L, 11_800L));
        assertThat(vectorL.totalTaxableAmount()).isEqualTo(Money.inr(90_000L));
        assertThat(vectorL.totalGst()).isEqualTo(Money.inr(16_200L));
        assertThat(vectorL.finalPayableAmount()).isEqualTo(Money.inr(106_200L));

        // Vector M: HALF_UP Boundary (<0.5 -> floor, =0.5 -> up, >0.5 -> up)
        assertThat(PricingMoneyArithmetic.computeExclusiveTaxPaise(9L, 500)).isEqualTo(0L); // 0.45
        assertThat(PricingMoneyArithmetic.computeExclusiveTaxPaise(10L, 500)).isEqualTo(1L); // 0.50
        assertThat(PricingMoneyArithmetic.computeExclusiveTaxPaise(11L, 500)).isEqualTo(1L); // 0.55

        // Vector N: Odd Tax Paise Intra-State (1000 paise @ 5% = 50 -> even; 10 paise @ 5% = 1 paise -> CGST 1, SGST 0;
        // 100 @ 5% = 5 -> CGST 3, SGST 2)
        PricingResult vectorN = PurePricingEngine.calculate(
                singleLineInput(100L, 1, 500, false, GstRegistrationType.REGULAR, intraStateSgst("29", "29"), 0L, 0L));
        assertThat(vectorN.totalGst()).isEqualTo(Money.inr(5L));
        assertThat(vectorN.totalCgst()).isEqualTo(Money.inr(3L));
        assertThat(vectorN.totalSgst()).isEqualTo(Money.inr(2L));
        assertThat(vectorN.totalCgst().plus(vectorN.totalSgst())).isEqualTo(vectorN.totalGst());
    }

    @Test
    void goldenVectorsOtoVBoundariesErrorsMultiLineReorderedAndDeterminism() {
        // Vector O: Zero-Value Line
        PricingResult vectorO = PurePricingEngine.calculate(
                singleLineInput(0L, 2, 1800, true, GstRegistrationType.REGULAR, intraStateSgst("29", "29"), 0L, 0L));
        assertThat(vectorO.totalTaxableAmount()).isEqualTo(Money.zeroInr());
        assertThat(vectorO.totalGst()).isEqualTo(Money.zeroInr());
        assertThat(vectorO.finalPayableAmount()).isEqualTo(Money.zeroInr());

        // Vector P: Invalid Excess Discount rejected
        assertThatThrownBy(() -> PurePricingEngine.calculate(singleLineInput(
                        10_000L, 1, 1800, false, GstRegistrationType.REGULAR, interState("29", "27"), 0L, 10_001L)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        // Vector Q: Overflow rejected cleanly (no silent wraparound)
        assertThatThrownBy(() ->
                        PricingMoneyArithmetic.checkedMultiply(PricingMoneyArithmetic.MAX_SAFE_PAISE, 2, "/amount"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> PricingMoneyArithmetic.checkedAdd(Long.MAX_VALUE, 1L, "/amount"))
                .isInstanceOf(CommerceOsException.class);

        // Vector R: Missing REGULAR Tax Rule fails closed
        assertThatThrownBy(
                        () -> TaxRuleMatcher.matchRule(List.of(), ProductTaxClass.STANDARD, "61091000", 100_000L, T0))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.TAX_CONFIGURATION_MISSING);

        // Vector S: Tax Rule Effective-Date, Price-Band & HSN Specificity Boundaries
        TaxRule bandLow = rule(ProductTaxClass.STANDARD, null, 0L, 100_000L, 500, T0, T0.plusSeconds(3600));
        TaxRule bandHigh = rule(ProductTaxClass.STANDARD, null, 100_001L, null, 1200, T0, null);
        TaxRule hsnSpecific = rule(ProductTaxClass.STANDARD, "6109", 0L, 100_000L, 1800, T0, null);
        List<TaxRule> rules = List.of(bandLow, bandHigh, hsnSpecific);
        assertThat(TaxRuleMatcher.matchRule(rules, ProductTaxClass.STANDARD, "61091000", 100_000L, T0)
                        .id())
                .isEqualTo(hsnSpecific.id());
        assertThat(TaxRuleMatcher.matchRule(rules, ProductTaxClass.STANDARD, "62010000", 100_000L, T0)
                        .id())
                .isEqualTo(bandLow.id());
        assertThat(TaxRuleMatcher.matchRule(rules, ProductTaxClass.STANDARD, "62010000", 100_001L, T0)
                        .id())
                .isEqualTo(bandHigh.id());
        // effectiveTo is exclusive [from, to)
        assertThatThrownBy(() -> TaxRuleMatcher.matchRule(
                        List.of(bandLow), ProductTaxClass.STANDARD, "62010000", 50_000L, T0.plusSeconds(3600)))
                .isInstanceOf(CommerceOsException.class);

        // Vector T: Zero client price / tax-rate override immunity in pricing contracts + envelope guards.
        List<String> commandComponents = Arrays.stream(
                        com.commerceos.checkout.application.PricingModels.PricingLineCommand.class
                                .getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
        assertThat(commandComponents)
                .doesNotContain("unitPrice", "pricePaise", "gstRateBps", "taxRate", "overrideTotal");

        // Vector U & V: Multi-Line Discounted Order (mixed GST rates, excluded line, order independence &
        // repeated determinism)
        PureResolvedLineInput l1 = line("line-alpha", 33_333L, 2, 500, 0L, true);
        PureResolvedLineInput l2 = line("line-beta", 49_999L, 1, 1800, 0L, true);
        PureResolvedLineInput l3 = line("line-gamma", 15_000L, 1, 1200, 0L, false);
        PurePricingInput inputForward = new PurePricingInput(
                TENANT_ID,
                Money.INR,
                PricingCalculationMode.CHECKOUT,
                T0,
                true,
                GstRegistrationType.REGULAR,
                3L,
                intraStateSgst("29", "29"),
                List.of(l1, l2, l3),
                1_007L,
                "PROMO-5B");
        PurePricingInput inputReversed = new PurePricingInput(
                TENANT_ID,
                Money.INR,
                PricingCalculationMode.CHECKOUT,
                T0,
                true,
                GstRegistrationType.REGULAR,
                3L,
                intraStateSgst("29", "29"),
                List.of(l3, l2, l1),
                1_007L,
                "PROMO-5B");

        PricingResult r1 = PurePricingEngine.calculate(inputForward);
        PricingResult r2 = PurePricingEngine.calculate(inputForward);
        PricingResult rRev = PurePricingEngine.calculate(inputReversed);

        assertThat(r2).isEqualTo(r1);
        assertThat(rRev.totalDiscount()).isEqualTo(r1.totalDiscount());
        assertThat(rRev.totalTaxableAmount()).isEqualTo(r1.totalTaxableAmount());
        assertThat(rRev.totalCgst()).isEqualTo(r1.totalCgst());
        assertThat(rRev.totalSgst()).isEqualTo(r1.totalSgst());
        assertThat(rRev.totalGst()).isEqualTo(r1.totalGst());
        assertThat(rRev.finalPayableAmount()).isEqualTo(r1.finalPayableAmount());
        assertThat(rRev.lines().get(2)).isEqualTo(r1.lines().get(0));
        assertThat(rRev.lines().get(0).allocatedOrderDiscountAmount()).isEqualTo(Money.zeroInr());

        // Reusable ancillary charge tax verification for Phase 5D shipping/COD compatibility.
        AncillaryChargeTaxResult shipTax = PurePricingEngine.calculateAncillaryChargeTax(
                Money.inr(10_000L), false, 1800, interState("29", "27"), GstRegistrationType.REGULAR);
        assertThat(shipTax.taxBreakdown().igst()).isEqualTo(Money.inr(1_800L));
        assertThat(shipTax.finalPayable()).isEqualTo(Money.inr(11_800L));
    }

    @Test
    void maxSafePaiseBoundaryOverflowGuardsAndJsonSerializationRoundTrip() throws Exception {
        long max = PricingMoneyArithmetic.MAX_SAFE_PAISE;
        assertThat(PricingMoneyArithmetic.checkedAdd(max, 0L, "/total")).isEqualTo(max);
        assertThatThrownBy(() -> PricingMoneyArithmetic.checkedAdd(max, 1L, "/total"))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
        assertThat(PricingMoneyArithmetic.computeExclusiveTaxPaise(max, 1800)).isEqualTo(1_621_295_865_853_378L);
        assertThatThrownBy(() -> PricingMoneyArithmetic.computeExclusiveTaxPaise(max + 1L, 1800))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        PurePricingInput nearMaxExclusive = singleLineInput(
                max - 10L, 1, 1800, false, GstRegistrationType.REGULAR, intraStateSgst("29", "29"), 0L, 0L);
        assertThatThrownBy(() -> PurePricingEngine.calculate(nearMaxExclusive))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.VALIDATION_FAILED);

        PurePricingInput validLarge = singleLineInput(
                1_000_000_000_000L, 1, 1800, false, GstRegistrationType.REGULAR, intraStateSgst("29", "29"), 0L, 0L);
        PricingResult largeRes = PurePricingEngine.calculate(validLarge);
        assertThat(largeRes.totalGst()).isEqualTo(Money.inr(180_000_000_000L));
        assertThat(largeRes.finalPayableAmount()).isEqualTo(Money.inr(1_180_000_000_000L));

        JsonMapper mapper = JsonMapper.builder().build();
        Money maxMoney = Money.inr(max);
        String moneyJson = mapper.writeValueAsString(maxMoney);
        assertThat(moneyJson).contains(String.valueOf(max)).doesNotContain(".");
        assertThat(mapper.readValue(moneyJson, Money.class)).isEqualTo(maxMoney);

        String resultJson = mapper.writeValueAsString(largeRes);
        PricingResult roundTripped = mapper.readValue(resultJson, PricingResult.class);
        assertThat(roundTripped).isEqualTo(largeRes);
    }

    @Test
    void deterministicSeededPropertyInvariantsAcross1000Cases() {
        Random rng = new Random(20261203L);
        for (int c = 0; c < 1_000; c++) {
            PurePricingInput input = buildSeededPricingCase(rng);
            PricingResult res = PurePricingEngine.calculate(input);
            assertResultInvariants(res, input.orderDiscountPaise());

            List<PureResolvedLineInput> shuffled = new ArrayList<>(input.lines());
            Collections.shuffle(shuffled, new Random(c + 99L));
            PricingResult shufRes = PurePricingEngine.calculate(new PurePricingInput(
                    TENANT_ID,
                    Money.INR,
                    PricingCalculationMode.CHECKOUT,
                    T0,
                    input.taxInclusivePricing(),
                    input.gstRegistrationType(),
                    1L,
                    input.placeOfSupply(),
                    shuffled,
                    input.orderDiscountPaise(),
                    null));
            assertThat(shufRes.finalPayableAmount()).isEqualTo(res.finalPayableAmount());
            assertThat(shufRes.totalGst()).isEqualTo(res.totalGst());
            assertThat(shufRes.totalTaxableAmount()).isEqualTo(res.totalTaxableAmount());
        }
    }

    private static PurePricingInput buildSeededPricingCase(Random rng) {
        int[] rateFixtures = {0, 500, 1200, 1800, 2800};
        boolean inclusive = rng.nextBoolean();
        boolean interState = rng.nextBoolean();
        GstRegistrationType mode = switch (rng.nextInt(5)) {
            case 0 -> GstRegistrationType.UNREGISTERED;
            case 1 -> GstRegistrationType.COMPOSITION;
            default -> GstRegistrationType.REGULAR;
        };
        PlaceOfSupplyOutcome pos = pickPlaceOfSupply(rng, mode, interState);
        int lineCount = 1 + rng.nextInt(6);
        List<PureResolvedLineInput> lines = new ArrayList<>(lineCount);
        long totalEligibleRemaining = 0L;
        for (int i = 0; i < lineCount; i++) {
            PureResolvedLineInput item = buildSeededLine(rng, i, mode, rateFixtures);
            lines.add(item);
            if (item.eligibleForOrderDiscount()) {
                totalEligibleRemaining +=
                        item.baseUnitPrice().amountMinor() * item.quantity() - item.lineDiscountPaise();
            }
        }
        long orderDisc = totalEligibleRemaining == 0 ? 0 : rng.nextLong(totalEligibleRemaining + 1);
        return new PurePricingInput(
                TENANT_ID,
                Money.INR,
                PricingCalculationMode.CHECKOUT,
                T0,
                inclusive,
                mode,
                1L,
                pos,
                lines,
                orderDisc,
                null);
    }

    private static PlaceOfSupplyOutcome pickPlaceOfSupply(Random rng, GstRegistrationType mode, boolean interState) {
        return switch (mode) {
            case UNREGISTERED -> PlaceOfSupplyPolicy.determine(unregisteredSettings(), null, "29", true);
            case COMPOSITION -> PlaceOfSupplyPolicy.determine(compositionSettings("29"), "29", "29", true);
            case REGULAR ->
                interState
                        ? interState("29", "27")
                        : (rng.nextBoolean()
                                ? intraStateSgst("29", "29")
                                : PlaceOfSupplyPolicy.determine(regularSettings("04"), "04", "04", true));
        };
    }

    private static PureResolvedLineInput buildSeededLine(
            Random rng, int index, GstRegistrationType mode, int[] rateFixtures) {
        long unit = rng.nextInt(250_000);
        int qty = 1 + rng.nextInt(10);
        long extended = unit * qty;
        long lineDisc = extended == 0 ? 0 : rng.nextLong(extended + 1);
        boolean eligible = rng.nextBoolean() || index == 0;
        int bps = mode == GstRegistrationType.REGULAR ? rateFixtures[rng.nextInt(rateFixtures.length)] : 0;
        return line("l-" + index, unit, qty, bps, lineDisc, eligible);
    }

    private static void assertResultInvariants(PricingResult res, long expectedOrderDisc) {
        assertThat(res.totalOrderDiscount().amountMinor()).isEqualTo(expectedOrderDisc);
        assertThat(res.finalPayableAmount().amountMinor()).isGreaterThanOrEqualTo(0L);
        long sumLineTax = res.lines().stream()
                .mapToLong(l -> l.taxBreakdown().totalTax().amountMinor())
                .sum();
        assertThat(res.totalGst().amountMinor()).isEqualTo(sumLineTax);
        long componentSum = res.totalCgst().amountMinor()
                + res.totalSgst().amountMinor()
                + res.totalUtgst().amountMinor()
                + res.totalIgst().amountMinor();
        assertThat(res.totalGst().amountMinor()).isEqualTo(componentSum);
        assertThat(res.totalTaxableAmount().plus(res.totalGst())).isEqualTo(res.finalPayableAmount());
        for (PricingLineResult line : res.lines()) {
            assertThat(line.totalDiscountAmount().amountMinor())
                    .isLessThanOrEqualTo(line.extendedLineAmount().amountMinor());
            assertThat(line.taxableAmount().plus(line.taxBreakdown().totalTax()))
                    .isEqualTo(line.finalLinePayable());
        }
    }

    private static PurePricingInput singleLineInput(
            long unitPaise,
            int qty,
            int bps,
            boolean inclusive,
            GstRegistrationType mode,
            PlaceOfSupplyOutcome pos,
            long lineDisc,
            long orderDisc) {
        return new PurePricingInput(
                TENANT_ID,
                Money.INR,
                PricingCalculationMode.CHECKOUT,
                T0,
                inclusive,
                mode,
                1L,
                pos,
                List.of(line("line-1", unitPaise, qty, bps, lineDisc, true)),
                orderDisc,
                null);
    }

    private static PureResolvedLineInput line(
            String lineId, long unitPaise, int qty, int bps, long lineDisc, boolean eligible) {
        return new PureResolvedLineInput(
                lineId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "SKU-" + lineId,
                "Product " + lineId,
                "cfg-" + lineId,
                qty,
                Money.inr(unitPaise),
                List.of(),
                bps == 0 ? ProductTaxClass.ZERO_RATED : ProductTaxClass.STANDARD,
                "61091000",
                snapshot(bps),
                lineDisc,
                eligible);
    }

    private static TaxRuleSnapshot snapshot(int bps) {
        return new TaxRuleSnapshot(UUID.randomUUID(), 1L, ProductTaxClass.STANDARD, "61091000", bps, T0, null);
    }

    private static TaxRule rule(
            ProductTaxClass taxClass, String hsn, long min, Long max, int bps, Instant from, Instant to) {
        return new TaxRule(
                UUID.randomUUID(), TENANT_ID, taxClass, hsn, min, max, bps, from, to, TaxRuleStatus.ACTIVE, 1L, T0, T0);
    }

    private static PlaceOfSupplyOutcome intraStateSgst(String origin, String dest) {
        return PlaceOfSupplyPolicy.determine(regularSettings(origin), origin, dest, true);
    }

    private static PlaceOfSupplyOutcome interState(String origin, String dest) {
        return PlaceOfSupplyPolicy.determine(regularSettings(origin), origin, dest, true);
    }

    private static TenantTaxSettings regularSettings(String stateCode) {
        String gstCode = IndiaStateCode.resolve(stateCode).orElseThrow().gstCode();
        return new TenantTaxSettings(
                TENANT_ID,
                GstRegistrationType.REGULAR,
                validGstin(gstCode + "ABCDE1234F1Z"),
                gstCode,
                true,
                "MAIN",
                1L,
                T0);
    }

    private static TenantTaxSettings compositionSettings(String stateCode) {
        String gstCode = IndiaStateCode.resolve(stateCode).orElseThrow().gstCode();
        return new TenantTaxSettings(
                TENANT_ID,
                GstRegistrationType.COMPOSITION,
                validGstin(gstCode + "ABCDE1234F1Z"),
                gstCode,
                true,
                "MAIN",
                1L,
                T0);
    }

    private static TenantTaxSettings unregisteredSettings() {
        return new TenantTaxSettings(TENANT_ID, GstRegistrationType.UNREGISTERED, null, null, true, "MAIN", 1L, T0);
    }

    private static String validGstin(String fourteenPrefix) {
        return fourteenPrefix + GstinValidator.computeCheckDigit(fourteenPrefix);
    }
}
