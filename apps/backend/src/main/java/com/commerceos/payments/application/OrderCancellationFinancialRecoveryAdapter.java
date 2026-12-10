package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderCancellationFinancialRecoveryPort;
import com.commerceos.payments.application.RefundCommitmentService.ReserveOutcome;
import com.commerceos.payments.application.RefundCommitmentService.ReserveRefundCommitmentCommand;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;

/** Payments-side implementation of the orders cancellation recovery port. */
@Service
public class OrderCancellationFinancialRecoveryAdapter implements OrderCancellationFinancialRecoveryPort {
    private final TenantTransactionExecutor tenantTxExecutor;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final RefundCommitmentService refundCommitmentService;

    public OrderCancellationFinancialRecoveryAdapter(
            TenantTransactionExecutor tenantTxExecutor,
            PaymentTransactionJdbcRepository transactionRepository,
            RefundCommitmentService refundCommitmentService) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.refundCommitmentService =
                Objects.requireNonNull(refundCommitmentService, "refundCommitmentService must not be null");
    }

    @Override
    public Optional<RecoveryCommitment> commitCapturedCancellationRecovery(CancellationRecoveryCommand command) {
        if (command.amountPaise() <= 0L) {
            return Optional.empty();
        }
        tenantTxExecutor.bindCurrentTransactionToTenant(command.tenantId());
        return transactionRepository
                .findOrderFundingTransaction(command.tenantId(), command.orderId())
                .map(tx -> {
                    ReserveOutcome outcome =
                            refundCommitmentService.commitRefundObligationInTx(new ReserveRefundCommitmentCommand(
                                    command.tenantId(),
                                    command.orderId(),
                                    tx.id(),
                                    RefundChannel.GATEWAY,
                                    "cancellation:" + command.cancellationRequestId(),
                                    command.amountPaise(),
                                    command.currency(),
                                    "ORDER_CANCELLATION",
                                    "Pre-dispatch order cancellation requires recovery",
                                    "ORDER_CANCELLATION",
                                    8,
                                    command.dbNow()));
                    return new RecoveryCommitment(
                            outcome.refund().id(), outcome.refund().amountPaise());
                });
    }
}
