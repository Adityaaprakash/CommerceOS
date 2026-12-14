package com.commerceos.orders.application;

import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Orders-owned outbound port for the payments module's durable refund-obligation handoff. */
public interface OrderCancellationFinancialRecoveryPort {
    Optional<RecoveryCommitment> commitCapturedCancellationRecovery(CancellationRecoveryCommand command);

    record RecoveredLine(UUID orderItemId, int quantity, long amountPaise) {}

    record CancellationRecoveryCommand(
            UUID tenantId,
            UUID orderId,
            UUID cancellationRequestId,
            long amountPaise,
            String currency,
            ActorType actorType,
            String actorId,
            Instant dbNow,
            List<RecoveredLine> lines) {

        public CancellationRecoveryCommand(
                UUID tenantId,
                UUID orderId,
                UUID cancellationRequestId,
                long amountPaise,
                String currency,
                ActorType actorType,
                String actorId,
                Instant dbNow) {
            this(
                    tenantId,
                    orderId,
                    cancellationRequestId,
                    amountPaise,
                    currency,
                    actorType,
                    actorId,
                    dbNow,
                    java.util.List.of());
        }
    }

    record RecoveryCommitment(UUID refundId, long amountPaise) {}
}
