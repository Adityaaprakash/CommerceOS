package com.commerceos.orders.application;

import com.commerceos.orders.domain.Order;
import com.commerceos.shared.security.AuthenticatedActor;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Application port exported by {@code orders} for storefront/payment-module ownership validation,
 * guest-order cookie token extraction, and live reservation hold verification without introducing
 * direct module cycles into {@code inventory} or {@code checkout}.
 */
public interface OrderPaymentAccessPort {

    List<String> readGuestOrderTokens(HttpServletRequest request);

    PayableOrderContext authorizeAndInspectForPayment(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            List<String> rawGuestOrderTokens,
            Duration minimumRemainingHold,
            boolean lockOrderForShare);

    AuthorizedOrderReadContext authorizeOrderRead(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, List<String> rawGuestOrderTokens);

    Optional<Order> findOrderWithinTenant(UUID tenantId, UUID orderId);

    Optional<Order> lockOrderByIdForUpdate(UUID tenantId, UUID orderId);

    record AuthorizedOrderReadContext(Order order, String actorScope, Instant dbNow) {}

    record PayableOrderContext(
            Order order,
            String actorScope,
            Instant dbNow,
            boolean prepaidPendingStatus,
            boolean holdActive,
            Instant holdExpiresAt,
            String holdFailureReason) {}
}
