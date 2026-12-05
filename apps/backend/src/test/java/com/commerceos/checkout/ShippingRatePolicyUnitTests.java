package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.checkout.domain.ShippingRatePolicy;
import com.commerceos.checkout.domain.ShippingRatePolicy.Method;
import com.commerceos.checkout.domain.ShippingRatePolicy.WeightSlab;
import java.util.List;
import org.junit.jupiter.api.Test;

class ShippingRatePolicyUnitTests {

    private static final List<WeightSlab> SLABS = List.of(
            new WeightSlab(0, 500, 5_900), new WeightSlab(500, 1_000, 8_900), new WeightSlab(1_000, 2_000, 12_900));

    @Test
    void selectsExactInclusiveUpperBoundariesWithoutFloatingPointArithmetic() {
        assertThat(ShippingRatePolicy.calculate(Method.WEIGHT_SLAB, 0, SLABS, 499))
                .isEqualTo(5_900);
        assertThat(ShippingRatePolicy.calculate(Method.WEIGHT_SLAB, 0, SLABS, 500))
                .isEqualTo(5_900);
        assertThat(ShippingRatePolicy.calculate(Method.WEIGHT_SLAB, 0, SLABS, 501))
                .isEqualTo(8_900);
        assertThat(ShippingRatePolicy.calculate(Method.WEIGHT_SLAB, 0, SLABS, 1_000))
                .isEqualTo(8_900);
        assertThat(ShippingRatePolicy.calculate(Method.WEIGHT_SLAB, 0, SLABS, 1_001))
                .isEqualTo(12_900);
    }

    @Test
    void rejectsWeightsOutsideConfiguredSlabsAndAmbiguousSlabLayouts() {
        assertThatThrownBy(() -> ShippingRatePolicy.calculate(Method.WEIGHT_SLAB, 0, SLABS, 2_001))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> ShippingRatePolicy.validateSlabs(
                        List.of(new WeightSlab(0, 500, 1), new WeightSlab(600, 900, 1))))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void appliesThresholdOrCouponOnlyAsAShippingDiscount() {
        assertThat(ShippingRatePolicy.applyShippingDiscount(7_900, false, false))
                .isZero();
        assertThat(ShippingRatePolicy.applyShippingDiscount(7_900, true, false)).isEqualTo(7_900);
        assertThat(ShippingRatePolicy.applyShippingDiscount(7_900, false, true)).isEqualTo(7_900);
    }
}
