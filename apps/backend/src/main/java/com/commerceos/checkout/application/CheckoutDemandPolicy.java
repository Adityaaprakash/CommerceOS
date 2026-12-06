package com.commerceos.checkout.application;

import com.commerceos.checkout.application.CartReadFacade.CheckoutCartLineSnapshot;
import com.commerceos.checkout.application.CartReadFacade.CheckoutCartSnapshot;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Complete-cart validation and checked aggregation of base and component stock demand. */
public final class CheckoutDemandPolicy {
    private CheckoutDemandPolicy() {}

    public static Map<UUID, Integer> aggregate(CheckoutCartSnapshot cart, long expectedVersion) {
        if (cart.cartVersion() != expectedVersion) {
            throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Cart version changed.");
        }
        if (cart.unavailableLineCount() != 0 || cart.lines().isEmpty()) {
            throw CommerceOsException.conflict("Cart is empty or contains unavailable merchandise.");
        }
        Map<UUID, Integer> demand = new LinkedHashMap<>();
        try {
            for (CheckoutCartLineSnapshot line : cart.lines()) {
                if (line.quantity() <= 0 || line.variantId() == null) {
                    throw CommerceOsException.conflict("Cart contains an invalid line.");
                }
                demand.merge(line.variantId(), line.quantity(), Math::addExact);
                for (var component : line.componentRequirements()) {
                    if (component.componentVariantId() == null || component.quantity() <= 0) {
                        throw CommerceOsException.conflict("Cart contains an invalid component.");
                    }
                    demand.merge(
                            component.componentVariantId(),
                            Math.multiplyExact(line.quantity(), component.quantity()),
                            Math::addExact);
                }
            }
        } catch (ArithmeticException ex) {
            throw CommerceOsException.conflict("Cart stock demand exceeds supported bounds.");
        }
        return Map.copyOf(demand);
    }
}
