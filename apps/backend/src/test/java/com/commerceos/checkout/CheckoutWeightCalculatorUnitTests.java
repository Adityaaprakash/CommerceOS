package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.catalog.application.CatalogReadFacade.VariantSnapshot;
import com.commerceos.checkout.application.CartReadFacade.CheckoutCartSnapshot;
import com.commerceos.checkout.application.CheckoutContextService.CheckoutContext;
import com.commerceos.checkout.application.CheckoutWeightCalculator;
import com.commerceos.shared.error.CommerceOsException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CheckoutWeightCalculatorUnitTests {
    @Test
    void rejectsMissingWeightsAndOverflow() {
        var catalog = mock(CatalogReadFacade.class);
        var calculator = new CheckoutWeightCalculator(catalog);
        var tenant = UUID.randomUUID();
        var variant = UUID.randomUUID();
        var cart = new CheckoutCartSnapshot(UUID.randomUUID(), tenant, true, null, 1, null, 0, List.of());
        var context = new CheckoutContext(
                cart, null, null, null, UUID.randomUUID(), 1, null, Map.of(variant, Integer.MAX_VALUE));
        when(catalog.findVariantSnapshot(tenant, variant)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> calculator.calculate(context))
                .isInstanceOf(CommerceOsException.class)
                .hasMessageContaining("weight is unavailable");
        when(catalog.findVariantSnapshot(tenant, variant))
                .thenReturn(Optional.of(new VariantSnapshot(
                        variant, tenant, UUID.randomUUID(), "SKU", "signature", 1, "INR", true, 1000000)));
        assertThatThrownBy(() -> calculator.calculate(context))
                .isInstanceOf(CommerceOsException.class)
                .hasMessageContaining("exceeds supported bounds");
    }
}
