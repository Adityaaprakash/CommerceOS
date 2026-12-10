package com.commerceos.orders.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.orders.application.OrderCancellationDtos.CancellationLineRequest;
import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderNumber;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OrderCancellationPolicyUnitTests {

    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final UUID TENANT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Test
    void onlyPrePackOrderStatesReceiveAutomaticCancellation() {
        assertThat(initialStatus(pendingOrder())).isEqualTo(CancellationRequestStatus.AUTO_APPROVED);
        assertThat(initialStatus(confirmedOrder())).isEqualTo(CancellationRequestStatus.AUTO_APPROVED);
        assertThat(initialStatus(processingOrder())).isEqualTo(CancellationRequestStatus.PENDING_REVIEW);
        assertInvalidTransition(() -> initialStatus(processingOrder().complete(NOW.plusSeconds(1))));
    }

    @Test
    void unpaidCancellationMustCoverTheEntireReservationAndCouponScope() {
        Order order = pendingOrder();
        OrderItem first = orderItem(order.id(), 1, 0, 0, 0);
        OrderItem second = orderItem(order.id(), 1, 0, 0, 1);

        assertInvalidTransition(
                () -> resolveLines(order, List.of(first, second), List.of(new CancellationLineRequest(first.id(), 1))));
    }

    @Test
    void wholeUnpaidOrderCancellationIsEligibleForSingleReservationRelease() {
        Order order = pendingOrder();
        OrderItem first = orderItem(order.id(), 1, 0, 0, 0);
        OrderItem second = orderItem(order.id(), 2, 0, 0, 1);

        assertThat(resolveLines(
                        order,
                        List.of(first, second),
                        List.of(
                                new CancellationLineRequest(first.id(), 1),
                                new CancellationLineRequest(second.id(), 2))))
                .hasSize(2);
    }

    @Test
    void allocatedOrderSupportsRepresentablePartialCancellation() {
        Order order = confirmedOrder();
        OrderItem item = orderItem(order.id(), 2, 2, 0, 0);

        assertThat(resolveLines(order, List.of(item), List.of(new CancellationLineRequest(item.id(), 1))))
                .hasSize(1);
    }

    @Test
    void dispatchedQuantityCannotBeCancelled() {
        Order order = processingOrder();
        OrderItem item = orderItem(order.id(), 2, 2, 1, 0);

        assertInvalidTransition(
                () -> resolveLines(order, List.of(item), List.of(new CancellationLineRequest(item.id(), 2))));
    }

    private static CancellationRequestStatus initialStatus(Order order) {
        return invoke("initialStatus", new Class<?>[] {Order.class}, order);
    }

    @SuppressWarnings("unchecked")
    private static List<?> resolveLines(Order order, List<OrderItem> items, List<CancellationLineRequest> requested) {
        return invoke("resolveLines", new Class<?>[] {Order.class, List.class, List.class}, order, items, requested);
    }

    private static void assertInvalidTransition(ThrowingRunnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(CommerceOsException.class)
                .satisfies(error -> assertThat(((CommerceOsException) error).errorCode())
                        .isEqualTo(ApiErrorCode.INVALID_TRANSITION));
    }

    @SuppressWarnings("unchecked")
    private static <T> T invoke(String methodName, Class<?>[] parameterTypes, Object... args) {
        try {
            Method method = OrderCancellationService.class.getDeclaredMethod(methodName, parameterTypes);
            method.setAccessible(true);
            return (T) method.invoke(null, args);
        } catch (InvocationTargetException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(cause);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static Order pendingOrder() {
        return Order.createPendingPrepaid(
                UUID.randomUUID(),
                TENANT_ID,
                OrderNumber.format(2026, 1),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                null,
                false,
                null,
                null,
                "{\"recipientName\":\"Asha\"}",
                "{\"postalCode\":\"560001\"}",
                "{\"policyVersion\":1}",
                10_000L,
                0L,
                0L,
                0L,
                10_000L,
                600L,
                600L,
                0L,
                0L,
                1_200L,
                11_200L,
                NOW);
    }

    private static Order confirmedOrder() {
        return pendingOrder().confirmPrepaid(NOW.plusSeconds(1));
    }

    private static Order processingOrder() {
        return confirmedOrder().startProcessing(NOW.plusSeconds(2));
    }

    private static OrderItem orderItem(UUID orderId, int ordered, int allocated, int shipped, int sequence) {
        return new OrderItem(
                UUID.randomUUID(),
                TENANT_ID,
                orderId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "line-" + sequence,
                "product-" + sequence,
                "SKU-" + sequence,
                "Product " + sequence,
                "DEFAULT",
                "{}",
                "6109",
                "STANDARD",
                null,
                null,
                1_200,
                true,
                ordered,
                allocated,
                0,
                shipped,
                0,
                0,
                0,
                0,
                10_000L,
                0L,
                10_000L,
                0L,
                10_000L,
                0L,
                10_000L,
                0L,
                0L,
                0L,
                0L,
                0L,
                10_000L,
                false,
                NOW);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run();
    }
}
