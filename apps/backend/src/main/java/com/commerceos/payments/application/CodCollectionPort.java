package com.commerceos.payments.application;

import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Application port exported by {@code payments} for atomic COD collection obligation creation
 * during checkout and safe read projections.
 */
public interface CodCollectionPort {

    CodCollectionView createDueCollection(CreateDueCodCollectionCommand command);

    Optional<CodCollectionView> findByOrderId(UUID tenantId, UUID orderId);

    record CreateDueCodCollectionCommand(
            UUID tenantId,
            UUID orderId,
            long expectedAmountPaise,
            String currency,
            ActorType actorType,
            String actorId,
            String correlationId) {}

    record CodCollectionView(
            UUID id,
            UUID tenantId,
            UUID orderId,
            long expectedAmountPaise,
            Long collectedAmountPaise,
            String currency,
            CodCollectionStatus status,
            Instant collectedAt,
            Instant reconciledAt,
            long version,
            Instant createdAt,
            Instant updatedAt,
            boolean idempotentReplay) {

        public static CodCollectionView from(CodCollection collection, boolean idempotentReplay) {
            return new CodCollectionView(
                    collection.id(),
                    collection.tenantId(),
                    collection.orderId(),
                    collection.expectedAmountPaise(),
                    collection.collectedAmountPaise(),
                    collection.currency(),
                    collection.status(),
                    collection.collectedAt(),
                    collection.reconciledAt(),
                    collection.version(),
                    collection.createdAt(),
                    collection.updatedAt(),
                    idempotentReplay);
        }
    }
}
