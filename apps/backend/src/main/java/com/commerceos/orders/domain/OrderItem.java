package com.commerceos.orders.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable purchase-time commercial line snapshot with explicit fulfilment/return quantity
 * invariants enforced by {@code BUSINESS_RULES.md} BR-ORDER-02.
 */
public record OrderItem(
        UUID id,
        UUID tenantId,
        UUID orderId,
        UUID productId,
        UUID variantId,
        String cartLineId,
        String productSlugSnapshot,
        String skuSnapshot,
        String titleSnapshot,
        String optionSignatureSnapshot,
        String optionsSnapshotJson,
        String hsnCode,
        String taxClass,
        UUID taxRuleId,
        Long taxRuleVersion,
        int gstRateBps,
        boolean codAllowedSnapshot,
        int orderedQty,
        int allocatedQty,
        int cancelledQty,
        int shippedQty,
        int deliveredQty,
        int returnedQty,
        int replacementQty,
        int refundedQty,
        long unitPricePaise,
        long addonUnitTotalPaise,
        long configuredUnitPricePaise,
        long addonTotalPaise,
        long lineSubtotalPaise,
        long discountPaise,
        long taxablePaise,
        long cgstPaise,
        long sgstPaise,
        long utgstPaise,
        long igstPaise,
        long shippingPaise,
        long lineTotalPaise,
        boolean hasAddons,
        Instant createdAt) {

    public OrderItem {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Objects.requireNonNull(productId, "productId must not be null");
        Objects.requireNonNull(variantId, "variantId must not be null");
        validateSnapshots(
                cartLineId,
                productSlugSnapshot,
                skuSnapshot,
                titleSnapshot,
                optionSignatureSnapshot,
                optionsSnapshotJson,
                taxClass,
                gstRateBps);
        validateQuantities(
                orderedQty,
                allocatedQty,
                cancelledQty,
                shippedQty,
                deliveredQty,
                returnedQty,
                replacementQty,
                refundedQty);
        validateMonetaryAmounts(
                unitPricePaise,
                addonUnitTotalPaise,
                configuredUnitPricePaise,
                addonTotalPaise,
                lineSubtotalPaise,
                discountPaise,
                taxablePaise,
                cgstPaise,
                sgstPaise,
                utgstPaise,
                igstPaise,
                shippingPaise,
                lineTotalPaise);
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }

    private static void validateSnapshots(
            String cartLineId,
            String productSlugSnapshot,
            String skuSnapshot,
            String titleSnapshot,
            String optionSignatureSnapshot,
            String optionsSnapshotJson,
            String taxClass,
            int gstRateBps) {
        requireNonBlank(cartLineId, "cartLineId");
        requireNonBlank(productSlugSnapshot, "productSlugSnapshot");
        requireNonBlank(skuSnapshot, "skuSnapshot");
        requireNonBlank(titleSnapshot, "titleSnapshot");
        Objects.requireNonNull(optionSignatureSnapshot, "optionSignatureSnapshot must not be null");
        requireNonBlank(optionsSnapshotJson, "optionsSnapshotJson");
        requireNonBlank(taxClass, "taxClass");
        if (gstRateBps < 0 || gstRateBps > 10_000) {
            throw new IllegalArgumentException("gstRateBps must be between 0 and 10000");
        }
    }

    private static void validateMonetaryAmounts(
            long unitPricePaise,
            long addonUnitTotalPaise,
            long configuredUnitPricePaise,
            long addonTotalPaise,
            long lineSubtotalPaise,
            long discountPaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long shippingPaise,
            long lineTotalPaise) {
        OrderMoneyPolicy.requireSafeNonNegative(unitPricePaise, "unitPricePaise");
        OrderMoneyPolicy.requireSafeNonNegative(addonUnitTotalPaise, "addonUnitTotalPaise");
        OrderMoneyPolicy.requireSafeNonNegative(configuredUnitPricePaise, "configuredUnitPricePaise");
        if (configuredUnitPricePaise
                != OrderMoneyPolicy.checkedAdd(unitPricePaise, addonUnitTotalPaise, "configuredUnitPricePaise")) {
            throw new IllegalArgumentException(
                    "configuredUnitPricePaise must equal unitPricePaise + addonUnitTotalPaise");
        }
        OrderMoneyPolicy.requireSafeNonNegative(addonTotalPaise, "addonTotalPaise");
        OrderMoneyPolicy.requireSafeNonNegative(lineSubtotalPaise, "lineSubtotalPaise");
        OrderMoneyPolicy.requireSafeNonNegative(discountPaise, "discountPaise");
        if (discountPaise > lineSubtotalPaise) {
            throw new IllegalArgumentException("discountPaise cannot exceed lineSubtotalPaise");
        }
        OrderMoneyPolicy.requireSafeNonNegative(taxablePaise, "taxablePaise");
        OrderMoneyPolicy.requireSafeNonNegative(cgstPaise, "cgstPaise");
        OrderMoneyPolicy.requireSafeNonNegative(sgstPaise, "sgstPaise");
        OrderMoneyPolicy.requireSafeNonNegative(utgstPaise, "utgstPaise");
        OrderMoneyPolicy.requireSafeNonNegative(igstPaise, "igstPaise");
        OrderMoneyPolicy.requireSafeNonNegative(shippingPaise, "shippingPaise");
        OrderMoneyPolicy.requireSafeNonNegative(lineTotalPaise, "lineTotalPaise");
    }

    private static void requireNonBlank(String val, String field) {
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }

    private static void validateQuantities(
            int ordered,
            int allocated,
            int cancelled,
            int shipped,
            int delivered,
            int returned,
            int replacement,
            int refunded) {
        requirePositive(ordered, "orderedQty");
        requireBounded(allocated, 0, ordered, "allocatedQty");
        requireBounded(cancelled, 0, ordered, "cancelledQty");
        if (allocated + cancelled > ordered) {
            throw new IllegalArgumentException("cancelledQty exceeds eligible unallocated/ordered units");
        }
        requireBounded(shipped, 0, allocated, "shippedQty");
        requireBounded(delivered, 0, shipped, "deliveredQty");
        requireBounded(returned, 0, delivered, "returnedQty");
        requireBounded(replacement, 0, returned, "replacementQty");
        requireBounded(refunded, 0, ordered, "refundedQty");
    }

    private static void requirePositive(int value, String field) {
        if (value <= 0) {
            throw new IllegalArgumentException(field + " must be > 0");
        }
    }

    private static void requireBounded(int value, int min, int max, String field) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(field + " out of range");
        }
    }

    public long lineTaxTotalPaise() {
        long cgstSgst = OrderMoneyPolicy.checkedAdd(cgstPaise, sgstPaise, "cgst+sgst");
        long utgstIgst = OrderMoneyPolicy.checkedAdd(utgstPaise, igstPaise, "utgst+igst");
        return OrderMoneyPolicy.checkedAdd(cgstSgst, utgstIgst, "lineTaxTotal");
    }
}
