package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.orders.application.OrderAnalyticsReadService.CancellationSnapshot;
import com.commerceos.orders.application.OrderAnalyticsReadService.CancelledLineSnapshot;
import com.commerceos.orders.application.OrderAnalyticsReadService.OrderItemSnapshot;
import com.commerceos.orders.application.OrderAnalyticsReadService.OrderSnapshot;
import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.PaymentAnalyticsReadService.CodSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.PaymentTxSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.RefundItemSnapshot;
import com.commerceos.payments.application.PaymentAnalyticsReadService.RefundSnapshot;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.payments.domain.RefundSourceType;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.platformops.internal.analytics.CommerceEventNormalizationPolicy;
import com.commerceos.platformops.internal.analytics.CommerceEventRecord;
import com.commerceos.platformops.internal.analytics.CommerceEventType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class CommerceEventNormalizationPolicyUnitTests {

    private final CommerceEventNormalizationPolicy policy = new CommerceEventNormalizationPolicy(new JsonMapper());

    @Test
    void normalizesConfirmedOrderAndCaptureSeparatelyWhileExcludingPendingExpiredAndTest() {
        UUID tenantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID txId = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-12-16T10:00:00Z");

        OrderSnapshot pending = order(
                tenantId,
                orderId,
                itemId,
                OrderStatus.PENDING_PAYMENT,
                OrderPaymentMethod.PREPAID,
                false,
                100_000L,
                10_000L,
                5_000L,
                0L,
                16_200L,
                90_000L,
                111_200L,
                2,
                null,
                t0);
        assertThat(policy.normalizeOrderLifecycle(pending, UUID.randomUUID(), null, "orders.created.v1", "OUTBOX", t0))
                .isEmpty();

        OrderSnapshot expired = order(
                tenantId,
                orderId,
                itemId,
                OrderStatus.EXPIRED,
                OrderPaymentMethod.PREPAID,
                false,
                100_000L,
                10_000L,
                5_000L,
                0L,
                16_200L,
                90_000L,
                111_200L,
                2,
                null,
                t0);
        assertThat(policy.normalizeOrderLifecycle(expired, UUID.randomUUID(), null, "orders.created.v1", "OUTBOX", t0))
                .isEmpty();

        OrderSnapshot confirmed = order(
                tenantId,
                orderId,
                itemId,
                OrderStatus.CONFIRMED,
                OrderPaymentMethod.PREPAID,
                false,
                100_000L,
                10_000L,
                5_000L,
                0L,
                16_200L,
                90_000L,
                111_200L,
                2,
                null,
                t0);
        PaymentTxSnapshot capture = new PaymentTxSnapshot(
                txId, tenantId, orderId, 111_200L, "INR", CommercialProcessingStatus.CONFIRMED_ORDER, t0, t0);

        List<CommerceEventRecord> capturedEvents = policy.normalizePaymentCapture(
                capture, confirmed, UUID.randomUUID(), null, "payments.captured.v1", "OUTBOX", t0);
        assertThat(capturedEvents).hasSize(2);
        CommerceEventRecord sale = capturedEvents.stream()
                .filter(r -> r.eventType() == CommerceEventType.ORDER_CONFIRMED)
                .findFirst()
                .orElseThrow();
        CommerceEventRecord payment = capturedEvents.stream()
                .filter(r -> r.eventType() == CommerceEventType.PAYMENT_CAPTURED)
                .findFirst()
                .orElseThrow();
        assertThat(sale.dedupKey()).isEqualTo("ORDER_CONFIRMED:" + orderId);
        assertThat(sale.merchandiseTaxablePaise()).isEqualTo(90_000L);
        assertThat(sale.subtotalPaise()).isEqualTo(100_000L);
        assertThat(sale.discountPaise()).isEqualTo(10_000L);
        assertThat(sale.shippingPaise()).isEqualTo(5_000L);
        assertThat(sale.taxPaise()).isEqualTo(16_200L);
        assertThat(sale.grandTotalPaise()).isEqualTo(111_200L);
        assertThat(payment.dedupKey()).isEqualTo("PAYMENT_CAPTURED:" + txId);
        assertThat(payment.capturedAmountPaise()).isEqualTo(111_200L);

        // Duplicate excess capture never adds sale or recognized capture amount.
        PaymentTxSnapshot excess = new PaymentTxSnapshot(
                UUID.randomUUID(),
                tenantId,
                orderId,
                111_200L,
                "INR",
                CommercialProcessingStatus.DUPLICATE_EXCESS_CAPTURE,
                t0,
                t0);
        List<CommerceEventRecord> excessEvents = policy.normalizePaymentCapture(
                excess, confirmed, UUID.randomUUID(), null, "payments.captured.v1", "OUTBOX", t0);
        assertThat(excessEvents).hasSize(1);
        assertThat(excessEvents.getFirst().eligibleForMetrics()).isFalse();
        assertThat(excessEvents.getFirst().capturedAmountPaise()).isZero();

        // Test order preserves classification and forces all revenue columns to zero across lifecycle.
        OrderSnapshot testOrder = order(
                tenantId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                OrderStatus.CONFIRMED,
                OrderPaymentMethod.PREPAID,
                true,
                100_000L,
                0L,
                0L,
                0L,
                18_000L,
                100_000L,
                118_000L,
                1,
                null,
                t0);
        CommerceEventRecord testNormalized = policy.normalizeOrderLifecycle(
                        testOrder, UUID.randomUUID(), null, "orders.confirmed.v1", "OUTBOX", t0)
                .getFirst();
        assertThat(testNormalized.testOrder()).isTrue();
        assertThat(testNormalized.eligibleForMetrics()).isFalse();
        assertThat(testNormalized.exclusionReason()).isEqualTo("TEST_ORDER");
        assertThat(testNormalized.merchandiseTaxablePaise()).isZero();
        assertThat(testNormalized.grandTotalPaise()).isZero();
    }

    @Test
    void separatesPartialRefundsProratesExTaxProductRefundAndPreventsDoubleDeduction() {
        UUID tenantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-12-16T11:00:00Z");

        // Item taxable = 100_000, GST = 18_000, lineTotal = 118_000, shipping = 5_000 + GST 900 -> grandTotal = 123_900
        OrderSnapshot order = order(
                tenantId,
                orderId,
                itemId,
                OrderStatus.CONFIRMED,
                OrderPaymentMethod.PREPAID,
                false,
                100_000L,
                0L,
                5_000L,
                0L,
                18_900L,
                100_000L,
                123_900L,
                2,
                null,
                t0);

        // Two distinct successful partial refunds on the same order (1 unit each: ₹590 incl tax = ₹500 ex-tax).
        UUID r1 = UUID.randomUUID();
        UUID r2 = UUID.randomUUID();
        RefundSnapshot refund1 = new RefundSnapshot(
                r1,
                tenantId,
                orderId,
                null,
                UUID.randomUUID(),
                RefundChannel.GATEWAY,
                RefundSourceType.RETURN_OBLIGATION,
                59_000L,
                "INR",
                RefundStatus.SUCCEEDED,
                t0,
                t0,
                List.of(new RefundItemSnapshot(UUID.randomUUID(), itemId, RefundItemComponentType.ITEM, 1, 59_000L)));
        RefundSnapshot refund2 = new RefundSnapshot(
                r2,
                tenantId,
                orderId,
                null,
                UUID.randomUUID(),
                RefundChannel.GATEWAY,
                RefundSourceType.RETURN_OBLIGATION,
                64_900L,
                "INR",
                RefundStatus.SUCCEEDED,
                t0.plusSeconds(60),
                t0,
                List.of(
                        new RefundItemSnapshot(UUID.randomUUID(), itemId, RefundItemComponentType.ITEM, 1, 59_000L),
                        new RefundItemSnapshot(UUID.randomUUID(), null, RefundItemComponentType.SHIPPING, 0, 5_900L)));
        RefundSnapshot pendingRefund = new RefundSnapshot(
                UUID.randomUUID(),
                tenantId,
                orderId,
                null,
                null,
                RefundChannel.GATEWAY,
                RefundSourceType.RETURN_OBLIGATION,
                20_000L,
                "INR",
                RefundStatus.SUBMITTED,
                t0,
                t0,
                List.of());

        CommerceEventRecord ev1 = policy.normalizeRefund(
                        refund1, order, UUID.randomUUID(), null, "payments.refund_succeeded.v1", "OUTBOX", t0)
                .orElseThrow();
        CommerceEventRecord ev2 = policy.normalizeRefund(
                        refund2, order, UUID.randomUUID(), null, "payments.refund_succeeded.v1", "OUTBOX", t0)
                .orElseThrow();
        assertThat(policy.normalizeRefund(
                        pendingRefund, order, UUID.randomUUID(), null, "payments.refund_initiated.v1", "OUTBOX", t0))
                .isEmpty();

        assertThat(ev1.dedupKey()).isEqualTo("REFUND_SUCCEEDED:" + r1);
        assertThat(ev2.dedupKey()).isEqualTo("REFUND_SUCCEEDED:" + r2);
        assertThat(ev1.refundAmountPaise()).isEqualTo(59_000L);
        assertThat(ev1.productRefundPaise()).isEqualTo(50_000L);
        assertThat(ev2.refundAmountPaise()).isEqualTo(64_900L);
        assertThat(ev2.productRefundPaise())
                .isEqualTo(50_000L); // Shipping refund excluded from net product sales deduction!

        // Credit note issued afterwards produces non-financial event with 0 monetary deduction.
        CommerceEventRecord cn = policy.normalizeNonFinancialLifecycle(
                tenantId,
                UUID.randomUUID(),
                null,
                "orders.credit_note_issued.v1",
                "CREDIT_NOTE",
                UUID.randomUUID().toString(),
                order,
                t0,
                t0);
        assertThat(cn.eligibleForMetrics()).isFalse();
        assertThat(cn.refundAmountPaise()).isZero();
        assertThat(cn.productRefundPaise()).isZero();
    }

    @Test
    void tracksReplacementCancellationAndCodCollectionWithoutDoubleDeduction() {
        UUID tenantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-12-16T11:00:00Z");
        OrderSnapshot order = order(
                tenantId,
                orderId,
                itemId,
                OrderStatus.CONFIRMED,
                OrderPaymentMethod.PREPAID,
                false,
                100_000L,
                0L,
                5_000L,
                0L,
                18_900L,
                100_000L,
                123_900L,
                2,
                null,
                t0);

        // Replacement order (exchange) creates REPLACEMENT_ORDER_CONFIRMED with zero sales inflation.
        OrderSnapshot replacement = order(
                tenantId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                OrderStatus.CONFIRMED,
                OrderPaymentMethod.PREPAID,
                false,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                1,
                UUID.randomUUID(),
                t0);
        CommerceEventRecord replEv = policy.normalizeOrderLifecycle(
                        replacement, UUID.randomUUID(), null, "orders.exchange.created.v1", "OUTBOX", t0)
                .getFirst();
        assertThat(replEv.eventType()).isEqualTo(CommerceEventType.REPLACEMENT_ORDER_CONFIRMED);
        assertThat(replEv.eligibleForMetrics()).isTrue();
        assertThat(replEv.grandTotalPaise()).isZero();
        assertThat(replEv.merchandiseTaxablePaise()).isZero();

        // COD unrefunded cancellation deducts product; prepaid RECOVERY_REQUIRED cancellation avoids double deduction.
        OrderSnapshot codOrder = order(
                tenantId,
                UUID.randomUUID(),
                itemId,
                OrderStatus.CANCELLED,
                OrderPaymentMethod.COD,
                false,
                80_000L,
                0L,
                0L,
                5_000L,
                0L,
                80_000L,
                85_000L,
                2,
                null,
                t0);
        CancellationSnapshot codCancel = new CancellationSnapshot(
                UUID.randomUUID(),
                tenantId,
                codOrder.id(),
                CancellationRequestStatus.APPLIED,
                null,
                List.of(new CancelledLineSnapshot(itemId, 1)),
                t0,
                t0);
        List<CommerceEventRecord> codCancelEvents = policy.normalizeCancellation(
                codCancel, codOrder, UUID.randomUUID(), null, "orders.cancellation_applied.v1", "OUTBOX", t0);
        assertThat(codCancelEvents).hasSize(2);
        assertThat(codCancelEvents.getFirst().cancelledUnrefundedProductPaise()).isEqualTo(40_000L);
        assertThat(codCancelEvents.get(1).fullOrderCancelled()).isTrue();

        CancellationSnapshot prepaidCancel = new CancellationSnapshot(
                UUID.randomUUID(),
                tenantId,
                orderId,
                CancellationRequestStatus.RECOVERY_REQUIRED,
                UUID.randomUUID(),
                List.of(new CancelledLineSnapshot(itemId, 2)),
                t0,
                t0);
        CommerceEventRecord prepaidCancelEv = policy.normalizeCancellation(
                        prepaidCancel, order, UUID.randomUUID(), null, "orders.cancellation_applied.v1", "OUTBOX", t0)
                .getFirst();
        assertThat(prepaidCancelEv.cancelledUnrefundedProductPaise()).isZero();

        // COD collected + reconciled normalize under identical dedupKey COD_COLLECTED:<orderId>.
        CodSnapshot cod = new CodSnapshot(
                UUID.randomUUID(),
                tenantId,
                codOrder.id(),
                85_000L,
                85_000L,
                "INR",
                CodCollectionStatus.RECONCILED,
                t0,
                t0);
        CommerceEventRecord codEv = policy.normalizeCodCollection(
                        cod, codOrder, UUID.randomUUID(), null, "payments.cod.reconciled.v1", "OUTBOX", t0)
                .orElseThrow();
        assertThat(codEv.dedupKey()).isEqualTo("COD_COLLECTED:" + codOrder.id());
        assertThat(codEv.codCollectedPaise()).isEqualTo(85_000L);
    }

    private static OrderSnapshot order(
            UUID tenantId,
            UUID orderId,
            UUID itemId,
            OrderStatus status,
            OrderPaymentMethod method,
            boolean testOrder,
            long subtotalPaise,
            long discountPaise,
            long shippingPaise,
            long codFeePaise,
            long taxPaise,
            long itemTaxablePaise,
            long grandTotalPaise,
            int qty,
            UUID exchangeId,
            Instant ts) {
        long itemTax = method == OrderPaymentMethod.PREPAID && !testOrder && taxPaise >= 18_000L ? 18_000L : 0L;
        OrderItemSnapshot item = new OrderItemSnapshot(
                itemId, qty, subtotalPaise, discountPaise, itemTaxablePaise, itemTax, itemTaxablePaise + itemTax);
        return new OrderSnapshot(
                orderId,
                tenantId,
                null,
                exchangeId,
                method,
                testOrder,
                status,
                "INR",
                subtotalPaise,
                discountPaise,
                shippingPaise,
                0L,
                codFeePaise,
                itemTaxablePaise + shippingPaise + codFeePaise,
                taxPaise,
                grandTotalPaise,
                ts,
                status == OrderStatus.CANCELLED ? ts : null,
                ts,
                List.of(item));
    }
}
