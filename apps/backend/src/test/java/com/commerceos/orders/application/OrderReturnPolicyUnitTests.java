package com.commerceos.orders.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.orders.domain.ReturnItem;
import com.commerceos.orders.domain.ReturnReason;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Focused domain assertions for customized-return reason policy and item quantity invariants. */
class OrderReturnPolicyUnitTests {

    @Test
    void customizedItemsPermitOnlyObjectiveClaimReasons() {
        assertThat(ReturnReason.DEFECTIVE.permitsCustomizedItem()).isTrue();
        assertThat(ReturnReason.DAMAGED.permitsCustomizedItem()).isTrue();
        assertThat(ReturnReason.INCORRECT_ITEM.permitsCustomizedItem()).isTrue();
        assertThat(ReturnReason.CHANGE_OF_MIND.permitsCustomizedItem()).isFalse();
        assertThat(ReturnReason.OTHER.permitsCustomizedItem()).isFalse();
    }

    @Test
    void returnItemRejectsDispositionBeyondInspectedQuantity() {
        Instant now = Instant.parse("2026-12-10T00:00:00Z");
        assertThatThrownBy(() -> new ReturnItem(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        null,
                        2,
                        2,
                        2,
                        1,
                        1,
                        1,
                        1L,
                        now,
                        now))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid return item quantities");
    }
}
