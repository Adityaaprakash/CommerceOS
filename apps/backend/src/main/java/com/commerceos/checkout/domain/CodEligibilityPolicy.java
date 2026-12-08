package com.commerceos.checkout.domain;

import java.util.List;
import java.util.Objects;

/**
 * Pure domain policy evaluating Cash on Delivery (COD) eligibility strictly from merchant
 * settings, serviceable shipping zone COD configuration, order-value bounds (merchandise payable
 * plus net shipping before COD fee and ancillary tax), customization rules, and product-level
 * {@code cod_allowed} flags across the entire cart.
 */
public final class CodEligibilityPolicy {

    private CodEligibilityPolicy() {}

    public record CodLineInput(boolean productCodAllowed, boolean hasCustomConfiguration) {}

    public record CodEligibilityDecision(boolean eligible, String rejectionCode, String safeReason) {
        public static CodEligibilityDecision allowed() {
            return new CodEligibilityDecision(true, null, null);
        }

        public static CodEligibilityDecision rejected(String code, String reason) {
            return new CodEligibilityDecision(false, code, reason);
        }
    }

    public static CodEligibilityDecision evaluate(
            boolean storeCodEnabled,
            boolean zoneCodEnabled,
            Long codMinimumPaise,
            Long codMaximumPaise,
            boolean allowCustomItems,
            long codBasisPaise,
            List<CodLineInput> lines) {
        Objects.requireNonNull(lines, "lines must not be null");
        if (!storeCodEnabled) {
            return CodEligibilityDecision.rejected(
                    "COD_STORE_DISABLED", "Cash on Delivery is disabled for this store.");
        }
        if (!zoneCodEnabled) {
            return CodEligibilityDecision.rejected(
                    "COD_ZONE_DISABLED", "Cash on Delivery is not available for the destination PIN zone.");
        }
        if (codMinimumPaise != null && codBasisPaise < codMinimumPaise) {
            return CodEligibilityDecision.rejected(
                    "COD_BELOW_MINIMUM",
                    "Order value is below the minimum Cash on Delivery threshold (" + codMinimumPaise + " paise).");
        }
        if (codMaximumPaise != null && codBasisPaise > codMaximumPaise) {
            return CodEligibilityDecision.rejected(
                    "COD_ABOVE_MAXIMUM",
                    "Order value exceeds the maximum Cash on Delivery limit (" + codMaximumPaise + " paise).");
        }
        if (!allowCustomItems && lines.stream().anyMatch(CodLineInput::hasCustomConfiguration)) {
            return CodEligibilityDecision.rejected(
                    "COD_CUSTOM_ITEMS_NOT_ALLOWED",
                    "Cash on Delivery is not permitted for customized items in this shipping zone.");
        }
        if (lines.stream().anyMatch(line -> !line.productCodAllowed())) {
            return CodEligibilityDecision.rejected(
                    "COD_PRODUCT_NOT_ELIGIBLE", "Cart contains an item that is not eligible for Cash on Delivery.");
        }
        return CodEligibilityDecision.allowed();
    }
}
