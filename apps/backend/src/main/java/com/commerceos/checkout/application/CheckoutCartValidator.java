package com.commerceos.checkout.application;

import com.commerceos.checkout.application.CartReadFacade.CheckoutCartSnapshot;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Resolves an owned cart and validates aggregate inventory demand.
 * The caller must provide a tenant-bound, repeatable-read transaction for a coherent checkout snapshot.
 */
@Service
public class CheckoutCartValidator {
    private final CartReadFacade carts;
    private final InventoryReadFacade inventory;

    public CheckoutCartValidator(CartReadFacade carts, InventoryReadFacade inventory) {
        this.carts = Objects.requireNonNull(carts);
        this.inventory = Objects.requireNonNull(inventory);
    }

    public CheckoutCartSnapshot validate(UUID tenantId, UUID shopperId, String guestToken, long expectedVersion) {
        CheckoutCartSnapshot cart = carts.findActiveCartSnapshot(tenantId, shopperId, guestToken)
                .orElseThrow(() -> CommerceOsException.notFound("Active cart was not found."));
        var demand = CheckoutDemandPolicy.aggregate(cart, expectedVersion);
        var availability = inventory.findActiveInventoryByVariantIds(tenantId, demand.keySet());
        for (var entry : demand.entrySet()) {
            var item = availability.get(entry.getKey());
            if (item == null || item.available() < entry.getValue()) {
                throw CommerceOsException.of(ApiErrorCode.STOCK_UNAVAILABLE, "Cart inventory is unavailable.");
            }
        }
        return cart;
    }
}
