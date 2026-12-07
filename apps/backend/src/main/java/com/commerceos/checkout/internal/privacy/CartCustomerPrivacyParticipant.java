package com.commerceos.checkout.internal.privacy;

import com.commerceos.checkout.domain.Cart;
import com.commerceos.checkout.domain.CartItem;
import com.commerceos.checkout.internal.persistence.CartJdbcRepository;
import com.commerceos.customers.application.CustomerPrivacyParticipant;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Propagates DPDP personal data export and customer anonymization into {@code checkout} shopping
 * carts and personalized line configurations, removing customer linkage and configuration payloads
 * completely while never touching or exposing guest secrets.
 */
@Component
@Order(20)
public class CartCustomerPrivacyParticipant implements CustomerPrivacyParticipant {

    private final CartJdbcRepository cartRepository;

    public CartCustomerPrivacyParticipant(CartJdbcRepository cartRepository) {
        this.cartRepository = Objects.requireNonNull(cartRepository, "cartRepository must not be null");
    }

    @Override
    public String participantName() {
        return "checkout-carts";
    }

    @Override
    public PropagationOutcome onCustomerAnonymized(
            UUID tenantId, UUID customerId, UUID shopperIdentityId, Instant occurredAt) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        Instant effectiveTime = occurredAt != null ? occurredAt : cartRepository.dbClockNow(tenantId);

        List<Cart> lockedCarts = cartRepository.lockAllCustomerCartsForUpdate(tenantId, customerId);
        int deletedItems = cartRepository.deleteAllItemsForCustomer(tenantId, customerId);
        int anonymizedCarts = cartRepository.anonymizeCustomerCarts(tenantId, customerId, effectiveTime);

        String detail = "lockedCarts=" + lockedCarts.size()
                + ",deletedItems=" + deletedItems
                + ",anonymizedCarts=" + anonymizedCarts;
        return new PropagationOutcome(participantName(), PropagationStatus.COMPLETED, detail);
    }

    @Override
    public Optional<PrivacyParticipantExportSection> exportCustomerData(UUID tenantId, UUID customerId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");

        Optional<Cart> activeOpt = cartRepository.findActiveByCustomerId(tenantId, customerId);
        if (activeOpt.isEmpty()) {
            return Optional.of(new PrivacyParticipantExportSection("carts", List.of()));
        }
        Cart cart = activeOpt.get();
        List<CartItem> items = cartRepository.findItemsByCartId(tenantId, cart.id());

        List<Map<String, Object>> exportedItems = new ArrayList<>(items.size());
        for (CartItem item : items) {
            List<Map<String, Object>> selections = item.configuration().stream()
                    .map(s -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("code", s.code());
                        m.put("type", s.type().name());
                        m.put("label", s.labelSnapshot() == null ? "" : s.labelSnapshot());
                        m.put("value", s.normalizedValue());
                        return m;
                    })
                    .toList();
            Map<String, Object> lineMap = new LinkedHashMap<>();
            lineMap.put("itemId", item.id().toString());
            lineMap.put("productId", item.productId().toString());
            lineMap.put("variantId", item.variantId().toString());
            lineMap.put("quantity", item.quantity());
            lineMap.put("configuration", selections);
            lineMap.put("updatedAt", item.updatedAt().toString());
            exportedItems.add(lineMap);
        }

        Map<String, Object> cartRecord = new LinkedHashMap<>();
        cartRecord.put("cartId", cart.id().toString());
        cartRecord.put("status", cart.status().name());
        cartRecord.put("appliedCouponCode", cart.appliedCouponCode());
        cartRecord.put("expiresAt", cart.expiresAt().toString());
        cartRecord.put("updatedAt", cart.updatedAt().toString());
        cartRecord.put("items", exportedItems);
        return Optional.of(new PrivacyParticipantExportSection("carts", List.of(cartRecord)));
    }
}
