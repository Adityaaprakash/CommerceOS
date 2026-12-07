package com.commerceos.orders.application;

import com.commerceos.orders.domain.IdempotencyRecord;
import com.commerceos.orders.domain.IdempotencyResponseState;
import com.commerceos.orders.internal.persistence.IdempotencyRecordJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;

/**
 * Transactional PostgreSQL idempotency coordinator enforcing canonical payload fingerprinting,
 * cross-actor scope isolation, and snapshot refresh on concurrent commits under {@code REPEATABLE READ}.
 */
@Service
public class OrderIdempotencyService implements OrderIdempotencyPort {

    private final IdempotencyRecordJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public OrderIdempotencyService(
            IdempotencyRecordJdbcRepository repository, TenantTransactionExecutor tenantTxExecutor) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    @Override
    public void acquireOperationLock(UUID tenantId, String actorScope, String operation, String keyHash) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        repository.acquireOperationLock(tenantId, actorScope, operation, keyHash);
    }

    @Override
    public IdempotencyBeginOutcome beginOrReplay(
            UUID tenantId,
            String actorScope,
            String operation,
            String keyHash,
            String requestHash,
            Instant dbNow,
            Duration ttl) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(actorScope, "actorScope must not be null");
        Objects.requireNonNull(operation, "operation must not be null");
        Objects.requireNonNull(keyHash, "keyHash must not be null");
        Objects.requireNonNull(requestHash, "requestHash must not be null");
        Objects.requireNonNull(dbNow, "dbNow must not be null");
        Objects.requireNonNull(ttl, "ttl must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        Optional<IdempotencyRecord> existingOpt =
                repository.lockByScopeForUpdate(tenantId, actorScope, operation, keyHash);
        if (existingOpt.isPresent()) {
            return handleExistingRecord(existingOpt.get(), requestHash, dbNow, ttl);
        }

        IdempotencyRecord candidate = new IdempotencyRecord(
                UUID.randomUUID(),
                tenantId,
                actorScope,
                operation,
                keyHash,
                requestHash,
                null,
                IdempotencyResponseState.IN_PROGRESS,
                dbNow.plus(ttl),
                dbNow,
                dbNow);
        Optional<IdempotencyRecord> inserted = repository.insertIfAbsent(candidate);
        if (inserted.isEmpty()) {
            // Concurrent TX committed after our REPEATABLE READ snapshot started; retry with fresh snapshot.
            throw new ConcurrencyFailureException("Idempotency record committed concurrently; retry required.");
        }
        return IdempotencyBeginOutcome.proceed(inserted.get().id());
    }

    @Override
    public void markCompleted(UUID tenantId, UUID recordId, UUID resourceId, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int updated = repository.markCompleted(tenantId, recordId, resourceId, updatedAt);
        if (updated != 1) {
            throw new IllegalStateException("Expected single idempotency_records completion update for " + recordId);
        }
    }

    @Override
    public Optional<IdempotencyRecord> findByScope(UUID tenantId, String actorScope, String operation, String keyHash) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return repository.findByScope(tenantId, actorScope, operation, keyHash);
    }

    private IdempotencyBeginOutcome handleExistingRecord(
            IdempotencyRecord existing, String requestHash, Instant dbNow, Duration ttl) {
        boolean samePayload = constantTimeEquals(existing.requestHash(), requestHash);
        if (!samePayload) {
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT,
                    "Idempotency-Key was already used with a different checkout payload.");
        }
        if (existing.responseState() == IdempotencyResponseState.COMPLETED && existing.resourceId() != null) {
            return IdempotencyBeginOutcome.replay(existing.id(), existing.resourceId());
        }
        if (existing.responseState() == IdempotencyResponseState.IN_PROGRESS && dbNow.isBefore(existing.expiresAt())) {
            throw CommerceOsException.conflict("Checkout request with this Idempotency-Key is already in progress.");
        }
        repository.refreshRetryInProgress(existing.tenantId(), existing.id(), requestHash, dbNow.plus(ttl), dbNow);
        return IdempotencyBeginOutcome.proceed(existing.id());
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
