package com.commerceos.payments.application;

import com.commerceos.payments.domain.CodCollection;
import com.commerceos.payments.domain.CodCollectionSource;
import com.commerceos.payments.domain.CodCollectionStatus;
import com.commerceos.shared.audit.ActorType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Application port exported by {@code payments} for atomic COD collection obligation creation,
 * financial ledger lifecycle transitions, and tenant-scoped projections.
 */
public interface CodCollectionPort {

    CodCollectionView createDueCollection(CreateDueCodCollectionCommand command);

    CodCollectionDetail recordCollected(RecordCodCollectedCommand command);

    CodCollectionDetail reconcile(ReconcileCodCollectionCommand command);

    CodCollectionDetail markFailed(FailCodCollectionCommand command);

    CodCollectionDetail markReturned(ReturnCodCollectionCommand command);

    Optional<CodCollectionView> findByOrderId(UUID tenantId, UUID orderId);

    Optional<CodCollectionDetail> findDetailByOrderId(UUID tenantId, UUID orderId);

    Optional<CodCollectionDetail> findDetailById(UUID tenantId, UUID collectionId);

    CodCollectionPage listByTenant(
            UUID tenantId, CodCollectionStatus status, Instant cursorCreatedAt, UUID cursorId, int limit);

    record CreateDueCodCollectionCommand(
            UUID tenantId,
            UUID orderId,
            long expectedAmountPaise,
            String currency,
            ActorType actorType,
            String actorId,
            String correlationId) {}

    record RecordCodCollectedCommand(
            UUID tenantId,
            UUID orderId,
            long collectedAmountPaise,
            CodCollectionSource source,
            String collectionEvidence,
            Instant collectedAt,
            ActorType actorType,
            String actorId,
            String correlationId) {}

    record ReconcileCodCollectionCommand(
            UUID tenantId,
            UUID orderId,
            Long expectedCollectedAmountPaise,
            String currency,
            String remittanceRef,
            Instant reconciledAt,
            ActorType actorType,
            String actorId,
            String correlationId) {

        public ReconcileCodCollectionCommand(
                UUID tenantId,
                UUID orderId,
                String remittanceRef,
                Instant reconciledAt,
                ActorType actorType,
                String actorId,
                String correlationId) {
            this(tenantId, orderId, null, null, remittanceRef, reconciledAt, actorType, actorId, correlationId);
        }
    }

    record FailCodCollectionCommand(
            UUID tenantId,
            UUID orderId,
            String failureReason,
            ActorType actorType,
            String actorId,
            String correlationId) {}

    record ReturnCodCollectionCommand(
            UUID tenantId,
            UUID orderId,
            String returnReason,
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

    record CodCollectionDetail(
            UUID id,
            UUID tenantId,
            UUID orderId,
            long expectedAmountPaise,
            Long collectedAmountPaise,
            String currency,
            CodCollectionStatus status,
            CodCollectionSource collectionSource,
            String collectionEvidence,
            Instant collectedAt,
            String collectedBy,
            String remittanceRef,
            Instant reconciledAt,
            String reconciledBy,
            String failureReason,
            String returnReason,
            long version,
            Instant createdAt,
            Instant updatedAt,
            boolean idempotentReplay) {

        public static CodCollectionDetail from(CodCollection collection, boolean idempotentReplay) {
            return new CodCollectionDetail(
                    collection.id(),
                    collection.tenantId(),
                    collection.orderId(),
                    collection.expectedAmountPaise(),
                    collection.collectedAmountPaise(),
                    collection.currency(),
                    collection.status(),
                    collection.collectionSource(),
                    collection.collectionEvidence(),
                    collection.collectedAt(),
                    collection.collectedBy(),
                    collection.remittanceRef(),
                    collection.reconciledAt(),
                    collection.reconciledBy(),
                    collection.failureReason(),
                    collection.returnReason(),
                    collection.version(),
                    collection.createdAt(),
                    collection.updatedAt(),
                    idempotentReplay);
        }
    }

    record CodCollectionPage(
            List<CodCollectionDetail> items, Instant nextCursorCreatedAt, UUID nextCursorId, boolean hasMore) {}
}
