package com.commerceos.payments.application;

import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundExecutionStage;
import com.commerceos.payments.domain.RefundItem;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundSourceType;
import com.commerceos.payments.domain.RefundStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** API request and sanitized response DTOs for merchant online and offline refund operations. */
public final class MerchantRefundDtos {

    private MerchantRefundDtos() {}

    @Schema(description = "Request to initiate a full or partial online/offline refund for an order.")
    public record InitiateOrderRefundRequest(
            UUID returnRequestId,
            UUID cancellationRequestId,
            RefundChannel refundChannel,
            List<InitiateRefundLineRequest> lines,
            Long amountPaise,
            String offlinePayoutRef,
            String reasonCode,
            String reason) {}

    @Schema(description = "Component or line breakdown for a refund initiation request.")
    public record InitiateRefundLineRequest(
            RefundItemComponentType componentType,
            UUID orderItemId,
            UUID returnResolutionObligationId,
            Integer quantity,
            Long amountPaise) {}

    @Schema(description = "Sanitized line or ancillary component allocation on a refund record.")
    public record MerchantRefundItemView(
            UUID refundItemId,
            UUID orderItemId,
            UUID returnItemId,
            UUID returnResolutionObligationId,
            RefundItemComponentType componentType,
            int quantity,
            long amountPaise) {

        public static MerchantRefundItemView fromDomain(RefundItem item) {
            return new MerchantRefundItemView(
                    item.id(),
                    item.orderItemId(),
                    item.returnItemId(),
                    item.returnResolutionObligationId(),
                    item.componentType(),
                    item.quantity(),
                    item.amountPaise());
        }
    }

    @Schema(description = "Sanitized refund record detail with line/component allocations.")
    public record MerchantRefundDetailResponse(
            boolean idempotentReplay,
            UUID refundId,
            UUID orderId,
            UUID paymentTransactionId,
            UUID codCollectionId,
            UUID returnRequestId,
            UUID cancellationRequestId,
            RefundChannel refundChannel,
            RefundSourceType refundSourceType,
            RefundStatus status,
            RefundExecutionStage executionStage,
            RefundOutcomeUncertainty outcomeUncertainty,
            boolean exceptionRequired,
            long amountPaise,
            String currency,
            String providerPaymentId,
            String providerRefundId,
            String providerRefundStatus,
            String offlinePayoutRef,
            Instant offlineSettledAt,
            String reasonCode,
            String reason,
            String initiatedBy,
            int attempts,
            int maxAttempts,
            String lastErrorCode,
            String lastError,
            Instant lastReconciledAt,
            Instant resolvedAt,
            Instant createdAt,
            Instant updatedAt,
            List<MerchantRefundItemView> items) {

        public static MerchantRefundDetailResponse fromDomain(
                RefundRecord r, List<RefundItem> items, boolean idempotentReplay) {
            return new MerchantRefundDetailResponse(
                    idempotentReplay,
                    r.id(),
                    r.orderId(),
                    r.paymentTransactionId(),
                    r.codCollectionId(),
                    r.returnRequestId(),
                    r.cancellationRequestId(),
                    r.refundChannel(),
                    r.refundSourceType(),
                    r.status(),
                    r.executionStage(),
                    r.outcomeUncertainty(),
                    r.exceptionRequired(),
                    r.amountPaise(),
                    r.currency(),
                    r.providerPaymentId(),
                    r.providerRefundId(),
                    r.providerRefundStatus(),
                    r.offlinePayoutRef(),
                    r.offlineSettledAt(),
                    r.reasonCode(),
                    r.reason(),
                    r.initiatedBy(),
                    r.attempts(),
                    r.maxAttempts(),
                    r.lastErrorCode(),
                    r.lastError(),
                    r.lastReconciledAt(),
                    r.resolvedAt(),
                    r.createdAt(),
                    r.updatedAt(),
                    items.stream().map(MerchantRefundItemView::fromDomain).toList());
        }
    }

    @Schema(description = "Remaining refundable quantity and monetary capacity for one order line item.")
    public record OrderRefundItemCapacityView(
            UUID orderItemId,
            String skuSnapshot,
            String titleSnapshot,
            int orderedQty,
            int cancelledQty,
            int returnedQty,
            int replacementQty,
            int refundedQty,
            int remainingRefundableQty,
            long lineTotalPaise,
            long committedRefundPaise,
            long remainingRefundablePaise) {}

    @Schema(description = "Order-level refund capacity and sanitized refund history summary.")
    public record OrderRefundSummaryResponse(
            UUID orderId,
            OrderPaymentMethod paymentMethod,
            OrderStatus orderStatus,
            long orderGrandTotalPaise,
            long fundingCeilingPaise,
            long committedRefundPaise,
            long remainingRefundablePaise,
            long maxShippingRefundPaise,
            long committedShippingPaise,
            long maxCodFeeRefundPaise,
            long committedCodFeePaise,
            List<OrderRefundItemCapacityView> itemCapacities,
            List<MerchantRefundDetailResponse> refunds) {}
}
