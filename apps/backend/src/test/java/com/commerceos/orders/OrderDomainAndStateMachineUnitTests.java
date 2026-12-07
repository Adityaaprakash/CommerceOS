package com.commerceos.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.domain.OrderNumber;
import com.commerceos.orders.domain.OrderOwnershipType;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OrderDomainAndStateMachineUnitTests {

    private static final UUID TENANT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Instant T0 = Instant.parse("2026-12-07T10:00:00Z");

    @Test
    void orderNumberEnforcesFormatAndBounds() {
        assertThat(OrderNumber.format(2026, 1).value()).isEqualTo("ORD-2026-00001");
        assertThat(OrderNumber.format(2026, 100042).value()).isEqualTo("ORD-2026-100042");
        assertThat(OrderNumber.isValid("ORD-2026-00001")).isTrue();
        assertThat(OrderNumber.isValid("INV-2026-00001")).isFalse();
        assertThatThrownBy(() -> new OrderNumber("ORD-26-1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OrderNumber.format(1999, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> OrderNumber.format(2026, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stateMachineSupportsApprovedTransitionsIncludingLateCaptureRecoveryAndRejectsInvalidOnes() {
        Order prepaid = basePrepaidOrder(OrderOwnershipType.ACCOUNT);
        assertThat(prepaid.status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(prepaid.ownershipType()).isEqualTo(OrderOwnershipType.ACCOUNT);

        // Prepaid cannot skip directly to PROCESSING or COMPLETED or use COD confirmation.
        assertThatThrownBy(() -> prepaid.startProcessing(T0.plusSeconds(10)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));
        assertThatThrownBy(() -> prepaid.complete(T0.plusSeconds(10)))
                .isInstanceOf(CommerceOsException.class)
                .satisfies(ex ->
                        assertThat(((CommerceOsException) ex).errorCode()).isEqualTo(ApiErrorCode.INVALID_TRANSITION));
        assertThatThrownBy(() -> prepaid.confirmCod(T0.plusSeconds(10))).isInstanceOf(CommerceOsException.class);

        // Reservation expiry -> late capture recovery (BR-INV-05 / ADR-011) -> processing -> completion.
        Order expired = prepaid.markReservationExpired(T0.plusSeconds(900));
        assertThat(expired.status()).isEqualTo(OrderStatus.EXPIRED);
        assertThat(expired.expiredAt()).isEqualTo(T0.plusSeconds(900));

        Order recovered = expired.recoverLateCapture(T0.plusSeconds(960));
        assertThat(recovered.status()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(recovered.confirmedAt()).isEqualTo(T0.plusSeconds(960));

        Order processing = recovered.startProcessing(T0.plusSeconds(1000));
        Order completed = processing.complete(T0.plusSeconds(2000));
        assertThat(completed.status()).isEqualTo(OrderStatus.COMPLETED);
        assertThat(completed.completedAt()).isEqualTo(T0.plusSeconds(2000));
        assertThat(completed.status().isTerminalWithoutRecovery()).isTrue();
        assertThatThrownBy(() -> completed.cancel(T0.plusSeconds(2100))).isInstanceOf(CommerceOsException.class);
    }

    @Test
    void rejectsInvalidMonetaryAndQuantityInvariants() {
        assertThatThrownBy(() -> Order.createPendingPrepaid(
                        UUID.randomUUID(),
                        TENANT_ID,
                        OrderNumber.format(2026, 2),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        null,
                        false,
                        null,
                        null,
                        "{}",
                        "{}",
                        "{}",
                        10_000L,
                        0L,
                        0L,
                        0L,
                        10_000L,
                        900L,
                        900L,
                        0L,
                        0L,
                        1_800L,
                        10_000L, // Wrong total: 10_000 + 1_800 != 10_000
                        T0))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new OrderItem(
                        UUID.randomUUID(),
                        TENANT_ID,
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "line-1",
                        "jersey",
                        "SKU-1",
                        "Home Jersey",
                        "SIZE:M",
                        "{}",
                        "6109",
                        "STANDARD",
                        null,
                        null,
                        1200,
                        true,
                        0, // invalid quantity <= 0
                        0,
                        0,
                        0,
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
                        T0))
                .isInstanceOf(IllegalArgumentException.class);

        OrderItemAddon numberAddon = new OrderItemAddon(
                UUID.randomUUID(),
                TENANT_ID,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "PRINT_NO",
                OrderAddonType.NUMBER,
                "Squad Number",
                "07",
                "a".repeat(64),
                1,
                15_000L,
                1_800L,
                null,
                0,
                T0);
        assertThat(numberAddon.inputValue()).isEqualTo("07");
        assertThat(numberAddon.anonymizePersonalInput().inputValue()).isEqualTo("[ERASED]");
    }

    private static Order basePrepaidOrder(OrderOwnershipType type) {
        return Order.createPendingPrepaid(
                UUID.randomUUID(),
                TENANT_ID,
                OrderNumber.format(2026, 1),
                type == OrderOwnershipType.ACCOUNT ? UUID.randomUUID() : null,
                UUID.randomUUID(),
                UUID.randomUUID(),
                null,
                false,
                type == OrderOwnershipType.GUEST ? "b".repeat(64) : null,
                type == OrderOwnershipType.GUEST ? T0.plusSeconds(86_400) : null,
                "{\"recipientName\":\"Asha\"}",
                "{\"postalCode\":\"560001\"}",
                "{\"policyVersion\":1}",
                10_000L,
                0L,
                5_000L,
                0L,
                15_000L,
                1_350L,
                1_350L,
                0L,
                0L,
                2_700L,
                17_700L,
                T0);
    }
}
