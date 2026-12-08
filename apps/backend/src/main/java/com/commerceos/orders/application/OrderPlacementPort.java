package com.commerceos.orders.application;

import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.ratelimit.PublicRateLimiter.OutagePolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Transactional application port exported by {@code orders} for persisting immutable commercial
 * order snapshots, allocating atomic order numbers, attaching reservations, and emitting
 * safe audit/outbox records inside caller transactions.
 */
public interface OrderPlacementPort {

    CreatedOrderDraft createPendingPrepaidOrder(CreateOrderCommand command);

    CreatedOrderDraft createPendingCodOrderDraft(CreateOrderCommand command);

    Order finalizeOrderPlacement(FinalizeOrderCommand command);

    String deriveGuestOrderToken(UUID tenantId, UUID orderId, String idempotencyKeyHash);

    String hashGuestOrderToken(UUID tenantId, UUID orderId, String rawGuestOrderToken);

    boolean verifyGuestOrderToken(UUID tenantId, Order order, String rawGuestOrderToken, Instant dbNow);

    Duration guestOrderAccessTtl();

    Duration idempotencyTtl();

    OrderRateLimitConfig orderRateLimitConfig();

    record OrderRateLimitConfig(Duration window, int maxRequestsPerIp, OutagePolicy outagePolicy) {}

    record OrderAddonSnapshotInput(
            UUID addonDefinitionId,
            String addonCodeSnapshot,
            OrderAddonType type,
            String labelSnapshot,
            String inputValue,
            String configurationHashSnapshot,
            int quantity,
            long pricePaise,
            long taxPaise,
            UUID componentVariantIdSnapshot,
            int componentUnitsPerItem) {}

    record OrderLineSnapshotInput(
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
            List<OrderAddonSnapshotInput> addons) {}

    record CreateOrderCommand(
            UUID orderId,
            UUID tenantId,
            UUID customerId,
            UUID quoteId,
            UUID cartId,
            UUID couponId,
            boolean testOrder,
            String guestAccessHash,
            Instant guestAccessExpiresAt,
            String contactSnapshotJson,
            String addressSnapshotJson,
            String policySnapshotJson,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long shippingDiscountPaise,
            long codFeePaise,
            long taxablePaise,
            long cgstPaise,
            long sgstPaise,
            long utgstPaise,
            long igstPaise,
            long taxPaise,
            long grandTotalPaise,
            List<OrderLineSnapshotInput> lines,
            String actorId,
            ActorType actorType,
            String correlationId) {

        public CreateOrderCommand(
                UUID orderId,
                UUID tenantId,
                UUID customerId,
                UUID quoteId,
                UUID cartId,
                UUID couponId,
                boolean testOrder,
                String guestAccessHash,
                Instant guestAccessExpiresAt,
                String contactSnapshotJson,
                String addressSnapshotJson,
                String policySnapshotJson,
                long subtotalPaise,
                long discountPaise,
                long shippingPaise,
                long shippingDiscountPaise,
                long taxablePaise,
                long cgstPaise,
                long sgstPaise,
                long utgstPaise,
                long igstPaise,
                long taxPaise,
                long grandTotalPaise,
                List<OrderLineSnapshotInput> lines,
                String actorId,
                ActorType actorType,
                String correlationId) {
            this(
                    orderId,
                    tenantId,
                    customerId,
                    quoteId,
                    cartId,
                    couponId,
                    testOrder,
                    guestAccessHash,
                    guestAccessExpiresAt,
                    contactSnapshotJson,
                    addressSnapshotJson,
                    policySnapshotJson,
                    subtotalPaise,
                    discountPaise,
                    shippingPaise,
                    shippingDiscountPaise,
                    0L,
                    taxablePaise,
                    cgstPaise,
                    sgstPaise,
                    utgstPaise,
                    igstPaise,
                    taxPaise,
                    grandTotalPaise,
                    lines,
                    actorId,
                    actorType,
                    correlationId);
        }
    }

    record CreatedOrderDraft(Order order, List<OrderItem> items, List<OrderItemAddon> addons, Instant dbNow) {}

    record FinalizeOrderCommand(
            UUID tenantId,
            UUID orderId,
            UUID stockReservationGroupId,
            Instant reservationExpiresAt,
            UUID couponRedemptionId,
            String actorId,
            ActorType actorType,
            String correlationId) {}
}
