package com.commerceos.payments.application;

import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionType;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundExecutionStage;
import com.commerceos.payments.domain.RefundItem;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundSourceType;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.persistence.CodCollectionJdbcRepository;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundItemJdbcRepository;
import com.commerceos.payments.internal.persistence.RefundRecordJdbcRepository;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Authoritative PostgreSQL-locked cumulative refund commitment guard (Phase 6C.5 and unified
 * Phase 7C.4 contract). Acquires {@code SELECT ... FOR UPDATE} on either {@code payment_transactions}
 * (GATEWAY) or {@code cod_collections} (offline COD payout) before evaluating committed balances
 * across {@code REQUESTED}, {@code SUBMITTED}, {@code SUCCEEDED}, and uncertain {@code refunds} rows.
 */
@Service
public class RefundCommitmentService {

    private final TenantTransactionExecutor tenantTxExecutor;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final CodCollectionJdbcRepository codCollectionRepository;
    private final RefundRecordJdbcRepository refundRepository;
    private final RefundItemJdbcRepository refundItemRepository;

    public RefundCommitmentService(
            TenantTransactionExecutor tenantTxExecutor,
            PaymentTransactionJdbcRepository transactionRepository,
            CodCollectionJdbcRepository codCollectionRepository,
            RefundRecordJdbcRepository refundRepository,
            RefundItemJdbcRepository refundItemRepository) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.codCollectionRepository =
                Objects.requireNonNull(codCollectionRepository, "codCollectionRepository must not be null");
        this.refundRepository = Objects.requireNonNull(refundRepository, "refundRepository must not be null");
        this.refundItemRepository =
                Objects.requireNonNull(refundItemRepository, "refundItemRepository must not be null");
    }

    public record ReserveRefundCommitmentCommand(
            UUID tenantId,
            UUID orderId,
            UUID paymentTransactionId,
            RefundChannel refundChannel,
            String operationKey,
            long amountPaise,
            String currency,
            String reasonCode,
            String reason,
            String initiatedBy,
            int maxAttempts,
            Instant dbNow) {}

    public record RefundLineCommitment(
            UUID orderItemId,
            UUID returnItemId,
            UUID returnResolutionObligationId,
            RefundItemComponentType componentType,
            int quantity,
            long amountPaise) {}

    public record ReserveExtendedRefundCommand(
            UUID tenantId,
            UUID orderId,
            UUID paymentTransactionId,
            UUID codCollectionId,
            UUID returnRequestId,
            UUID cancellationRequestId,
            long orderGrandTotalPaise,
            RefundChannel refundChannel,
            RefundSourceType refundSourceType,
            String operationKey,
            String requestHash,
            long amountPaise,
            String currency,
            String reasonCode,
            String reason,
            String initiatedBy,
            String offlinePayoutRef,
            int maxAttempts,
            List<RefundLineCommitment> lines,
            Instant dbNow) {}

    public record ReserveOutcome(boolean created, RefundRecord refund, long cumulativeCommittedPaise) {}

    public ReserveOutcome commitRefundObligationInTx(ReserveRefundCommitmentCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        Objects.requireNonNull(cmd.paymentTransactionId(), "paymentTransactionId must not be null");
        return commitExtendedRefundObligationInTx(new ReserveExtendedRefundCommand(
                cmd.tenantId(),
                cmd.orderId(),
                cmd.paymentTransactionId(),
                null,
                null,
                null,
                0L,
                cmd.refundChannel(),
                null,
                cmd.operationKey(),
                null,
                cmd.amountPaise(),
                cmd.currency(),
                cmd.reasonCode(),
                cmd.reason(),
                cmd.initiatedBy(),
                null,
                cmd.maxAttempts(),
                List.of(),
                cmd.dbNow()));
    }

    public ReserveOutcome commitExtendedRefundObligationInTx(ReserveExtendedRefundCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        validateExtendedCommandBasics(cmd);
        tenantTxExecutor.bindCurrentTransactionToTenant(cmd.tenantId());

        if (cmd.refundChannel() == RefundChannel.GATEWAY) {
            return commitGatewayObligation(cmd);
        }
        return commitOfflineCodObligation(cmd);
    }

    public long remainingRefundablePaiseInTx(UUID tenantId, UUID paymentTransactionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        PaymentTransaction tx = transactionRepository
                .lockByIdForUpdate(tenantId, paymentTransactionId)
                .orElseThrow(() -> CommerceOsException.notFound("Payment transaction was not found."));
        if (tx.type() != PaymentTransactionType.CAPTURE) {
            return 0L;
        }
        long committed = refundRepository.sumCommittedAmountForTransaction(tenantId, paymentTransactionId);
        return Math.max(0L, tx.amountPaise() - committed);
    }

    private ReserveOutcome commitGatewayObligation(ReserveExtendedRefundCommand cmd) {
        if (cmd.paymentTransactionId() == null || cmd.codCollectionId() != null) {
            throw CommerceOsException.conflict("Gateway refunds require paymentTransactionId and no codCollectionId.");
        }
        PaymentTransaction tx = transactionRepository
                .lockByIdForUpdate(cmd.tenantId(), cmd.paymentTransactionId())
                .orElseThrow(() -> CommerceOsException.notFound("Captured payment transaction was not found."));
        validateTransactionCompatibility(tx, cmd);

        Optional<RefundRecord> replay = findExistingObligationForReplay(cmd, tx.id());
        if (replay.isPresent()) {
            long total = refundRepository.sumCommittedAmountForTransaction(cmd.tenantId(), tx.id());
            return new ReserveOutcome(false, replay.get(), total);
        }
        assertNoDuplicateCancellationRecovery(cmd);

        long committedBefore = refundRepository.sumCommittedAmountForTransaction(cmd.tenantId(), tx.id());
        long remaining = tx.amountPaise() - committedBefore;
        if (cmd.amountPaise() > remaining) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Requested refund " + cmd.amountPaise()
                            + " paise exceeds remaining refundable balance "
                            + Math.max(0L, remaining) + " paise.");
        }
        enforceOrderGrandTotalCap(cmd);

        UUID refundId = UUID.randomUUID();
        RefundRecord candidate = new RefundRecord(
                refundId,
                cmd.tenantId(),
                cmd.orderId(),
                tx.id(),
                null,
                cmd.returnRequestId(),
                cmd.cancellationRequestId(),
                tx.connectionId(),
                tx.providerPaymentId(),
                tx.mode(),
                tx.expectedExternalAccountId(),
                RefundChannel.GATEWAY,
                cmd.refundSourceType(),
                cmd.operationKey(),
                cmd.requestHash(),
                RefundRecord.deriveProviderReceipt(refundId),
                null,
                null,
                null,
                cmd.amountPaise(),
                tx.currency(),
                RefundStatus.REQUESTED,
                RefundExecutionStage.PENDING_CLAIM,
                RefundOutcomeUncertainty.NONE,
                null,
                false,
                SafeMetadataSanitizer.sanitizeSummary(cmd.reasonCode(), 64),
                SafeMetadataSanitizer.sanitizeSummary(cmd.reason(), 255),
                cmd.initiatedBy(),
                0,
                cmd.maxAttempts() > 0 ? cmd.maxAttempts() : 8,
                cmd.dbNow(),
                null,
                0L,
                null,
                null,
                null,
                null,
                null,
                1L,
                cmd.dbNow(),
                cmd.dbNow());

        RefundRecordJdbcRepository.InsertOutcome inserted = refundRepository.insertIfAbsent(candidate);
        if (inserted.inserted()) {
            persistRefundItems(cmd, inserted.refund());
        } else {
            assertMatchingReplay(inserted.refund(), cmd);
        }
        long committedAfter = refundRepository.sumCommittedAmountForTransaction(cmd.tenantId(), tx.id());
        if (committedAfter > tx.amountPaise()) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Cumulative committed refunds exceeded captured transaction total.");
        }
        enforceOrderGrandTotalPostInsert(cmd);
        return new ReserveOutcome(inserted.inserted(), inserted.refund(), committedAfter);
    }

    private ReserveOutcome commitOfflineCodObligation(ReserveExtendedRefundCommand cmd) {
        CodCollection cod = lockAndValidateEligibleCodCollection(cmd);
        long collectedPaise = cod.collectedAmountPaise() != null ? cod.collectedAmountPaise() : 0L;

        Optional<RefundRecord> replayByKey = refundRepository.findByOperationKey(cmd.tenantId(), cmd.operationKey());
        if (replayByKey.isPresent()) {
            RefundRecord existing = replayByKey.get();
            assertMatchingReplay(existing, cmd);
            long total = refundRepository.sumCommittedAmountForCodCollection(cmd.tenantId(), cod.id());
            return new ReserveOutcome(false, existing, total);
        }
        assertNoDuplicateCancellationRecovery(cmd);

        long committedBefore = refundRepository.sumCommittedAmountForCodCollection(cmd.tenantId(), cod.id());
        long remaining = collectedPaise - committedBefore;
        if (cmd.amountPaise() > remaining) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Requested COD refund " + cmd.amountPaise()
                            + " paise exceeds remaining collected balance "
                            + Math.max(0L, remaining) + " paise.");
        }
        enforceOrderGrandTotalCap(cmd);
        return persistCodRefundObligation(cmd, cod, collectedPaise);
    }

    private CodCollection lockAndValidateEligibleCodCollection(ReserveExtendedRefundCommand cmd) {
        if (cmd.paymentTransactionId() != null) {
            throw CommerceOsException.conflict("Offline COD refunds must not reference a prepaid payment transaction.");
        }
        if (cmd.offlinePayoutRef() == null || cmd.offlinePayoutRef().isBlank()) {
            throw CommerceOsException.validationFailed(
                    "Offline payout reference is required for COD refunds.",
                    List.of(new FieldViolation(
                            "/offlinePayoutRef", "offlinePayoutRef is required for offline refunds.", "REQUIRED")));
        }
        CodCollection cod = (cmd.codCollectionId() != null
                        ? codCollectionRepository.lockByIdForUpdate(cmd.tenantId(), cmd.codCollectionId())
                        : codCollectionRepository.lockByOrderIdForUpdate(cmd.tenantId(), cmd.orderId()))
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Order has no eligible COD collection obligation."));
        if (!cod.orderId().equals(cmd.orderId())) {
            throw CommerceOsException.conflict("COD collection does not belong to target order.");
        }
        if (cod.status() != CodCollectionStatus.COLLECTED && cod.status() != CodCollectionStatus.RECONCILED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Uncollected COD order (" + cod.status() + ") is not eligible for refund.");
        }
        if (!cod.currency().equalsIgnoreCase(cmd.currency())) {
            throw CommerceOsException.conflict("Refund currency mismatches COD collection currency.");
        }
        return cod;
    }

    private ReserveOutcome persistCodRefundObligation(
            ReserveExtendedRefundCommand cmd, CodCollection cod, long collectedPaise) {
        UUID refundId = UUID.randomUUID();
        RefundRecord candidate = new RefundRecord(
                refundId,
                cmd.tenantId(),
                cmd.orderId(),
                null,
                cod.id(),
                cmd.returnRequestId(),
                cmd.cancellationRequestId(),
                null,
                null,
                null,
                null,
                cmd.refundChannel(),
                cmd.refundSourceType(),
                cmd.operationKey(),
                cmd.requestHash(),
                null,
                null,
                SafeMetadataSanitizer.sanitizeSummary(cmd.offlinePayoutRef(), 128),
                cmd.dbNow(),
                cmd.amountPaise(),
                cod.currency(),
                RefundStatus.SUCCEEDED,
                RefundExecutionStage.COMPLETED,
                RefundOutcomeUncertainty.NONE,
                null,
                false,
                SafeMetadataSanitizer.sanitizeSummary(cmd.reasonCode(), 64),
                SafeMetadataSanitizer.sanitizeSummary(cmd.reason(), 255),
                cmd.initiatedBy(),
                1,
                1,
                null,
                null,
                0L,
                null,
                null,
                null,
                cmd.dbNow(),
                cmd.dbNow(),
                1L,
                cmd.dbNow(),
                cmd.dbNow());

        RefundRecordJdbcRepository.InsertOutcome inserted = refundRepository.insertIfAbsent(candidate);
        if (inserted.inserted()) {
            persistRefundItems(cmd, inserted.refund());
        } else {
            assertMatchingReplay(inserted.refund(), cmd);
        }
        long committedAfter = refundRepository.sumCommittedAmountForCodCollection(cmd.tenantId(), cod.id());
        if (committedAfter > collectedPaise) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Cumulative committed COD refunds exceeded collected COD amount.");
        }
        enforceOrderGrandTotalPostInsert(cmd);
        return new ReserveOutcome(inserted.inserted(), inserted.refund(), committedAfter);
    }

    private void persistRefundItems(ReserveExtendedRefundCommand cmd, RefundRecord refund) {
        if (cmd.lines() == null || cmd.lines().isEmpty()) {
            return;
        }
        List<RefundItem> rows = cmd.lines().stream()
                .map(line -> new RefundItem(
                        UUID.randomUUID(),
                        cmd.tenantId(),
                        refund.id(),
                        cmd.orderId(),
                        line.orderItemId(),
                        line.returnItemId(),
                        line.returnResolutionObligationId(),
                        line.componentType(),
                        line.quantity(),
                        line.amountPaise(),
                        cmd.dbNow()))
                .toList();
        refundItemRepository.insertAll(rows);
    }

    private void assertNoDuplicateCancellationRecovery(ReserveExtendedRefundCommand cmd) {
        if (cmd.cancellationRequestId() == null) {
            return;
        }
        refundRepository
                .findActiveByCancellationRequestId(cmd.tenantId(), cmd.cancellationRequestId())
                .ifPresent(existing -> {
                    throw CommerceOsException.of(
                            ApiErrorCode.CONFLICT,
                            "A financial refund obligation already exists for cancellation request "
                                    + cmd.cancellationRequestId() + ".");
                });
    }

    private void enforceOrderGrandTotalCap(ReserveExtendedRefundCommand cmd) {
        if (cmd.orderGrandTotalPaise() <= 0L) {
            return;
        }
        long orderCommitted = refundRepository.sumCommittedAmountForOrder(cmd.tenantId(), cmd.orderId());
        if (orderCommitted + cmd.amountPaise() > cmd.orderGrandTotalPaise()) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Cumulative refunds cannot exceed order grand total " + cmd.orderGrandTotalPaise() + " paise.");
        }
    }

    private void enforceOrderGrandTotalPostInsert(ReserveExtendedRefundCommand cmd) {
        if (cmd.orderGrandTotalPaise() <= 0L) {
            return;
        }
        long orderCommitted = refundRepository.sumCommittedAmountForOrder(cmd.tenantId(), cmd.orderId());
        if (orderCommitted > cmd.orderGrandTotalPaise()) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Cumulative refunds exceeded order grand total " + cmd.orderGrandTotalPaise() + " paise.");
        }
    }

    private Optional<RefundRecord> findExistingObligationForReplay(ReserveExtendedRefundCommand cmd, UUID txId) {
        Optional<RefundRecord> replayByKey = refundRepository.findByOperationKey(cmd.tenantId(), cmd.operationKey());
        if (replayByKey.isPresent()) {
            RefundRecord existing = replayByKey.get();
            assertMatchingReplay(existing, cmd);
            return Optional.of(existing);
        }
        if (RefundRecord.SYSTEM_CAPTURE_PROCESSOR_INITIATOR.equals(cmd.initiatedBy())) {
            Optional<RefundRecord> replaySystem =
                    refundRepository.findSystemExceptionByTransactionId(cmd.tenantId(), txId);
            if (replaySystem.isPresent()) {
                RefundRecord existing = replaySystem.get();
                if (existing.orderId().equals(cmd.orderId()) && existing.amountPaise() == cmd.amountPaise()) {
                    return Optional.of(existing);
                }
                throw CommerceOsException.of(
                        ApiErrorCode.CONFLICT,
                        "A distinct system exception refund obligation already exists for this payment.");
            }
        }
        return Optional.empty();
    }

    private static void validateTransactionCompatibility(PaymentTransaction tx, ReserveExtendedRefundCommand cmd) {
        if (!tx.orderId().equals(cmd.orderId())) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Refund orderId does not match the target payment transaction.");
        }
        if (tx.type() != PaymentTransactionType.CAPTURE) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Refund obligations can only be committed against CAPTURE transactions.");
        }
        if (!tx.currency().equalsIgnoreCase(cmd.currency())) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Refund currency " + cmd.currency() + " mismatches captured transaction currency " + tx.currency()
                            + ".");
        }
    }

    private static void validateExtendedCommandBasics(ReserveExtendedRefundCommand cmd) {
        Objects.requireNonNull(cmd.tenantId(), "tenantId must not be null");
        Objects.requireNonNull(cmd.orderId(), "orderId must not be null");
        Objects.requireNonNull(cmd.refundChannel(), "refundChannel must not be null");
        Objects.requireNonNull(cmd.dbNow(), "dbNow must not be null");
        if (isBlank(cmd.operationKey()) || cmd.operationKey().length() > 128) {
            throw CommerceOsException.validationFailed(
                    "Invalid refund operationKey.",
                    List.of(new FieldViolation("/operationKey", "operationKey must be 1..128 characters.", "INVALID")));
        }
        if (isBlank(cmd.initiatedBy())) {
            throw CommerceOsException.validationFailed(
                    "Refund initiator is required.",
                    List.of(new FieldViolation("/initiatedBy", "initiatedBy is required.", "REQUIRED")));
        }
        if (cmd.amountPaise() <= 0 || cmd.amountPaise() > 9_007_199_254_740_991L) {
            throw CommerceOsException.validationFailed(
                    "Invalid refund amount.",
                    List.of(new FieldViolation("/amountPaise", "Refund amount must be positive.", "INVALID_AMOUNT")));
        }
        if (cmd.currency() == null || !"INR".equalsIgnoreCase(cmd.currency().trim())) {
            throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Only INR currency is supported in v1.");
        }
        validateLineAmountsSum(cmd);
    }

    private static void validateLineAmountsSum(ReserveExtendedRefundCommand cmd) {
        if (cmd.lines() == null || cmd.lines().isEmpty()) {
            return;
        }
        long lineSum = cmd.lines().stream()
                .mapToLong(RefundLineCommitment::amountPaise)
                .sum();
        if (lineSum != cmd.amountPaise()) {
            throw CommerceOsException.validationFailed(
                    "Refund component amounts do not match total refund amount.",
                    List.of(new FieldViolation(
                            "/lines", "Sum of refund line/component amounts must equal amountPaise.", "MISMATCH")));
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static void assertMatchingReplay(RefundRecord existing, ReserveExtendedRefundCommand cmd) {
        boolean sameOrder = existing.orderId().equals(cmd.orderId());
        boolean sameTx = cmd.paymentTransactionId() == null
                || Objects.equals(existing.paymentTransactionId(), cmd.paymentTransactionId());
        boolean sameCod =
                cmd.codCollectionId() == null || Objects.equals(existing.codCollectionId(), cmd.codCollectionId());
        boolean sameChannel = existing.refundChannel() == cmd.refundChannel();
        boolean sameAmount = existing.amountPaise() == cmd.amountPaise();
        boolean sameCurrency = existing.currency().equalsIgnoreCase(cmd.currency());
        boolean sameHash = cmd.requestHash() == null
                || existing.requestHash() == null
                || cmd.requestHash().equals(existing.requestHash());
        if (!sameOrder || !sameTx || !sameCod || !sameChannel || !sameAmount || !sameCurrency || !sameHash) {
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT,
                    "Refund operationKey was already committed with different request parameters or amount.");
        }
    }
}
