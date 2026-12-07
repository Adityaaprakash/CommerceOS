package com.commerceos.orders.application;

import com.commerceos.orders.domain.IdempotencyRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Durable tenant-scoped database idempotency port backed by {@code public.idempotency_records}.
 */
public interface OrderIdempotencyPort {

    void acquireOperationLock(UUID tenantId, String actorScope, String operation, String keyHash);

    IdempotencyBeginOutcome beginOrReplay(
            UUID tenantId,
            String actorScope,
            String operation,
            String keyHash,
            String requestHash,
            Instant dbNow,
            Duration ttl);

    void markCompleted(UUID tenantId, UUID recordId, UUID resourceId, Instant updatedAt);

    Optional<IdempotencyRecord> findByScope(UUID tenantId, String actorScope, String operation, String keyHash);

    record IdempotencyBeginOutcome(boolean replayed, UUID recordId, UUID existingResourceId) {

        public static IdempotencyBeginOutcome proceed(UUID recordId) {
            return new IdempotencyBeginOutcome(false, recordId, null);
        }

        public static IdempotencyBeginOutcome replay(UUID recordId, UUID resourceId) {
            return new IdempotencyBeginOutcome(true, recordId, resourceId);
        }
    }
}
