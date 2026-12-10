package com.commerceos.orders.application;

import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Orders-owned outbound port for the payments module's durable refund-obligation handoff. */
public interface OrderCancellationFinancialRecoveryPort {
    Optional<RecoveryCommitment> commitCapturedCancellationRecovery(CancellationRecoveryCommand command);

    record CancellationRecoveryCommand(
            UUID tenantId,
            UUID orderId,
            UUID cancellationRequestId,
            long amountPaise,
            String currency,
            ActorType actorType,
            String actorId,
            Instant dbNow) {}

    record RecoveryCommitment(UUID refundId, long amountPaise) {}
}
