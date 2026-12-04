package com.commerceos.checkout.domain;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic exact-paise largest-remainder (Hamilton) allocator using exact {@link BigInteger}
 * rational remainders and stable {@code lineId} ascending tie-breaking (independent of input order).
 */
public final class LargestRemainderAllocator {

    private LargestRemainderAllocator() {}

    public record AllocationBasis(String lineId, long basisPaise, boolean eligible) {}

    private record ShareCalculation(String lineId, long basisPaise, long floorPaise, BigInteger remainder) {}

    public static Map<String, Long> allocate(List<AllocationBasis> bases, long totalDiscountPaise) {
        Objects.requireNonNull(bases, "bases must not be null");
        if (totalDiscountPaise < 0L || totalDiscountPaise > PricingMoneyArithmetic.MAX_SAFE_PAISE) {
            throw CommerceOsException.validationFailed(
                    "Discount amount is out of supported bounds.",
                    List.of(new FieldViolation(
                            "/discount", "Discount must be non-negative and within bounds.", "INVALID_DISCOUNT")));
        }

        Set<String> seenLineIds = new LinkedHashSet<>();
        long totalEligibleBasis = validateAndSumEligibleBasis(bases, seenLineIds);

        Map<String, Long> result = new LinkedHashMap<>(bases.size());
        for (AllocationBasis entry : bases) {
            result.put(entry.lineId(), 0L);
        }
        if (totalDiscountPaise == 0L) {
            return Collections.unmodifiableMap(result);
        }
        if (totalEligibleBasis == 0L || totalDiscountPaise > totalEligibleBasis) {
            throw CommerceOsException.validationFailed(
                    "Order discount exceeds eligible subtotal.",
                    List.of(new FieldViolation(
                            "/discount",
                            "Requested discount ("
                                    + totalDiscountPaise
                                    + " paise) exceeds eligible basis ("
                                    + totalEligibleBasis
                                    + " paise).",
                            "DISCOUNT_EXCEEDS_ELIGIBLE_AMOUNT")));
        }

        BigInteger discountBi = BigInteger.valueOf(totalDiscountPaise);
        BigInteger basisTotalBi = BigInteger.valueOf(totalEligibleBasis);
        List<ShareCalculation> shares = new ArrayList<>();
        long floorSum = 0L;

        for (AllocationBasis entry : bases) {
            if (!entry.eligible() || entry.basisPaise() == 0L) {
                continue;
            }
            BigInteger numerator = discountBi.multiply(BigInteger.valueOf(entry.basisPaise()));
            BigInteger[] divRem = numerator.divideAndRemainder(basisTotalBi);
            long floor = divRem[0].longValueExact();
            floorSum = PricingMoneyArithmetic.checkedAdd(floorSum, floor, "/discount");
            result.put(entry.lineId(), floor);
            shares.add(new ShareCalculation(entry.lineId(), entry.basisPaise(), floor, divRem[1]));
        }

        distributeRemainder(result, shares, totalDiscountPaise - floorSum);
        return Collections.unmodifiableMap(result);
    }

    private static long validateAndSumEligibleBasis(List<AllocationBasis> bases, Set<String> seenLineIds) {
        long totalEligibleBasis = 0L;
        for (AllocationBasis entry : bases) {
            if (entry == null || entry.lineId() == null || entry.lineId().isBlank()) {
                throw CommerceOsException.validationFailed(
                        "Logical lineId is required for discount allocation.",
                        List.of(new FieldViolation("/lines", "lineId must not be blank.", "REQUIRED")));
            }
            if (!seenLineIds.add(entry.lineId())) {
                throw CommerceOsException.validationFailed(
                        "Duplicate logical lineId '" + entry.lineId() + "' is prohibited.",
                        List.of(new FieldViolation(
                                "/lines", "Duplicate lineId: " + entry.lineId(), "DUPLICATE_LINE_ID")));
            }
            PricingMoneyArithmetic.requireSafeNonNegative(entry.basisPaise(), "/lines");
            if (entry.eligible()) {
                totalEligibleBasis =
                        PricingMoneyArithmetic.checkedAdd(totalEligibleBasis, entry.basisPaise(), "/eligibleSubtotal");
            }
        }
        return totalEligibleBasis;
    }

    private static void distributeRemainder(Map<String, Long> result, List<ShareCalculation> shares, long remaining) {
        if (remaining <= 0L) {
            return;
        }
        shares.sort(
                Comparator.comparing(ShareCalculation::remainder).reversed().thenComparing(ShareCalculation::lineId));
        int limit = (int) remaining;
        if (limit > shares.size()) {
            throw new IllegalStateException("Remaining discount paise exceeded eligible share count");
        }
        for (int i = 0; i < limit; i++) {
            ShareCalculation target = shares.get(i);
            long incremented = PricingMoneyArithmetic.checkedAdd(target.floorPaise(), 1L, "/discount");
            if (incremented > target.basisPaise()) {
                throw new IllegalStateException("Allocated discount exceeded line eligible basis");
            }
            result.put(target.lineId(), incremented);
        }
    }
}
