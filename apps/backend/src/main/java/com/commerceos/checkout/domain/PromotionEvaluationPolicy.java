package com.commerceos.checkout.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Pure side-effect-free promotion eligibility evaluation and deterministic discount calculation
 * engine implementing BR-PROMO-01 through BR-PROMO-03.
 */
public final class PromotionEvaluationPolicy {

    private static final BigDecimal BPS_DENOMINATOR = BigDecimal.valueOf(10_000L);

    private PromotionEvaluationPolicy() {}

    public record PurePromotionLine(
            String lineId,
            UUID productId,
            Set<UUID> publishedCollectionIds,
            long extendedLinePaise,
            long lineDiscountPaise) {

        public PurePromotionLine {
            Objects.requireNonNull(lineId, "lineId must not be null");
            Objects.requireNonNull(productId, "productId must not be null");
            publishedCollectionIds = publishedCollectionIds == null ? Set.of() : Set.copyOf(publishedCollectionIds);
        }

        public long remainingEligibleAmountPaise() {
            return PricingMoneyArithmetic.checkedSubtract(extendedLinePaise, lineDiscountPaise, "/lines");
        }
    }

    public record PurePromotionInput(
            Coupon coupon,
            List<PromotionRule> rules,
            Instant evaluationTime,
            UUID customerId,
            boolean customerActive,
            boolean customerEmailVerified,
            List<PurePromotionLine> lines) {

        public PurePromotionInput {
            Objects.requireNonNull(coupon, "coupon must not be null");
            rules = rules == null ? List.of() : List.copyOf(rules);
            Objects.requireNonNull(evaluationTime, "evaluationTime must not be null");
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    public record PurePromotionResult(
            UUID couponId,
            String normalizedCode,
            long couponVersion,
            CouponDiscountType discountType,
            long eligibleBasisPaise,
            long discountAmountPaise,
            List<String> eligibleLineIds,
            List<String> excludedLineIds) {}

    public static void assertSingleCouponOnly(List<String> rawCouponCodes) {
        if (rawCouponCodes != null && rawCouponCodes.size() > 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.COUPON_INVALID, "Only one coupon may be applied per order in v1.");
        }
    }

    public static PurePromotionResult evaluate(PurePromotionInput input) {
        Objects.requireNonNull(input, "input must not be null");
        Coupon coupon = input.coupon();
        validateCouponPreconditions(coupon, input);

        ScopeRules scope = extractScope(input.rules());
        List<PurePromotionLine> sortedLines = input.lines().stream()
                .sorted(Comparator.comparing(PurePromotionLine::lineId))
                .toList();
        if (sortedLines.isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "At least one merchandise line is required.",
                    List.of(new FieldViolation("/lines", "Lines must not be empty.", "EMPTY_LINES")));
        }

        List<String> eligibleIds = new ArrayList<>();
        List<String> excludedIds = new ArrayList<>();
        long eligibleBasis = 0L;
        for (PurePromotionLine line : sortedLines) {
            long remaining = line.remainingEligibleAmountPaise();
            if (isLineEligible(coupon.appliesToAll(), scope, line.productId(), line.publishedCollectionIds())) {
                eligibleIds.add(line.lineId());
                eligibleBasis = PricingMoneyArithmetic.checkedAdd(eligibleBasis, remaining, "/eligibleBasisPaise");
            } else {
                excludedIds.add(line.lineId());
            }
        }

        if (eligibleIds.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.COUPON_INVALID, "Coupon does not apply to any merchandise in the cart.");
        }
        if (coupon.minSubtotalPaise() != null && eligibleBasis < coupon.minSubtotalPaise()) {
            throw CommerceOsException.of(
                    ApiErrorCode.COUPON_INVALID, "Eligible merchandise subtotal is below coupon minimum spend.");
        }

        long discountAmountPaise = computeDiscountPaise(coupon, eligibleBasis);
        return new PurePromotionResult(
                coupon.id(),
                coupon.normalizedCode(),
                coupon.version(),
                coupon.discountType(),
                eligibleBasis,
                discountAmountPaise,
                List.copyOf(eligibleIds),
                List.copyOf(excludedIds));
    }

    public static long computeDiscountPaise(Coupon coupon, long eligibleBasisPaise) {
        PricingMoneyArithmetic.requireSafeNonNegative(eligibleBasisPaise, "/eligibleBasisPaise");
        if (coupon.discountType() == CouponDiscountType.FREE_SHIPPING) {
            throw CommerceOsException.of(
                    ApiErrorCode.COUPON_INVALID, "FREE_SHIPPING coupons require Phase 5D shipping charges.");
        }
        if (eligibleBasisPaise == 0L) {
            return 0L;
        }
        if (coupon.discountType() == CouponDiscountType.FIXED) {
            long configured = Objects.requireNonNull(coupon.discountAmountPaise(), "discountAmountPaise required");
            return Math.min(configured, eligibleBasisPaise);
        }
        int rateBps = Objects.requireNonNull(coupon.discountRateBps(), "discountRateBps required");
        if (rateBps <= 0 || rateBps > CouponInputPolicy.MAX_RATE_BPS) {
            throw new IllegalArgumentException("discountRateBps out of bounds: " + rateBps);
        }
        long calculated = BigDecimal.valueOf(eligibleBasisPaise)
                .multiply(BigDecimal.valueOf(rateBps))
                .divide(BPS_DENOMINATOR, 0, RoundingMode.HALF_UP)
                .longValueExact();
        if (coupon.maxDiscountPaise() != null) {
            calculated = Math.min(calculated, coupon.maxDiscountPaise());
        }
        return Math.min(calculated, eligibleBasisPaise);
    }

    private static void validateCouponPreconditions(Coupon coupon, PurePromotionInput input) {
        validateCouponScheduleAndStatus(coupon, input.evaluationTime());
        validateCustomerEligibility(coupon, input);
    }

    private static void validateCouponScheduleAndStatus(Coupon coupon, Instant now) {
        if (!Money.INR.equals(coupon.currency())) {
            throw CommerceOsException.of(ApiErrorCode.COUPON_INVALID, "Unsupported coupon currency.");
        }
        if (coupon.discountType() == CouponDiscountType.FREE_SHIPPING) {
            throw CommerceOsException.of(
                    ApiErrorCode.COUPON_INVALID, "FREE_SHIPPING coupons are not eligible until Phase 5D.");
        }
        if (coupon.status() != CouponStatus.ACTIVE) {
            throw CommerceOsException.of(ApiErrorCode.COUPON_INVALID, "Coupon is not active.");
        }
        if (now.isBefore(coupon.validFrom()) || (coupon.validUntil() != null && !now.isBefore(coupon.validUntil()))) {
            throw CommerceOsException.of(ApiErrorCode.COUPON_INVALID, "Coupon is outside its validity schedule.");
        }
    }

    private static void validateCustomerEligibility(Coupon coupon, PurePromotionInput input) {
        boolean requiresVerified = coupon.verifiedCustomerRequired() || coupon.perCustomerCap() != null;
        if (requiresVerified
                && (input.customerId() == null || !input.customerActive() || !input.customerEmailVerified())) {
            throw CommerceOsException.of(
                    ApiErrorCode.COUPON_INVALID, "Verified customer account is required to apply this coupon.");
        }
        if (input.customerId() != null && !input.customerActive()) {
            throw CommerceOsException.of(ApiErrorCode.COUPON_INVALID, "Customer profile is disabled or anonymized.");
        }
    }

    private static boolean isLineEligible(
            boolean appliesToAll, ScopeRules scope, UUID productId, Set<UUID> productCollections) {
        if (scope.excludeProducts.contains(productId)) {
            return false;
        }
        for (UUID colId : productCollections) {
            if (scope.excludeCollections.contains(colId)) {
                return false;
            }
        }
        if (appliesToAll) {
            return true;
        }
        if (scope.includeProducts.contains(productId)) {
            return true;
        }
        for (UUID colId : productCollections) {
            if (scope.includeCollections.contains(colId)) {
                return true;
            }
        }
        return false;
    }

    private static ScopeRules extractScope(List<PromotionRule> rules) {
        Set<UUID> incProd = new LinkedHashSet<>();
        Set<UUID> excProd = new LinkedHashSet<>();
        Set<UUID> incCol = new LinkedHashSet<>();
        Set<UUID> excCol = new LinkedHashSet<>();
        for (PromotionRule rule : rules) {
            switch (rule.ruleType()) {
                case INCLUDE_PRODUCT -> incProd.add(rule.productId());
                case EXCLUDE_PRODUCT -> excProd.add(rule.productId());
                case INCLUDE_COLLECTION -> incCol.add(rule.collectionId());
                case EXCLUDE_COLLECTION -> excCol.add(rule.collectionId());
            }
        }
        return new ScopeRules(incProd, excProd, incCol, excCol);
    }

    private record ScopeRules(
            Set<UUID> includeProducts,
            Set<UUID> excludeProducts,
            Set<UUID> includeCollections,
            Set<UUID> excludeCollections) {}
}
