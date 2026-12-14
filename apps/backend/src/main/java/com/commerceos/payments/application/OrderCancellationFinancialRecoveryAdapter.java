package com.commerceos.payments.application;

import com.commerceos.orders.application.OrderCancellationFinancialRecoveryPort;
import com.commerceos.orders.application.OrderRefundPort;
import com.commerceos.orders.application.OrderRefundPort.ItemEntitlementReservation;
import com.commerceos.orders.application.OrderRefundPort.ReserveOrderRefundCommand;
import com.commerceos.payments.application.RefundCommitmentService.RefundLineCommitment;
import com.commerceos.payments.application.RefundCommitmentService.ReserveExtendedRefundCommand;
import com.commerceos.payments.application.RefundCommitmentService.ReserveOutcome;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.payments.domain.RefundSourceType;
import com.commerceos.payments.internal.persistence.PaymentTransactionJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;

/** Payments-side implementation of the orders cancellation recovery port. */
@Service
public class OrderCancellationFinancialRecoveryAdapter implements OrderCancellationFinancialRecoveryPort {
    private final TenantTransactionExecutor tenantTxExecutor;
    private final PaymentTransactionJdbcRepository transactionRepository;
    private final RefundCommitmentService refundCommitmentService;
    private final OrderRefundPort orderRefundPort;

    public OrderCancellationFinancialRecoveryAdapter(
            TenantTransactionExecutor tenantTxExecutor,
            PaymentTransactionJdbcRepository transactionRepository,
            RefundCommitmentService refundCommitmentService,
            OrderRefundPort orderRefundPort) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.transactionRepository =
                Objects.requireNonNull(transactionRepository, "transactionRepository must not be null");
        this.refundCommitmentService =
                Objects.requireNonNull(refundCommitmentService, "refundCommitmentService must not be null");
        this.orderRefundPort = Objects.requireNonNull(orderRefundPort, "orderRefundPort must not be null");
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
                    List<RefundLineCommitment> itemCommitments = buildLineCommitments(command);
                    ReserveOutcome outcome =
                            refundCommitmentService.commitExtendedRefundObligationInTx(new ReserveExtendedRefundCommand(
                                    command.tenantId(),
                                    command.orderId(),
                                    tx.id(),
                                    null,
                                    null,
                                    command.cancellationRequestId(),
                                    command.amountPaise(),
                                    RefundChannel.GATEWAY,
                                    RefundSourceType.SYSTEM_CANCELLATION,
                                    "cancellation:" + command.cancellationRequestId(),
                                    null,
                                    command.amountPaise(),
                                    command.currency(),
                                    "ORDER_CANCELLATION",
                                    "Pre-dispatch order cancellation requires recovery",
                                    "ORDER_CANCELLATION",
                                    null,
                                    8,
                                    itemCommitments,
                                    command.dbNow()));
                    if (outcome.created()
                            && command.lines() != null
                            && !command.lines().isEmpty()) {
                        List<ItemEntitlementReservation> reservations = command.lines().stream()
                                .map(l -> new ItemEntitlementReservation(
                                        l.orderItemId(), null, null, l.quantity(), false))
                                .toList();
                        orderRefundPort.reserveRefundOrderEffectsInTx(new ReserveOrderRefundCommand(
                                command.tenantId(),
                                command.orderId(),
                                outcome.refund().id(),
                                null,
                                command.cancellationRequestId(),
                                false,
                                reservations,
                                command.dbNow()));
                    }
                    return new RecoveryCommitment(
                            outcome.refund().id(), outcome.refund().amountPaise());
                });
    }

    private static List<RefundLineCommitment> buildLineCommitments(CancellationRecoveryCommand command) {
        if (command.lines() == null || command.lines().isEmpty()) {
            return List.of(new RefundLineCommitment(
                    null, null, null, RefundItemComponentType.ORDER_ADJUSTMENT, 0, command.amountPaise()));
        }
        List<RefundLineCommitment> list = new ArrayList<>();
        long lineSum = 0L;
        for (RecoveredLine line : command.lines()) {
            if (line.amountPaise() > 0L) {
                list.add(new RefundLineCommitment(
                        line.orderItemId(),
                        null,
                        null,
                        RefundItemComponentType.ITEM,
                        line.quantity(),
                        line.amountPaise()));
                lineSum = Math.addExact(lineSum, line.amountPaise());
            }
        }
        long remainder = command.amountPaise() - lineSum;
        if (remainder > 0L) {
            list.add(new RefundLineCommitment(null, null, null, RefundItemComponentType.SHIPPING, 0, remainder));
        }
        return list;
    }
}
