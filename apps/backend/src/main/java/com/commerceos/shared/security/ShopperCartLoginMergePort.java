package com.commerceos.shared.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.UUID;

/**
 * Shared SPI allowing {@code identity} shopper login to trigger deterministic guest-to-account cart
 * merging in {@code checkout} without inverting the 11-module Spring Modulith dependency DAG.
 */
public interface ShopperCartLoginMergePort {

    CartMergeSummary mergeGuestCartOnLogin(
            UUID tenantId,
            UUID shopperIdentityId,
            String rawGuestCartToken,
            HttpServletRequest request,
            HttpServletResponse response);

    record CartMergeWarning(
            String lineId,
            UUID productId,
            UUID variantId,
            String reasonCode,
            int requestedQuantity,
            int retainedQuantity,
            String message) {

        public CartMergeWarning {
            lineId = lineId == null ? "" : lineId;
            reasonCode = reasonCode == null ? "" : reasonCode;
            message = message == null ? "" : message;
        }
    }

    record CartMergeSummary(
            boolean attempted,
            boolean merged,
            UUID cartId,
            long cartVersion,
            List<CartMergeWarning> warnings,
            boolean guestTokenCleared) {

        public CartMergeSummary {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }

        public static CartMergeSummary empty() {
            return new CartMergeSummary(false, false, null, 0L, List.of(), false);
        }
    }
}
