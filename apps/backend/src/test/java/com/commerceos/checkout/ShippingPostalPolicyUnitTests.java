package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.checkout.domain.ShippingPostalPolicy;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ShippingPostalPolicyUnitTests {
    @Test
    void detectsExactPinOverlapAndRejectsInvalidPins() {
        assertThat(ShippingPostalPolicy.overlaps(Set.of("110001", "400001"), Set.of("400001")))
                .isTrue();
        assertThat(ShippingPostalPolicy.overlaps(Set.of("110001"), Set.of("400001")))
                .isFalse();
        assertThatThrownBy(() -> ShippingPostalPolicy.validate(Set.of("012345")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShippingPostalPolicy.validate(Set.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
