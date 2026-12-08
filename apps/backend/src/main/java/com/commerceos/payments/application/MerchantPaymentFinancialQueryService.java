package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderPaymentAccessPort;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.payments.application.MerchantCodDtos.MerchantCodCollectionView;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionType;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundExecutionStage;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Strictly tenant-scoped and RBAC-guarded read facade exposing sanitized payment capture
 * outcomes, refund lifecycle statuses, and unresolved financial exceptions without credentials,
 * encryption metadata, internal lease ownership, raw payloads, or customer PII.
 */
@Service
public class MerchantPaymentFinancialQueryService {

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final OrderPaymentAccessPort orderAccessPort;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final RefundRecordJdbcRepository refundRepository;
    private final CodCollectionPort codCollectionPort;

    public MerchantPaymentFinancialQueryService(
            MerchantAuthorizationGuard authorizationGuard,
            TenantTransactionExecutor tenantTxExecutor,
            OrderPaymentAccessPort orderAccessPort,
            PaymentTransactionJdbcRepository transactionRepository,
            RefundRecordJdbcRepository refundRepository,
            CodCollectionPort codCollectionPort) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.orderAccessPort = Objects.requireNonNull(orderAccessPort, "orderAccessPort must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.refundRepository = Objects.requireNonNull(refundRepository, "refundRepository must not be null");
        this.codCollectionPort = Objects.requireNonNull(codCollectionPort, "codCollectionPort must not be null");
    }

    public OrderPaymentSummaryResponse getOrderPaymentSummary(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Order order = orderAccessPort
                    .findOrderWithinTenant(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            List<MerchantPaymentTransactionView> txs = transactionRepository.findByOrderId(tenantId, orderId).stream()
                    .map(MerchantPaymentTransactionView::fromDomain)
                    .toList();
            List<MerchantRefundSummaryView> refunds = refundRepository.findByOrderId(tenantId, orderId).stream()
                    .map(MerchantRefundSummaryView::fromDomain)
                    .toList();
            boolean exceptionActive = order.exceptionFlag()
                    || txs.stream().anyMatch(t -> t.commercialStatus().requiresRefund())
                    || refunds.stream().anyMatch(MerchantRefundSummaryView::exceptionRequired);
            MerchantCodCollectionView codCollection = order.paymentMethod() == OrderPaymentMethod.COD
                    ? codCollectionPort
                            .findDetailByOrderId(tenantId, orderId)
                            .map(detail -> MerchantCodCollectionView.from(detail, false))
                            .orElse(null)
                    : null;
            return new OrderPaymentSummaryResponse(
                    order.id(), order.status(), order.exceptionFlag(), exceptionActive, txs, refunds, codCollection);
        });
    }

    public MerchantRefundListResponse listRefundsAndExceptions(
            AuthenticatedActor actor, UUID tenantId, Integer requestedLimit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
        int limit = requestedLimit == null ? 50 : Math.max(1, Math.min(requestedLimit, 100));

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<MerchantRefundSummaryView> items = refundRepository.findExceptionRefunds(tenantId, limit).stream()
                    .map(MerchantRefundSummaryView::fromDomain)
                    .toList();
            return new MerchantRefundListResponse(items);
        });
    }

    @Schema(description = "Sanitized order payment capture, exception refund, and COD collection summary.")
    public record OrderPaymentSummaryResponse(
            UUID orderId,
            OrderStatus orderStatus,
            boolean orderExceptionFlag,
            boolean financialExceptionPresent,
            List<MerchantPaymentTransactionView> transactions,
            List<MerchantRefundSummaryView> refunds,
            MerchantCodCollectionView codCollection) {}

    @Schema(description = "Sanitized merchant list of automatic exception and unresolved refund records.")
    public record MerchantRefundListResponse(List<MerchantRefundSummaryView> items) {}

    public record MerchantPaymentTransactionView(
            UUID transactionId,
            String providerOrderId,
            String providerPaymentId,
            PaymentTransactionType type,
            long amountPaise,
            String currency,
            CommercialProcessingStatus commercialStatus,
            String exceptionCode,
            String exceptionReason,
            Instant occurredAt,
            Instant resolvedAt) {

        static MerchantPaymentTransactionView fromDomain(PaymentTransaction tx) {
            return new MerchantPaymentTransactionView(
                    tx.id(),
                    tx.providerOrderId(),
                    tx.providerPaymentId(),
                    tx.type(),
                    tx.amountPaise(),
                    tx.currency(),
                    tx.commercialStatus(),
                    tx.exceptionCode(),
                    tx.exceptionReason(),
                    tx.occurredAt(),
                    tx.resolvedAt());
        }
    }

    public record MerchantRefundSummaryView(
            UUID refundId,
            UUID orderId,
            UUID paymentTransactionId,
            String providerPaymentId,
            String providerRefundId,
            String providerRefundStatus,
            RefundChannel refundChannel,
            long amountPaise,
            String currency,
            RefundStatus status,
            RefundExecutionStage executionStage,
            RefundOutcomeUncertainty outcomeUncertainty,
            boolean exceptionRequired,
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
            Instant updatedAt) {

        static MerchantRefundSummaryView fromDomain(RefundRecord r) {
            return new MerchantRefundSummaryView(
                    r.id(),
                    r.orderId(),
                    r.paymentTransactionId(),
                    r.providerPaymentId(),
                    r.providerRefundId(),
                    r.providerRefundStatus(),
                    r.refundChannel(),
                    r.amountPaise(),
                    r.currency(),
                    r.status(),
                    r.executionStage(),
                    r.outcomeUncertainty(),
                    r.exceptionRequired(),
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
                    r.updatedAt());
        }
    }
}
