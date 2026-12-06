package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.catalog.application.CatalogAddonDtos.ComponentRequirement;
import com.commerceos.checkout.application.CartReadFacade.CheckoutCartLineSnapshot;
import com.commerceos.checkout.application.CartReadFacade.CheckoutCartSnapshot;
import com.commerceos.checkout.application.CheckoutDemandPolicy;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CheckoutDemandPolicyUnitTests {
    @Test
    void aggregatesSharedBaseAndComponentDemandAndRejectsIncompleteCarts() {
        UUID tenant = UUID.randomUUID();
        UUID variant = UUID.randomUUID();
        UUID shared = UUID.randomUUID();
        var line = new CheckoutCartLineSnapshot(
                UUID.randomUUID(),
                UUID.randomUUID(),
                variant,
                "sku",
                2,
                "hash",
                List.of(),
                List.of(),
                List.of(new ComponentRequirement(shared, "component", 2)));
        var second = new CheckoutCartLineSnapshot(
                UUID.randomUUID(), UUID.randomUUID(), shared, "component", 1, "hash", List.of(), List.of(), List.of());
        var cart = new CheckoutCartSnapshot(UUID.randomUUID(), tenant, true, null, 4, null, 0, List.of(line, second));
        assertThat(CheckoutDemandPolicy.aggregate(cart, 4))
                .containsEntry(variant, 2)
                .containsEntry(shared, 5);
        assertThatThrownBy(() -> CheckoutDemandPolicy.aggregate(cart, 3)).isInstanceOf(RuntimeException.class);
        var incomplete = new CheckoutCartSnapshot(cart.cartId(), tenant, true, null, 4, null, 1, List.of(line));
        assertThatThrownBy(() -> CheckoutDemandPolicy.aggregate(incomplete, 4)).isInstanceOf(RuntimeException.class);
    }
}
