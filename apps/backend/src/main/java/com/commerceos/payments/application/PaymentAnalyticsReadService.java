package com.commerceos.payments.application;

import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundItem;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundSourceType;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.persistence.CodCollectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundItemJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Strictly sanitized read facade exposing authoritative payment captures, COD collections, and
 * settled refunds without credentials, tokens, webhooks, or customer PII for derived analytics.
 */
@Service
public class PaymentAnalyticsReadService {

    private final PaymentTransactionJdbcRepository transactionRepository;
    private final CodCollectionJdbcRepository codCollectionRepository;
    private final RefundRecordJdbcRepository refundRepository;
    private final RefundItemJdbcRepository refundItemRepository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public PaymentAnalyticsReadService(
            PaymentTransactionJdbcRepository transactionRepository,
            CodCollectionJdbcRepository codCollectionRepository,
            RefundRecordJdbcRepository refundRepository,
            RefundItemJdbcRepository refundItemRepository,
            TenantTransactionExecutor tenantTxExecutor) {
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.codCollectionRepository =
                Objects.requireNonNull(codCollectionRepository, "codCollectionRepository must not be null");
        this.refundRepository = Objects.requireNonNull(refundRepository, "refundRepository must not be null");
        this.refundItemRepository =
                Objects.requireNonNull(refundItemRepository, "refundItemRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record PaymentTxSnapshot(
            UUID id,
            UUID tenantId,
            UUID orderId,
            long amountPaise,
            String currency,
            CommercialProcessingStatus commercialStatus,
            Instant occurredAt,
            Instant createdAt) {}

    public record CodSnapshot(
            UUID id,
            UUID tenantId,
            UUID orderId,
            long expectedAmountPaise,
            long collectedAmountPaise,
            String currency,
            CodCollectionStatus status,
            Instant authoritativeOccurredAt,
            Instant updatedAt) {}

    public record RefundItemSnapshot(
            UUID id, UUID orderItemId, RefundItemComponentType componentType, int quantity, long amountPaise) {}

    public record RefundSnapshot(
            UUID id,
            UUID tenantId,
            UUID orderId,
            UUID cancellationRequestId,
            UUID returnRequestId,
            RefundChannel refundChannel,
            RefundSourceType refundSourceType,
            long amountPaise,
            String currency,
            RefundStatus status,
            Instant authoritativeOccurredAt,
            Instant createdAt,
            List<RefundItemSnapshot> items) {}

    public Optional<PaymentTxSnapshot> findPaymentTransactionSnapshot(UUID tenantId, UUID txId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(txId, "txId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> transactionRepository.findById(tenantId, txId).map(PaymentAnalyticsReadService::toTx));
    }

    public Optional<CodSnapshot> findCodCollectionByOrderId(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> codCollectionRepository.findByOrderId(tenantId, orderId).map(PaymentAnalyticsReadService::toCod));
    }

    public Optional<RefundSnapshot> findRefundSnapshot(UUID tenantId, UUID refundId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(refundId, "refundId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> refundRepository.findById(tenantId, refundId).map(r -> toRefund(tenantId, r)));
    }

    public List<PaymentTxSnapshot> listPaymentTransactionsForBackfill(
            UUID tenantId, Instant cursorCreatedAt, UUID cursorId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        int bounded = Math.max(1, Math.min(batchSize, 500));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () ->
                        transactionRepository
                                .listForAnalyticsBackfill(tenantId, cursorCreatedAt, cursorId, bounded)
                                .stream()
                                .map(PaymentAnalyticsReadService::toTx)
                                .toList());
    }

    public List<CodSnapshot> listCollectedCodForBackfill(
            UUID tenantId, Instant cursorUpdatedAt, UUID cursorId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        int bounded = Math.max(1, Math.min(batchSize, 500));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () ->
                        codCollectionRepository
                                .listCollectedForAnalyticsBackfill(tenantId, cursorUpdatedAt, cursorId, bounded)
                                .stream()
                                .map(PaymentAnalyticsReadService::toCod)
                                .toList());
    }

    public List<RefundSnapshot> listSucceededRefundsForBackfill(
            UUID tenantId, Instant cursorCreatedAt, UUID cursorId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        int bounded = Math.max(1, Math.min(batchSize, 500));
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () ->
                        refundRepository
                                .listSucceededForAnalyticsBackfill(tenantId, cursorCreatedAt, cursorId, bounded)
                                .stream()
                                .map(r -> toRefund(tenantId, r))
                                .toList());
    }

    private static PaymentTxSnapshot toTx(PaymentTransaction tx) {
        return new PaymentTxSnapshot(
                tx.id(),
                tx.tenantId(),
                tx.orderId(),
                tx.amountPaise(),
                tx.currency(),
                tx.commercialStatus(),
                tx.occurredAt(),
                tx.createdAt());
    }

    private static CodSnapshot toCod(CodCollection cod) {
        long collected = cod.collectedAmountPaise() == null ? 0L : cod.collectedAmountPaise();
        Instant occurred = cod.collectedAt() != null
                ? cod.collectedAt()
                : (cod.reconciledAt() != null ? cod.reconciledAt() : cod.updatedAt());
        return new CodSnapshot(
                cod.id(),
                cod.tenantId(),
                cod.orderId(),
                cod.expectedAmountPaise(),
                collected,
                cod.currency(),
                cod.status(),
                occurred,
                cod.updatedAt());
    }

    private RefundSnapshot toRefund(UUID tenantId, RefundRecord refund) {
        List<RefundItem> rawItems = refundItemRepository.findByRefundId(tenantId, refund.id());
        List<RefundItemSnapshot> items = rawItems.stream()
                .map(ri -> new RefundItemSnapshot(
                        ri.id(), ri.orderItemId(), ri.componentType(), ri.quantity(), ri.amountPaise()))
                .toList();
        Instant occurred = refund.offlineSettledAt() != null
                ? refund.offlineSettledAt()
                : (refund.resolvedAt() != null ? refund.resolvedAt() : refund.updatedAt());
        return new RefundSnapshot(
                refund.id(),
                refund.tenantId(),
                refund.orderId(),
                refund.cancellationRequestId(),
                refund.returnRequestId(),
                refund.refundChannel(),
                refund.refundSourceType(),
                refund.amountPaise(),
                refund.currency(),
                refund.status(),
                occurred,
                refund.createdAt(),
                items);
    }
}
