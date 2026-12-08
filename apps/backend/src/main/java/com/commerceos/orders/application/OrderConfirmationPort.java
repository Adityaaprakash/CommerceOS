package com.commerceos.orders.application;

import com.commerceos.orders.domain.Order;
import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.UUID;

/**
 * Authoritative commercial order confirmation and ADR-011 late-capture recovery port exported by
 * {@code orders} for {@code payments} and {@code checkout}.
 */
public interface OrderConfirmationPort {

    OrderCaptureConfirmationOutcome confirmActiveOrRecoverLateCapture(OrderCaptureConfirmationCommand command);

    Order confirmCodOrder(CodOrderConfirmationCommand command);

    void markOrderPaymentException(
            UUID tenantId, UUID orderId, String reason, ActorType actorType, String actorId, String correlationId);

    record CodOrderConfirmationCommand(
            UUID tenantId,
            UUID orderId,
            UUID stockReservationGroupId,
            Instant reservationExpiresAt,
            UUID couponRedemptionId,
            ActorType actorType,
            String actorId,
            String correlationId) {}

    record OrderCaptureConfirmationCommand(
            UUID tenantId,
            UUID orderId,
            long capturedAmountPaise,
            String currency,
            UUID paymentAttemptId,
            String providerPaymentId,
            ActorType actorType,
            String actorId,
            String correlationId) {}

    sealed interface OrderCaptureConfirmationOutcome {
        record Confirmed(
                Order order,
                boolean lateCaptureRecovered,
                boolean couponOverageApplied,
                UUID effectiveStockReservationGroupId,
                boolean idempotentReplay)
                implements OrderCaptureConfirmationOutcome {}

        record InsufficientStock(Order order, UUID missingInventoryId, UUID missingVariantId, String safeReason)
                implements OrderCaptureConfirmationOutcome {}

        record AlreadyConfirmed(Order order) implements OrderCaptureConfirmationOutcome {}

        record IneligibleState(Order order, String reasonCode, String safeReason)
                implements OrderCaptureConfirmationOutcome {}
    }
}
