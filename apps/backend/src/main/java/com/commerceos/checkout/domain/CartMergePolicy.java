package com.commerceos.checkout.domain;

import com.commerceos.shared.security.ShopperCartLoginMergePort.CartMergeWarning;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure deterministic cart merge allocation policy. Combines identical {@code (variantId,
 * configurationHash)} lines, prioritizes existing account items before guest-only additions in
 * stable creation order, enforces max line/unit limits alongside shared base SKU and physical
 * component availability, and emits structured warnings without silent data loss.
 */
public final class CartMergePolicy {

    private CartMergePolicy() {}

    public record ComponentDemandUnit(UUID variantId, int perUnitQuantity) {}

    public record MergeCandidate(
            String lineId,
            UUID productId,
            UUID variantId,
            String configurationHash,
            List<CartStoredSelection> configuration,
            boolean validConfiguration,
            String invalidReasonCode,
            String itemLabel,
            boolean existedInAccount,
            int accountQuantity,
            int guestQuantity,
            List<ComponentDemandUnit> componentRequirements) {

        public MergeCandidate {
            configuration = configuration == null ? List.of() : List.copyOf(configuration);
            componentRequirements = componentRequirements == null ? List.of() : List.copyOf(componentRequirements);
        }

        public int totalRequestedQuantity() {
            return Math.addExact(accountQuantity, guestQuantity);
        }
    }

    public record RetainedMergedLine(
            UUID productId,
            UUID variantId,
            String configurationHash,
            List<CartStoredSelection> configuration,
            int quantity) {}

    public record MergeAllocationResult(List<RetainedMergedLine> retainedLines, List<CartMergeWarning> warnings) {}

    public static MergeAllocationResult allocateMerge(
            List<MergeCandidate> orderedCandidates,
            Map<UUID, Integer> availableByVariantId,
            int maxQuantityPerLine,
            int maxLinesPerCart,
            int maxUnitsPerCart) {
        Objects.requireNonNull(orderedCandidates, "orderedCandidates must not be null");
        Objects.requireNonNull(availableByVariantId, "availableByVariantId must not be null");

        Map<UUID, Integer> remainingStock = new LinkedHashMap<>(availableByVariantId);
        List<RetainedMergedLine> retained = new ArrayList<>();
        List<CartMergeWarning> warnings = new ArrayList<>();
        int remainingCartUnits = maxUnitsPerCart;

        for (MergeCandidate candidate : orderedCandidates) {
            int requestedTotal = candidate.totalRequestedQuantity();
            if (!candidate.validConfiguration()) {
                String code =
                        candidate.invalidReasonCode() == null ? "CONFIGURATION_INVALID" : candidate.invalidReasonCode();
                warnings.add(new CartMergeWarning(
                        candidate.lineId(),
                        candidate.productId(),
                        candidate.variantId(),
                        code,
                        requestedTotal,
                        0,
                        buildInvalidMessage(candidate.itemLabel(), code)));
                continue;
            }

            if (retained.size() >= maxLinesPerCart) {
                warnings.add(new CartMergeWarning(
                        candidate.lineId(),
                        candidate.productId(),
                        candidate.variantId(),
                        "CART_LINE_LIMIT_REACHED",
                        requestedTotal,
                        0,
                        "Cart line limit reached (" + maxLinesPerCart + "); item '" + candidate.itemLabel()
                                + "' could not be retained."));
                continue;
            }

            int afterLineCap = Math.min(requestedTotal, maxQuantityPerLine);
            boolean cappedByLineMax = afterLineCap < requestedTotal;

            Map<UUID, Integer> perUnitVariantDemand = buildPerUnitDemand(candidate);
            StockLimitResult stockLimit =
                    computeMaxUnitsSupportedByStock(perUnitVariantDemand, remainingStock, candidate.variantId());

            int afterCartUnits = Math.min(afterLineCap, Math.max(0, remainingCartUnits));
            boolean cappedByCartUnits = afterCartUnits < afterLineCap;

            int finalQty = Math.min(afterCartUnits, stockLimit.maxSupportedUnits());
            boolean cappedByStock = finalQty < afterCartUnits;

            if (finalQty > 0) {
                for (Map.Entry<UUID, Integer> entry : perUnitVariantDemand.entrySet()) {
                    int consume = Math.multiplyExact(finalQty, entry.getValue());
                    remainingStock.compute(entry.getKey(), (k, v) -> Math.max(0, (v == null ? 0 : v) - consume));
                }
                remainingCartUnits -= finalQty;
                retained.add(new RetainedMergedLine(
                        candidate.productId(),
                        candidate.variantId(),
                        candidate.configurationHash(),
                        candidate.configuration(),
                        finalQty));
            }

            if (finalQty < requestedTotal) {
                String reasonCode = resolveWarningReasonCode(
                        cappedByStock, stockLimit.componentBottleneck(), cappedByCartUnits, cappedByLineMax);
                warnings.add(new CartMergeWarning(
                        candidate.lineId(),
                        candidate.productId(),
                        candidate.variantId(),
                        reasonCode,
                        requestedTotal,
                        finalQty,
                        buildQuantityReductionMessage(candidate.itemLabel(), requestedTotal, finalQty, reasonCode)));
            }
        }

        return new MergeAllocationResult(List.copyOf(retained), List.copyOf(warnings));
    }

    private static Map<UUID, Integer> buildPerUnitDemand(MergeCandidate candidate) {
        Map<UUID, Integer> demand = new LinkedHashMap<>();
        demand.put(candidate.variantId(), 1);
        for (ComponentDemandUnit comp : candidate.componentRequirements()) {
            if (comp.variantId() != null && comp.perUnitQuantity() > 0) {
                demand.merge(comp.variantId(), comp.perUnitQuantity(), Math::addExact);
            }
        }
        return demand;
    }

    private record StockLimitResult(int maxSupportedUnits, boolean componentBottleneck) {}

    private static StockLimitResult computeMaxUnitsSupportedByStock(
            Map<UUID, Integer> perUnitDemand, Map<UUID, Integer> remainingStock, UUID baseVariantId) {
        int minUnits = Integer.MAX_VALUE;
        boolean baseCapped = false;
        boolean componentCapped = false;
        for (Map.Entry<UUID, Integer> entry : perUnitDemand.entrySet()) {
            UUID varId = entry.getKey();
            int perUnit = entry.getValue();
            int available = Math.max(0, remainingStock.getOrDefault(varId, 0));
            int supported = available / perUnit;
            if (supported < minUnits) {
                minUnits = supported;
                baseCapped = varId.equals(baseVariantId);
                componentCapped = !varId.equals(baseVariantId);
            } else if (supported == minUnits && varId.equals(baseVariantId)) {
                baseCapped = true;
            }
        }
        boolean compBottleneck = componentCapped && !baseCapped;
        return new StockLimitResult(minUnits == Integer.MAX_VALUE ? 0 : minUnits, compBottleneck);
    }

    private static String resolveWarningReasonCode(
            boolean cappedByStock, boolean componentBottleneck, boolean cappedByCartUnits, boolean cappedByLineMax) {
        if (cappedByStock) {
            return componentBottleneck ? "COMPONENT_STOCK_UNAVAILABLE" : "INSUFFICIENT_STOCK";
        }
        if (cappedByCartUnits) {
            return "CART_UNIT_LIMIT_REACHED";
        }
        if (cappedByLineMax) {
            return "QUANTITY_CAPPED";
        }
        return "QUANTITY_CAPPED";
    }

    private static String buildInvalidMessage(String itemLabel, String code) {
        String label = (itemLabel == null || itemLabel.isBlank()) ? "Selected item" : itemLabel;
        return switch (code) {
            case "PRODUCT_UNAVAILABLE" -> label + " is no longer available and was removed from your cart.";
            case "VARIANT_UNAVAILABLE" -> label + " option is no longer available and was removed from your cart.";
            default -> label + " configuration is no longer valid and was removed from your cart.";
        };
    }

    private static String buildQuantityReductionMessage(
            String itemLabel, int requested, int retained, String reasonCode) {
        String label = (itemLabel == null || itemLabel.isBlank()) ? "Selected item" : itemLabel;
        if (retained == 0) {
            return label + " is out of stock or exceeds cart capacity (requested " + requested + ", retained 0).";
        }
        return switch (reasonCode) {
            case "COMPONENT_STOCK_UNAVAILABLE" ->
                label + " quantity reduced from " + requested + " to " + retained
                        + " due to add-on stock availability.";
            case "INSUFFICIENT_STOCK" ->
                label + " quantity reduced from " + requested + " to " + retained + " due to available stock.";
            case "CART_UNIT_LIMIT_REACHED", "CART_LINE_LIMIT_REACHED" ->
                label + " quantity reduced from " + requested + " to " + retained + " due to cart unit limits.";
            default -> label + " quantity capped from " + requested + " to " + retained + ".";
        };
    }
}
