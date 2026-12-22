package com.commerceos.payments.application;

import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.payments.domain.RefundSourceType;
import com.commerceos.payments.domain.RefundStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Safe customer-facing payment, COD collection, and refund status contracts. */
public final class ShopperPaymentSummaryDtos {

    private ShopperPaymentSummaryDtos() {}

    public record ShopperRefundView(
            UUID id,
            RefundStatus status,
            RefundSourceType sourceType,
            UUID returnRequestId,
            UUID cancellationRequestId,
            long amountPaise,
            String currency,
            String reference,
            Instant createdAt,
            Instant resolvedAt) {}

    public record ShopperOrderPaymentSummaryResponse(
            UUID orderId,
            String paymentStatus,
            long capturedAmountPaise,
            long refundedAmountPaise,
            long pendingRefundAmountPaise,
            CodCollectionStatus codCollectionStatus,
            Long codExpectedAmountPaise,
            Long codCollectedAmountPaise,
            String currency,
            List<ShopperRefundView> refunds) {}
}
