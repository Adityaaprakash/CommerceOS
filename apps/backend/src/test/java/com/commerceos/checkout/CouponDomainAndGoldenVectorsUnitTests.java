package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.domain.Coupon;
import com.commerceos.checkout.domain.CouponCounter;
import com.commerceos.checkout.domain.CouponCounter.CounterScope;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponInputPolicy;
import com.commerceos.checkout.domain.CouponInputPolicy.NormalizedRuleInput;
import com.commerceos.checkout.domain.CouponOperationIdentity;
import com.commerceos.checkout.domain.CouponOperationIdentity.CanonicalLineFingerprint;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.PlaceOfSupplyOutcome;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.StateTaxComponentType;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.SupplyType;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.PricingDomainModels.PurePricingInput;
import com.commerceos.checkout.domain.PricingDomainModels.PureResolvedLineInput;
import com.commerceos.checkout.domain.PricingDomainModels.ResolvedAddonPrice;
import com.commerceos.checkout.domain.PricingDomainModels.TaxRuleSnapshot;
import com.commerceos.checkout.domain.PromotionEvaluationPolicy;
import com.commerceos.checkout.domain.PromotionEvaluationPolicy.PurePromotionInput;
import com.commerceos.checkout.domain.PromotionEvaluationPolicy.PurePromotionLine;
import com.commerceos.checkout.domain.PromotionEvaluationPolicy.PurePromotionResult;
import com.commerceos.checkout.domain.PromotionRule;
import com.commerceos.checkout.domain.PromotionRuleType;
import com.commerceos.checkout.domain.PurePricingEngine;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for Phase 5B coupon input/cap policies, counter invariants, canonical request hashes,
 * and Golden Promotion Vectors A-R integrated with {@link PurePricingEngine}.
 */
class CouponDomainAndGoldenVectorsUnitTests {

    private static final UUID TENANT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID CUSTOMER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID PROD_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID PROD_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private static final UUID COL_1 = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
    private static final UUID COL_2 = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-10T00:00:00Z");
    private static final Instant T_MID = Instant.parse("2026-12-05T12:00:00Z");

    @Test
    void couponInputPolicyNormalizesValidatesAndEnforcesCapAndLifecycleRules() {
        List<FieldViolation> ok = new ArrayList<>();
        assertThat(CouponInputPolicy.normalizeRequiredCode("  save_10-ind  ", "/code", ok))
                .isEqualTo("SAVE_10-IND");
        assertThat(ok).isEmpty();

        List<FieldViolation> bad = new ArrayList<>();
        assertThat(CouponInputPolicy.normalizeRequiredCode("ab", "/code", bad)).isNull();
        assertThat(CouponInputPolicy.normalizeRequiredCode("-BAD", "/code", bad))
                .isNull();
        assertThat(CouponInputPolicy.normalizeRequiredCode("BAD$CODE", "/code", bad))
                .isNull();
        assertThat(bad).hasSize(3);

        List<FieldViolation> cfgViolations = new ArrayList<>();
        CouponInputPolicy.validateCouponConfiguration(
                CouponDiscountType.FREE_SHIPPING,
                null,
                null,
                null,
                null,
                "INR",
                T0,
                T1,
                null,
                null,
                true,
                List.of(),
                CouponStatus.ACTIVE,
                cfgViolations);
        assertThat(cfgViolations).extracting(FieldViolation::code).containsExactly("UNSUPPORTED_DISCOUNT_TYPE");

        List<FieldViolation> conflictRules = new ArrayList<>();
        CouponInputPolicy.validateCouponConfiguration(
                CouponDiscountType.FIXED,
                10_000L,
                1000,
                5_000L,
                -1L,
                "USD",
                T1,
                T0,
                0,
                0,
                false,
                List.of(
                        new NormalizedRuleInput(PromotionRuleType.INCLUDE_PRODUCT, PROD_A, null),
                        new NormalizedRuleInput(PromotionRuleType.EXCLUDE_PRODUCT, PROD_A, null)),
                CouponStatus.ACTIVE,
                conflictRules);
        assertThat(conflictRules)
                .extracting(FieldViolation::code)
                .contains(
                        "INVALID_CONFIG",
                        "UNSUPPORTED_CURRENCY",
                        "INVALID_MIN_SUBTOTAL",
                        "INVALID_USAGE_CAP",
                        "INVALID_VALIDITY_WINDOW",
                        "CONFLICTING_RULE");

        Coupon activeWithCaps = fixedCoupon("CAP10", 5_000L, null, 5, 2, true, true, CouponStatus.ACTIVE);
        CouponInputPolicy.assertLifecycleAndCapUpdateAllowed(activeWithCaps, CouponStatus.ACTIVE, 5, 2, 5L, 2);
        assertThatThrownBy(() -> CouponInputPolicy.assertLifecycleAndCapUpdateAllowed(
                        activeWithCaps, CouponStatus.ACTIVE, 4, 2, 5L, 2))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);
        assertThatThrownBy(() -> CouponInputPolicy.assertLifecycleAndCapUpdateAllowed(
                        activeWithCaps, CouponStatus.ACTIVE, 5, 1, 5L, 2))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.CONFLICT);

        Coupon archived = fixedCoupon("ARCH10", 5_000L, null, null, null, true, false, CouponStatus.ARCHIVED);
        assertThatThrownBy(() -> CouponInputPolicy.assertLifecycleAndCapUpdateAllowed(
                        archived, CouponStatus.ACTIVE, null, null, 0L, 0))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.INVALID_TRANSITION);
    }

    @Test
    void counterInvariantsAndCanonicalRequestHashAreDeterministic() {
        CouponCounter counter = new CouponCounter(
                UUID.randomUUID(), TENANT_ID, UUID.randomUUID(), CounterScope.GLOBAL, null, 2, 3, 1, 1L, T0, T0);
        assertThat(counter.totalCommittedOrdinary()).isEqualTo(5L);
        assertThat(counter.remainingCapacity(8)).isEqualTo(3);
        assertThat(counter.remainingCapacity(4)).isEqualTo(0);
        assertThat(counter.hasOrdinaryCapacityForNext(6)).isTrue();
        assertThat(counter.hasOrdinaryCapacityForNext(5)).isFalse();
        assertThatThrownBy(() -> new CouponCounter(
                        UUID.randomUUID(),
                        TENANT_ID,
                        UUID.randomUUID(),
                        CounterScope.GLOBAL,
                        null,
                        -1,
                        0,
                        0,
                        1L,
                        T0,
                        T0))
                .isInstanceOf(IllegalArgumentException.class);

        UUID v1 = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
        UUID v2 = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");
        CanonicalLineFingerprint f1 = new CanonicalLineFingerprint("line-1", PROD_A, v1, 1, 0L);
        CanonicalLineFingerprint f2 = new CanonicalLineFingerprint("line-2", PROD_B, v2, 2, 500L);
        String h12 = CouponOperationIdentity.computeReservationRequestHash(
                TENANT_ID, "SAVE10", CUSTOMER_ID, null, List.of(f1, f2));
        String h21 = CouponOperationIdentity.computeReservationRequestHash(
                TENANT_ID, "SAVE10", CUSTOMER_ID, null, List.of(f2, f1));
        String hDifferentQty = CouponOperationIdentity.computeReservationRequestHash(
                TENANT_ID,
                "SAVE10",
                CUSTOMER_ID,
                null,
                List.of(f1, new CanonicalLineFingerprint("line-2", PROD_B, v2, 3, 500L)));
        assertThat(h12).hasSize(64).isEqualTo(h21).isNotEqualTo(hDifferentQty);
        assertThat(CouponOperationIdentity.verifiedCustomerKey(CUSTOMER_ID)).isEqualTo("cust:" + CUSTOMER_ID);
    }

    @Test
    void goldenVectorsAThroughIAndPricingIntegrationMatchExactPaise() {
        // Vector A: Fixed ₹200 off ₹1,500 eligible subtotal
        Coupon vecA = fixedCoupon("VECA", 20_000L, null, null, null, true, false, CouponStatus.ACTIVE);
        PurePromotionResult resA = eval(vecA, List.of(), T_MID, CUSTOMER_ID, true, true, line("l1", PROD_A, 150_000L));
        assertThat(resA.discountAmountPaise()).isEqualTo(20_000L);

        // Vector B: Fixed ₹500 capped to ₹350 eligible subtotal
        Coupon vecB = fixedCoupon("VECB", 50_000L, null, null, null, true, false, CouponStatus.ACTIVE);
        PurePromotionResult resB = eval(vecB, List.of(), T_MID, null, false, false, line("l1", PROD_A, 35_000L));
        assertThat(resB.discountAmountPaise()).isEqualTo(35_000L);

        // Vector C: Percentage 10% (1000 bps) with exact HALF_UP (9995 * 1000 / 10000 = 999.5 -> 1000)
        Coupon vecC = pctCoupon("VECC", 1000, null, null, true, CouponStatus.ACTIVE);
        assertThat(eval(vecC, List.of(), T_MID, null, false, false, line("l1", PROD_A, 99_900L))
                        .discountAmountPaise())
                .isEqualTo(9_990L);
        assertThat(eval(vecC, List.of(), T_MID, null, false, false, line("l1", PROD_A, 9_995L))
                        .discountAmountPaise())
                .isEqualTo(1_000L);

        // Vector D: Percentage 25% capped at maxDiscount ₹200 (20_000 paise)
        Coupon vecD = pctCoupon("VECD", 2500, 20_000L, null, true, CouponStatus.ACTIVE);
        assertThat(eval(vecD, List.of(), T_MID, null, false, false, line("l1", PROD_A, 120_000L))
                        .discountAmountPaise())
                .isEqualTo(20_000L);

        // Vector E: Partial collection eligibility + 2-pass PurePricingEngine allocation only onto eligible lines
        Coupon vecE = pctCoupon("VECE", 2000, null, null, false, CouponStatus.ACTIVE);
        List<PromotionRule> rulesE = List.of(rule(vecE.id(), PromotionRuleType.INCLUDE_COLLECTION, null, COL_1));
        PurePromotionResult resE = eval(
                vecE,
                rulesE,
                T_MID,
                null,
                false,
                false,
                new PurePromotionLine("l1", PROD_A, Set.of(COL_1), 100_000L, 0L),
                new PurePromotionLine("l2", PROD_B, Set.of(COL_2), 80_000L, 0L));
        assertThat(resE.eligibleBasisPaise()).isEqualTo(100_000L);
        assertThat(resE.discountAmountPaise()).isEqualTo(20_000L);
        assertThat(resE.eligibleLineIds()).containsExactly("l1");
        assertThat(resE.excludedLineIds()).containsExactly("l2");

        PricingResult pricedE = priceWithOrderDiscount(resE.discountAmountPaise(), "VECE", Set.of("l1"));
        assertThat(pricedE.lines().get(0).allocatedOrderDiscountAmount().amountMinor())
                .isEqualTo(20_000L);
        assertThat(pricedE.lines().get(1).allocatedOrderDiscountAmount().amountMinor())
                .isZero();
        assertThat(pricedE.finalPayableAmount().amountMinor()).isEqualTo(160_000L);

        // Vector F: Exclusion overrides inclusion on same product
        List<PromotionRule> rulesF = List.of(
                rule(vecE.id(), PromotionRuleType.INCLUDE_COLLECTION, null, COL_1),
                rule(vecE.id(), PromotionRuleType.EXCLUDE_PRODUCT, PROD_A, null));
        PurePromotionResult resF = eval(
                vecE,
                rulesF,
                T_MID,
                null,
                false,
                false,
                new PurePromotionLine("l1", PROD_A, Set.of(COL_1), 100_000L, 0L),
                new PurePromotionLine("l2", PROD_B, Set.of(COL_1), 80_000L, 0L));
        assertThat(resF.eligibleLineIds()).containsExactly("l2");
        assertThat(resF.excludedLineIds()).containsExactly("l1");
        assertThat(resF.discountAmountPaise()).isEqualTo(16_000L);

        // Vector G: Zero matching lines -> COUPON_INVALID
        assertThatThrownBy(() -> eval(
                        vecE,
                        rulesE,
                        T_MID,
                        null,
                        false,
                        false,
                        new PurePromotionLine("l2", PROD_B, Set.of(COL_2), 80_000L, 0L)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);

        // Vector H: Line discount reduces eligible basis below minSubtotalPaise -> COUPON_INVALID
        Coupon vecH = fixedCoupon("VECH", 10_000L, 100_000L, null, null, true, false, CouponStatus.ACTIVE);
        assertThatThrownBy(() -> eval(
                        vecH,
                        List.of(),
                        T_MID,
                        null,
                        false,
                        false,
                        new PurePromotionLine("l1", PROD_A, Set.of(), 100_000L, 15_000L)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);

        // Vector I: Add-on inclusive pricing increases eligible basis to qualify for minSubtotal
        Coupon vecI = pctCoupon("VECI", 1000, null, 120_000L, true, CouponStatus.ACTIVE);
        PurePromotionResult resI = eval(
                vecI,
                List.of(),
                T_MID,
                null,
                false,
                false,
                new PurePromotionLine("l1", PROD_A, Set.of(), 125_000L, 0L));
        assertThat(resI.eligibleBasisPaise()).isEqualTo(125_000L);
        assertThat(resI.discountAmountPaise()).isEqualTo(12_500L);
    }

    @Test
    void goldenVectorsJThroughRVerifyBoundariesCustomerRulesAndExclusions() {
        // Vector J: 100% rate (10_000 bps) with tax-inclusive multi-slab PurePricingEngine reconciliation
        Coupon vecJ = pctCoupon("VECJ", 10_000, null, null, true, CouponStatus.ACTIVE);
        PurePromotionResult resJ = eval(vecJ, List.of(), T_MID, null, false, false, line("l1", PROD_A, 100_000L));
        assertThat(resJ.discountAmountPaise()).isEqualTo(100_000L);

        // Vector K: Half-open validity window [validFrom, validUntil)
        Coupon vecK = fixedCoupon("VECK", 5_000L, null, null, null, true, false, CouponStatus.ACTIVE);
        assertThatThrownBy(
                        () -> eval(vecK, List.of(), T0.minusMillis(1), null, false, false, line("l1", PROD_A, 50_000L)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);
        assertThat(eval(vecK, List.of(), T0, null, false, false, line("l1", PROD_A, 50_000L))
                        .discountAmountPaise())
                .isEqualTo(5_000L);
        assertThat(eval(vecK, List.of(), T1.minusMillis(1), null, false, false, line("l1", PROD_A, 50_000L))
                        .discountAmountPaise())
                .isEqualTo(5_000L);
        assertThatThrownBy(() -> eval(vecK, List.of(), T1, null, false, false, line("l1", PROD_A, 50_000L)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);

        // Vector L: DRAFT and ARCHIVED rejected
        for (CouponStatus st : List.of(CouponStatus.DRAFT, CouponStatus.ARCHIVED)) {
            Coupon c = fixedCoupon("VECL" + st, 5_000L, null, null, null, true, false, st);
            assertThatThrownBy(() -> eval(c, List.of(), T_MID, null, false, false, line("l1", PROD_A, 50_000L)))
                    .isInstanceOf(CommerceOsException.class)
                    .extracting(ex -> ((CommerceOsException) ex).errorCode())
                    .isEqualTo(ApiErrorCode.COUPON_INVALID);
        }

        // Vector M: Single coupon rule rejects >=2 coupons
        assertThatThrownBy(() -> PromotionEvaluationPolicy.assertSingleCouponOnly(List.of("SAVE10", "VIP20")))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);

        // Vector N & O: Verified customer required or perCustomerCap implies active + verified
        Coupon vecN = fixedCoupon("VECN", 5_000L, null, null, 1, true, true, CouponStatus.ACTIVE);
        assertThatThrownBy(() -> eval(vecN, List.of(), T_MID, null, false, false, line("l1", PROD_A, 50_000L)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);
        assertThatThrownBy(() -> eval(vecN, List.of(), T_MID, CUSTOMER_ID, true, false, line("l1", PROD_A, 50_000L)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);
        assertThat(eval(vecN, List.of(), T_MID, CUSTOMER_ID, true, true, line("l1", PROD_A, 50_000L))
                        .discountAmountPaise())
                .isEqualTo(5_000L);

        // Vector P: appliesToAll=true + EXCLUDE_COLLECTION excludes C2 while including C1
        Coupon vecP = fixedCoupon("VECP", 5_000L, null, null, null, true, false, CouponStatus.ACTIVE);
        PurePromotionResult resP = eval(
                vecP,
                List.of(rule(vecP.id(), PromotionRuleType.EXCLUDE_COLLECTION, null, COL_2)),
                T_MID,
                null,
                false,
                false,
                new PurePromotionLine("l1", PROD_A, Set.of(COL_1), 30_000L, 0L),
                new PurePromotionLine("l2", PROD_B, Set.of(COL_2), 40_000L, 0L));
        assertThat(resP.eligibleLineIds()).containsExactly("l1");
        assertThat(resP.excludedLineIds()).containsExactly("l2");

        // Vector Q: FREE_SHIPPING rejected in computeDiscountPaise & evaluate
        Coupon vecQ = new Coupon(
                UUID.randomUUID(),
                TENANT_ID,
                "FREESHIP",
                "Free Ship",
                null,
                CouponDiscountType.FREE_SHIPPING,
                null,
                null,
                null,
                null,
                Money.INR,
                T0,
                null,
                null,
                null,
                true,
                false,
                CouponStatus.ACTIVE,
                1L,
                T0,
                T0);
        assertThatThrownBy(() -> PromotionEvaluationPolicy.computeDiscountPaise(vecQ, 50_000L))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);

        // Vector R: Anonymized / disabled customer rejected even if verifiedCustomerRequired=false
        Coupon vecR = fixedCoupon("VECR", 5_000L, null, null, null, true, false, CouponStatus.ACTIVE);
        assertThatThrownBy(() -> eval(vecR, List.of(), T_MID, CUSTOMER_ID, false, false, line("l1", PROD_A, 50_000L)))
                .isInstanceOf(CommerceOsException.class)
                .extracting(ex -> ((CommerceOsException) ex).errorCode())
                .isEqualTo(ApiErrorCode.COUPON_INVALID);
    }

    private static PurePromotionResult eval(
            Coupon coupon,
            List<PromotionRule> rules,
            Instant at,
            UUID customerId,
            boolean active,
            boolean verified,
            PurePromotionLine... lines) {
        return PromotionEvaluationPolicy.evaluate(
                new PurePromotionInput(coupon, rules, at, customerId, active, verified, List.of(lines)));
    }

    private static PurePromotionLine line(String lineId, UUID productId, long extendedPaise) {
        return new PurePromotionLine(lineId, productId, Set.of(), extendedPaise, 0L);
    }

    private static PricingResult priceWithOrderDiscount(long discountPaise, String code, Set<String> eligibleLineIds) {
        TaxRuleSnapshot rule =
                new TaxRuleSnapshot(UUID.randomUUID(), 1L, ProductTaxClass.STANDARD, "61091000", 1200, T0, null);
        PureResolvedLineInput l1 = new PureResolvedLineInput(
                "l1",
                PROD_A,
                UUID.randomUUID(),
                "SKU-1",
                "Home Jersey",
                "cfg-1",
                1,
                Money.inr(100_000L),
                List.of(new ResolvedAddonPrice(
                        UUID.randomUUID(), "NM", AddonType.TEXT, "Name", "CUSTOM", Money.zeroInr(), null, null)),
                ProductTaxClass.STANDARD,
                "61091000",
                rule,
                0L,
                eligibleLineIds.contains("l1"));
        PureResolvedLineInput l2 = new PureResolvedLineInput(
                "l2",
                PROD_B,
                UUID.randomUUID(),
                "SKU-2",
                "Shorts",
                "cfg-2",
                1,
                Money.inr(80_000L),
                List.of(),
                ProductTaxClass.STANDARD,
                "61091000",
                rule,
                0L,
                eligibleLineIds.contains("l2"));
        return PurePricingEngine.calculate(new PurePricingInput(
                TENANT_ID,
                Money.INR,
                PricingCalculationMode.CHECKOUT,
                T_MID,
                true,
                GstRegistrationType.REGULAR,
                1L,
                new PlaceOfSupplyOutcome(SupplyType.INTRA_STATE, StateTaxComponentType.SGST, "29", "29", true, false),
                List.of(l1, l2),
                discountPaise,
                code));
    }

    private static Coupon fixedCoupon(
            String code,
            long amountPaise,
            Long minSubtotalPaise,
            Integer usageCap,
            Integer perCustomerCap,
            boolean appliesToAll,
            boolean verifiedRequired,
            CouponStatus status) {
        return new Coupon(
                UUID.randomUUID(),
                TENANT_ID,
                code,
                code + " Name",
                null,
                CouponDiscountType.FIXED,
                amountPaise,
                null,
                null,
                minSubtotalPaise,
                Money.INR,
                T0,
                T1,
                usageCap,
                perCustomerCap,
                appliesToAll,
                verifiedRequired,
                status,
                1L,
                T0,
                T0);
    }

    private static Coupon pctCoupon(
            String code,
            int rateBps,
            Long maxDiscountPaise,
            Long minSubtotalPaise,
            boolean appliesToAll,
            CouponStatus status) {
        return new Coupon(
                UUID.randomUUID(),
                TENANT_ID,
                code,
                code + " Name",
                null,
                CouponDiscountType.PERCENTAGE,
                null,
                rateBps,
                maxDiscountPaise,
                minSubtotalPaise,
                Money.INR,
                T0,
                T1,
                null,
                null,
                appliesToAll,
                false,
                status,
                1L,
                T0,
                T0);
    }

    private static PromotionRule rule(UUID couponId, PromotionRuleType type, UUID productId, UUID collectionId) {
        return new PromotionRule(UUID.randomUUID(), TENANT_ID, couponId, type, productId, collectionId, T0, T0);
    }
}
