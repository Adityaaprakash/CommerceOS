package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.checkout.domain.CodEligibilityPolicy;
import com.commerceos.checkout.domain.CodEligibilityPolicy.CodLineInput;
import java.util.List;
import org.junit.jupiter.api.Test;

class CodEligibilityPolicyUnitTests {

    @Test
    void enforcesAllEligibilityBoundariesAndMixedCartFlags() {
        List<CodLineInput> plainLines = List.of(new CodLineInput(true, false), new CodLineInput(true, false));

        assertThat(CodEligibilityPolicy.evaluate(false, true, 10_000L, 500_000L, true, 50_000L, plainLines))
                .satisfies(d -> {
                    assertThat(d.eligible()).isFalse();
                    assertThat(d.rejectionCode()).isEqualTo("COD_STORE_DISABLED");
                });

        assertThat(CodEligibilityPolicy.evaluate(true, false, 10_000L, 500_000L, true, 50_000L, plainLines))
                .satisfies(d -> {
                    assertThat(d.eligible()).isFalse();
                    assertThat(d.rejectionCode()).isEqualTo("COD_ZONE_DISABLED");
                });

        assertThat(CodEligibilityPolicy.evaluate(true, true, 10_000L, 500_000L, true, 9_999L, plainLines))
                .satisfies(d -> {
                    assertThat(d.eligible()).isFalse();
                    assertThat(d.rejectionCode()).isEqualTo("COD_BELOW_MINIMUM");
                });
        assertThat(CodEligibilityPolicy.evaluate(true, true, 10_000L, 500_000L, true, 10_000L, plainLines)
                        .eligible())
                .isTrue();

        assertThat(CodEligibilityPolicy.evaluate(true, true, 10_000L, 500_000L, true, 500_000L, plainLines)
                        .eligible())
                .isTrue();
        assertThat(CodEligibilityPolicy.evaluate(true, true, 10_000L, 500_000L, true, 500_001L, plainLines))
                .satisfies(d -> {
                    assertThat(d.eligible()).isFalse();
                    assertThat(d.rejectionCode()).isEqualTo("COD_ABOVE_MAXIMUM");
                });

        List<CodLineInput> customLines = List.of(new CodLineInput(true, false), new CodLineInput(true, true));
        assertThat(CodEligibilityPolicy.evaluate(true, true, null, null, false, 50_000L, customLines))
                .satisfies(d -> {
                    assertThat(d.eligible()).isFalse();
                    assertThat(d.rejectionCode()).isEqualTo("COD_CUSTOM_ITEMS_NOT_ALLOWED");
                });
        assertThat(CodEligibilityPolicy.evaluate(true, true, null, null, true, 50_000L, customLines)
                        .eligible())
                .isTrue();

        List<CodLineInput> mixedIneligible = List.of(new CodLineInput(true, false), new CodLineInput(false, false));
        assertThat(CodEligibilityPolicy.evaluate(true, true, null, null, true, 50_000L, mixedIneligible))
                .satisfies(d -> {
                    assertThat(d.eligible()).isFalse();
                    assertThat(d.rejectionCode()).isEqualTo("COD_PRODUCT_NOT_ELIGIBLE");
                });
    }
}
