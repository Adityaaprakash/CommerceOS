package com.commerceos.checkout.domain;

import com.commerceos.catalog.domain.AddonType;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.PlaceOfSupplyOutcome;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.StateTaxComponentType;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.SupplyType;
import com.commerceos.shared.money.Money;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable domain calculation input and output models for the pure Phase 5A pricing and India GST engine.
 */
public final class PricingDomainModels {

    private PricingDomainModels() {}

    public enum PricingCalculationMode {
        CHECKOUT,
        STOREFRONT_PREVIEW,
        MERCHANT_PREVIEW
    }

    public enum TaxTreatment {
        REGULAR_TAXABLE,
        REGULAR_EXEMPT,
        REGULAR_ZERO_RATED,
        UNREGISTERED_ZERO,
        COMPOSITION_BILL_OF_SUPPLY
    }

    public record ResolvedAddonPrice(
            UUID addonId,
            String code,
            AddonType type,
            String label,
            String normalizedValue,
            Money unitPrice,
            UUID componentVariantId,
            String componentSku) {

        public ResolvedAddonPrice {
            Objects.requireNonNull(addonId, "addonId must not be null");
            Objects.requireNonNull(code, "code must not be null");
            Objects.requireNonNull(type, "type must not be null");
            Objects.requireNonNull(label, "label must not be null");
            Objects.requireNonNull(normalizedValue, "normalizedValue must not be null");
            Objects.requireNonNull(unitPrice, "unitPrice must not be null");
        }
    }

    public record TaxRuleSnapshot(
            UUID ruleId,
            long version,
            ProductTaxClass taxClass,
            String ruleHsnCode,
            int gstRateBps,
            Instant effectiveFrom,
            Instant effectiveTo) {}

    public record TaxBreakdown(
            Money cgst,
            Money sgst,
            Money utgst,
            Money igst,
            Money totalTax,
            int gstRateBps,
            SupplyType supplyType,
            StateTaxComponentType stateComponentType,
            TaxTreatment taxTreatment,
            boolean taxInclusive,
            boolean taxEstimated) {

        public TaxBreakdown {
            Objects.requireNonNull(cgst, "cgst must not be null");
            Objects.requireNonNull(sgst, "sgst must not be null");
            Objects.requireNonNull(utgst, "utgst must not be null");
            Objects.requireNonNull(igst, "igst must not be null");
            Objects.requireNonNull(totalTax, "totalTax must not be null");
            Objects.requireNonNull(supplyType, "supplyType must not be null");
            Objects.requireNonNull(stateComponentType, "stateComponentType must not be null");
            Objects.requireNonNull(taxTreatment, "taxTreatment must not be null");
        }
    }

    public record PureResolvedLineInput(
            String lineId,
            UUID productId,
            UUID variantId,
            String sku,
            String productTitle,
            String configurationHash,
            int quantity,
            Money baseUnitPrice,
            List<ResolvedAddonPrice> addons,
            ProductTaxClass taxClass,
            String hsnCode,
            TaxRuleSnapshot matchedRule,
            long lineDiscountPaise,
            boolean eligibleForOrderDiscount) {

        public PureResolvedLineInput {
            addons = addons == null ? List.of() : List.copyOf(addons);
        }
    }

    public record PurePricingInput(
            UUID tenantId,
            String currency,
            PricingCalculationMode mode,
            Instant calculatedAt,
            boolean taxInclusivePricing,
            GstRegistrationType gstRegistrationType,
            long taxSettingsVersion,
            PlaceOfSupplyOutcome placeOfSupply,
            List<PureResolvedLineInput> lines,
            long orderDiscountPaise,
            String trustedDiscountReference) {

        public PurePricingInput {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    public record PricingLineResult(
            String lineId,
            UUID productId,
            UUID variantId,
            String sku,
            String productTitle,
            String configurationHash,
            int quantity,
            Money baseUnitPrice,
            List<ResolvedAddonPrice> addons,
            Money addonUnitTotal,
            Money configuredUnitPrice,
            Money extendedLineAmount,
            Money lineDiscountAmount,
            Money allocatedOrderDiscountAmount,
            Money totalDiscountAmount,
            Money taxableAmount,
            ProductTaxClass taxClass,
            String hsnCode,
            TaxRuleSnapshot appliedTaxRule,
            TaxBreakdown taxBreakdown,
            Money finalLinePayable) {

        public PricingLineResult {
            addons = addons == null ? List.of() : List.copyOf(addons);
        }
    }

    public record PricingResult(
            UUID tenantId,
            String currency,
            PricingCalculationMode mode,
            Instant calculatedAt,
            boolean authoritative,
            boolean taxInclusivePricing,
            GstRegistrationType gstRegistrationType,
            long taxSettingsVersion,
            PlaceOfSupplyOutcome placeOfSupply,
            List<PricingLineResult> lines,
            Money baseMerchandiseSubtotal,
            Money addonSubtotal,
            Money configuredMerchandiseSubtotal,
            Money totalLineDiscount,
            Money totalOrderDiscount,
            Money totalDiscount,
            Money totalTaxableAmount,
            Money totalCgst,
            Money totalSgst,
            Money totalUtgst,
            Money totalIgst,
            Money totalGst,
            Money finalPayableAmount,
            String trustedDiscountReference) {

        public PricingResult {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    /**
     * Reusable GST calculation result for future Phase 5D shipping and COD ancillary charges.
     */
    public record AncillaryChargeTaxResult(
            Money baseCharge, Money taxableAmount, TaxBreakdown taxBreakdown, Money finalPayable) {}
}
