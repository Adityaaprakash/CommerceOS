package com.commerceos.checkout.application;

import com.commerceos.catalog.application.CatalogAddonDtos.AddonSelectionInput;
import com.commerceos.checkout.domain.PricingDomainModels.PricingCalculationMode;
import com.commerceos.shared.money.Money;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Public application command contracts for authoritative server-side pricing calculations.
 * Zero client-supplied prices, tax rates, or tax overrides are accepted.
 */
public final class PricingModels {

    private PricingModels() {}

    public record PricingLineCommand(
            String lineId,
            UUID productId,
            UUID variantId,
            int quantity,
            List<AddonSelectionInput> addonSelections,
            Money lineDiscount,
            boolean eligibleForOrderDiscount) {

        public PricingLineCommand {
            Objects.requireNonNull(lineId, "lineId must not be null");
            Objects.requireNonNull(productId, "productId must not be null");
            Objects.requireNonNull(variantId, "variantId must not be null");
            addonSelections = addonSelections == null ? List.of() : List.copyOf(addonSelections);
            lineDiscount = lineDiscount == null ? Money.zeroInr() : lineDiscount;
        }

        public PricingLineCommand(
                String lineId,
                UUID productId,
                UUID variantId,
                int quantity,
                List<AddonSelectionInput> addonSelections) {
            this(lineId, productId, variantId, quantity, addonSelections, Money.zeroInr(), true);
        }
    }

    public record PricingDiscountInput(Money orderDiscountAmount, String discountReference) {

        public PricingDiscountInput {
            orderDiscountAmount = orderDiscountAmount == null ? Money.zeroInr() : orderDiscountAmount;
        }

        public static PricingDiscountInput none() {
            return new PricingDiscountInput(Money.zeroInr(), null);
        }
    }

    public record PricingCommand(
            UUID tenantId,
            PricingCalculationMode mode,
            List<PricingLineCommand> lines,
            UUID customerId,
            UUID destinationAddressId,
            String destinationStateCode,
            PricingDiscountInput discount,
            Instant effectiveAsOf) {

        public PricingCommand {
            Objects.requireNonNull(tenantId, "tenantId must not be null");
            Objects.requireNonNull(mode, "mode must not be null");
            lines = lines == null ? List.of() : List.copyOf(lines);
            discount = discount == null ? PricingDiscountInput.none() : discount;
        }
    }
}
