package com.commerceos.checkout.domain;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Exact integer-gram shipping calculation for Phase 5D zone rules. */
public final class ShippingRatePolicy {
    private ShippingRatePolicy() {}

    public enum Method {
        FLAT,
        WEIGHT_SLAB
    }

    /** A slab is (minimumExclusiveGrams, maximumInclusiveGrams]. The first slab uses zero minimum. */
    public record WeightSlab(int minimumExclusiveGrams, int maximumInclusiveGrams, long chargePaise) {
        public WeightSlab {
            if (minimumExclusiveGrams < 0 || maximumInclusiveGrams <= minimumExclusiveGrams) {
                throw new IllegalArgumentException("Invalid shipping weight slab bounds.");
            }
            PricingMoneyArithmetic.requireSafeNonNegative(chargePaise, "/rateRules/slabs/chargePaise");
        }

        boolean matches(int grams) {
            return grams > minimumExclusiveGrams && grams <= maximumInclusiveGrams;
        }
    }

    public static long calculate(Method method, long flatChargePaise, List<WeightSlab> slabs, int shipmentWeightGrams) {
        Objects.requireNonNull(method, "method must not be null");
        PricingMoneyArithmetic.requireSafeNonNegative(flatChargePaise, "/rateRules/flatChargePaise");
        if (shipmentWeightGrams <= 0) {
            throw CommerceOsException.validationFailed(
                    "Shipment weight must be positive.",
                    List.of(new FieldViolation(
                            "/shipmentWeightGrams",
                            "Missing or invalid authoritative shipment weight.",
                            "INVALID_WEIGHT")));
        }
        if (method == Method.FLAT) {
            return flatChargePaise;
        }
        List<WeightSlab> normalized = validateSlabs(slabs);
        return normalized.stream()
                .filter(s -> s.matches(shipmentWeightGrams))
                .findFirst()
                .map(WeightSlab::chargePaise)
                .orElseThrow(() -> CommerceOsException.validationFailed(
                        "Shipment weight is not serviceable.",
                        List.of(new FieldViolation(
                                "/shipmentWeightGrams",
                                "No shipping slab covers this shipment weight.",
                                "UNSUPPORTED_WEIGHT"))));
    }

    public static List<WeightSlab> validateSlabs(List<WeightSlab> slabs) {
        if (slabs == null || slabs.isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "Weight-slab shipping requires at least one slab.",
                    List.of(new FieldViolation("/rateRules/slabs", "At least one slab is required.", "REQUIRED")));
        }
        List<WeightSlab> sorted = slabs.stream()
                .sorted(Comparator.comparingInt(WeightSlab::minimumExclusiveGrams))
                .toList();
        int previousMaximum = 0;
        for (WeightSlab slab : sorted) {
            if (slab.minimumExclusiveGrams() != previousMaximum) {
                throw CommerceOsException.validationFailed(
                        "Shipping slabs must be contiguous and deterministic.",
                        List.of(new FieldViolation(
                                "/rateRules/slabs", "Slabs may not overlap or leave gaps.", "INVALID_SLABS")));
            }
            previousMaximum = slab.maximumInclusiveGrams();
        }
        return sorted;
    }

    public static long applyShippingDiscount(long chargePaise, boolean thresholdReached, boolean freeShippingCoupon) {
        PricingMoneyArithmetic.requireSafeNonNegative(chargePaise, "/shippingChargePaise");
        return thresholdReached || freeShippingCoupon ? chargePaise : 0L;
    }
}
