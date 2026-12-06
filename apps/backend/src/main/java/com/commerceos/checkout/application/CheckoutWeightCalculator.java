package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogReadFacade;
import com.commerceos.checkout.application.CheckoutContextService.CheckoutContext;
import com.commerceos.shared.error.CommerceOsException;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** Computes authoritative physical weight; caller must retain the checkout snapshot transaction. */
@Service
public class CheckoutWeightCalculator {
    private final CatalogReadFacade catalog;

    public CheckoutWeightCalculator(CatalogReadFacade catalog) {
        this.catalog = Objects.requireNonNull(catalog);
    }

    public int calculate(CheckoutContext context) {
        long total = 0;
        try {
            for (var entry : context.inventoryDemand().entrySet()) {
                var variant = catalog.findVariantSnapshot(context.cart().tenantId(), entry.getKey())
                        .filter(v -> v.active() && v.weightG() > 0)
                        .orElseThrow(
                                () -> CommerceOsException.conflict("Authoritative shipment weight is unavailable."));
                total = Math.addExact(
                        total,
                        Math.multiplyExact(
                                (long) variant.weightG(), entry.getValue().longValue()));
            }
            if (total <= 0 || total > Integer.MAX_VALUE) {
                throw CommerceOsException.conflict("Shipment weight exceeds supported bounds.");
            }
            return (int) total;
        } catch (ArithmeticException ex) {
            throw CommerceOsException.conflict("Shipment weight exceeds supported bounds.");
        }
    }
}
