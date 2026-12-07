package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.catalog.application.CatalogAddonDtos.ComponentRequirement;
import com.commerceos.checkout.domain.CartStoredSelection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Minimal read contract exported by {@code checkout :: application} so Phase 5D checkout quotes
 * and future workflows consume validated cart state without accessing cart persistence internals.
 */
public interface CartReadFacade {

    Optional<CheckoutCartSnapshot> findActiveCartSnapshot(
            UUID tenantId, UUID shopperIdentityId, String rawGuestCartToken);

    record CheckoutCartSnapshot(
            UUID cartId,
            UUID tenantId,
            boolean guestCart,
            UUID customerId,
            String guestTokenHash,
            long cartVersion,
            String appliedCouponCode,
            int unavailableLineCount,
            List<CheckoutCartLineSnapshot> lines) {

        public CheckoutCartSnapshot {
            if (unavailableLineCount < 0) {
                throw new IllegalArgumentException("unavailableLineCount must be non-negative.");
            }
            lines = lines == null ? List.of() : List.copyOf(lines);
        }

        public CheckoutCartSnapshot(
                UUID cartId,
                UUID tenantId,
                boolean guestCart,
                UUID customerId,
                long cartVersion,
                String appliedCouponCode,
                int unavailableLineCount,
                List<CheckoutCartLineSnapshot> lines) {
            this(
                    cartId,
                    tenantId,
                    guestCart,
                    customerId,
                    null,
                    cartVersion,
                    appliedCouponCode,
                    unavailableLineCount,
                    lines);
        }
    }

    record CheckoutCartLineSnapshot(
            UUID itemId,
            UUID productId,
            UUID variantId,
            String sku,
            int quantity,
            String configurationHash,
            List<CartStoredSelection> storedConfiguration,
            List<AddonSelectionInput> selectionInputs,
            List<ComponentRequirement> componentRequirements) {

        public CheckoutCartLineSnapshot {
            storedConfiguration = storedConfiguration == null ? List.of() : List.copyOf(storedConfiguration);
            selectionInputs = selectionInputs == null ? List.of() : List.copyOf(selectionInputs);
            componentRequirements = componentRequirements == null ? List.of() : List.copyOf(componentRequirements);
        }
    }
}
