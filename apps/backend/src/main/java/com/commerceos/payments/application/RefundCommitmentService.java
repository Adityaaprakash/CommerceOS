package com.commerceos.payments.application;

import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionType;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundExecutionStage;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundStatus;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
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
 * Authoritative PostgreSQL-locked cumulative refund commitment guard (Phase 6C.5 and reusable
 * Phase 7C contract). Acquires {@code SELECT ... FOR UPDATE} on the captured
 * {@code public.payment_transactions} row before evaluating committed balances across
 * {@code REQUESTED}, {@code SUBMITTED}, {@code SUCCEEDED}, and uncertain {@code public.refunds} rows.
 */
@Service
public class RefundCommitmentService {

    private final TenantTransactionExecutor tenantTxExecutor;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final RefundRecordJdbcRepository refundRepository;

    public RefundCommitmentService(
            TenantTransactionExecutor tenantTxExecutor,
            PaymentTransactionJdbcRepository transactionRepository,
            RefundRecordJdbcRepository refundRepository) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.refundRepository = Objects.requireNonNull(refundRepository, "refundRepository must not be null");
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

    public record ReserveOutcome(boolean created, RefundRecord refund, long cumulativeCommittedPaise) {}

    public ReserveOutcome commitRefundObligationInTx(ReserveRefundCommitmentCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        validateCommandBasics(cmd);
        tenantTxExecutor.bindCurrentTransactionToTenant(cmd.tenantId());

        PaymentTransaction tx = transactionRepository
                .lockByIdForUpdate(cmd.tenantId(), cmd.paymentTransactionId())
                .orElseThrow(() -> CommerceOsException.notFound("Captured payment transaction was not found."));
        validateTransactionCompatibility(tx, cmd);

        Optional<RefundRecord> replay = findExistingObligationForReplay(cmd, tx.id());
        if (replay.isPresent()) {
            long total = refundRepository.sumCommittedAmountForTransaction(cmd.tenantId(), tx.id());
            return new ReserveOutcome(false, replay.get(), total);
        }

        long committedBefore = refundRepository.sumCommittedAmountForTransaction(cmd.tenantId(), tx.id());
        long remaining = tx.amountPaise() - committedBefore;
        if (cmd.amountPaise() > remaining) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Requested refund " + cmd.amountPaise()
                            + " paise exceeds remaining refundable balance "
                            + Math.max(0L, remaining) + " paise.");
        }

        UUID refundId = UUID.randomUUID();
        String receipt =
                cmd.refundChannel() == RefundChannel.GATEWAY ? RefundRecord.deriveProviderReceipt(refundId) : null;
        RefundRecord candidate = new RefundRecord(
                refundId,
                cmd.tenantId(),
                cmd.orderId(),
                tx.id(),
                tx.connectionId(),
                tx.providerPaymentId(),
                tx.mode(),
                tx.expectedExternalAccountId(),
                cmd.refundChannel(),
                cmd.operationKey(),
                receipt,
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
        long committedAfter = refundRepository.sumCommittedAmountForTransaction(cmd.tenantId(), tx.id());
        if (committedAfter > tx.amountPaise()) {
            throw CommerceOsException.of(
                    ApiErrorCode.REFUND_LIMIT_EXCEEDED,
                    "Cumulative committed refunds exceeded captured transaction total.");
        }
        return new ReserveOutcome(inserted.inserted(), inserted.refund(), committedAfter);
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

    private Optional<RefundRecord> findExistingObligationForReplay(ReserveRefundCommitmentCommand cmd, UUID txId) {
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

    private static void validateTransactionCompatibility(PaymentTransaction tx, ReserveRefundCommitmentCommand cmd) {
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

    private static void validateCommandBasics(ReserveRefundCommitmentCommand cmd) {
        Objects.requireNonNull(cmd.tenantId(), "tenantId must not be null");
        Objects.requireNonNull(cmd.orderId(), "orderId must not be null");
        Objects.requireNonNull(cmd.paymentTransactionId(), "paymentTransactionId must not be null");
        Objects.requireNonNull(cmd.refundChannel(), "refundChannel must not be null");
        Objects.requireNonNull(cmd.dbNow(), "dbNow must not be null");
        if (cmd.operationKey() == null
                || cmd.operationKey().isBlank()
                || cmd.operationKey().length() > 128) {
            throw CommerceOsException.validationFailed(
                    "Invalid refund operationKey.",
                    List.of(new FieldViolation("/operationKey", "operationKey must be 1..128 characters.", "INVALID")));
        }
        if (cmd.initiatedBy() == null || cmd.initiatedBy().isBlank()) {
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
    }

    private static void assertMatchingReplay(RefundRecord existing, ReserveRefundCommitmentCommand cmd) {
        boolean sameOrder = existing.orderId().equals(cmd.orderId());
        boolean sameTx = Objects.equals(existing.paymentTransactionId(), cmd.paymentTransactionId());
        boolean sameAmount = existing.amountPaise() == cmd.amountPaise();
        boolean sameCurrency = existing.currency().equalsIgnoreCase(cmd.currency());
        if (!sameOrder || !sameTx || !sameAmount || !sameCurrency) {
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT,
                    "Refund operationKey was already committed with different order, payment, currency, or amount.");
        }
    }
}
