package com.commerceos.platformops.internal.outbox;

import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxEventHandler;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Coordinates atomic claiming, lock-free handler execution, fenced completion, exponential retry
 * backoff, expired-lease recovery, and dead-letter transitioning for transactional outbox rows.
 *
 * <p>{@code claim_token} fencing prevents stale workers from mutating or overwriting newer database
 * lease state, but outbox dispatch remains strictly <strong>at-least-once</strong> and does not
 * guarantee exactly-once external side effects. Downstream consumers must remain idempotent on
 * {@code (tenant_id, event_id)}/{@code event_id} and external gateways/couriers must implement
 * idempotency keys and provider-level reconciliation (Phases 6C/7B/7D).
 */
@Service
public class OutboxCoordinator {

    private static final Logger log = LoggerFactory.getLogger(OutboxCoordinator.class);
    private static final int MAX_ERROR_CODE_LENGTH = 64;
    private static final int MAX_ERROR_SUMMARY_LENGTH = 500;
    private static final int MAX_BATCH_UPPER_BOUND = 500;

    private final JdbcClient jdbcClient;
    private final TransactionTemplate requiresNewTx;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final Clock clock;
    private final List<OutboxEventHandler> handlers;
    private final int defaultBatchSize;
    private final Duration defaultLeaseDuration;
    private final long baseRetrySeconds;
    private final long maxRetrySeconds;

    public OutboxCoordinator(
            JdbcClient jdbcClient,
            PlatformTransactionManager transactionManager,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock,
            List<OutboxEventHandler> handlers,
            @Value("${commerceos.worker.outbox-batch-size:25}") int defaultBatchSize,
            @Value("${commerceos.worker.outbox-lease-seconds:30}") long defaultLeaseSeconds,
            @Value("${commerceos.worker.outbox-base-retry-seconds:5}") long baseRetrySeconds,
            @Value("${commerceos.worker.outbox-max-retry-seconds:300}") long maxRetrySeconds) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.requiresNewTx = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.handlers = handlers == null ? List.of() : List.copyOf(handlers);
        if (defaultBatchSize < 1 || defaultBatchSize > MAX_BATCH_UPPER_BOUND) {
            throw new IllegalArgumentException("defaultBatchSize must be between 1 and " + MAX_BATCH_UPPER_BOUND);
        }
        if (defaultLeaseSeconds < 1L) {
            throw new IllegalArgumentException("defaultLeaseSeconds must be >= 1");
        }
        if (baseRetrySeconds < 1L || maxRetrySeconds < baseRetrySeconds) {
            throw new IllegalArgumentException("retry bounds must satisfy 1 <= baseRetrySeconds <= maxRetrySeconds");
        }
        this.defaultBatchSize = defaultBatchSize;
        this.defaultLeaseDuration = Duration.ofSeconds(defaultLeaseSeconds);
        this.baseRetrySeconds = baseRetrySeconds;
        this.maxRetrySeconds = maxRetrySeconds;
    }

    /**
     * Executes one full poll-and-dispatch cycle using short claim and completion transactions
     * while executing handlers completely outside database transactions and row locks.
     */
    public int processOnce(OutboxScope scope, String workerId) {
        return processOnce(scope, workerId, defaultBatchSize, defaultLeaseDuration);
    }

    public int processOnce(OutboxScope scope, String workerId, int batchSize, Duration leaseDuration) {
        List<OutboxClaim> claimed = claimBatch(scope, workerId, batchSize, leaseDuration);
        for (OutboxClaim claim : claimed) {
            dispatchOutsideTransaction(claim);
        }
        return claimed.size();
    }

    public int processTenantOnce(UUID tenantId, String workerId) {
        return processTenantOnce(tenantId, workerId, defaultBatchSize, defaultLeaseDuration);
    }

    public int processTenantOnce(UUID tenantId, String workerId, int batchSize, Duration leaseDuration) {
        List<OutboxClaim> claimed = claimTenantBatch(tenantId, workerId, batchSize, leaseDuration);
        for (OutboxClaim claim : claimed) {
            dispatchOutsideTransaction(claim);
        }
        return claimed.size();
    }

    /**
     * Recovers expired leases and atomically claims up to {@code batchSize} eligible rows using
     * {@code FOR UPDATE SKIP LOCKED}, returning released claims with unique fencing tokens.
     * For {@link OutboxScope#TENANT}, requires {@link TenantContextHolder} to be bound.
     */
    public List<OutboxClaim> claimBatch(OutboxScope scope, String workerId, int batchSize, Duration leaseDuration) {
        Objects.requireNonNull(scope, "scope must not be null");
        if (scope == OutboxScope.TENANT) {
            return claimTenantBatch(TenantContextHolder.requireCurrentTenantId(), workerId, batchSize, leaseDuration);
        }
        validateClaimArgs(workerId, batchSize, leaseDuration);
        OutboxTable table = OutboxTable.forScope(scope);
        Instant now = clock.instant();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime leaseUntilUtc = OffsetDateTime.ofInstant(now.plus(leaseDuration), ZoneOffset.UTC);
        String safeWorkerId = SafeMetadataSanitizer.sanitizeSummary(workerId, 128);

        return requiresNewTx.execute(
                status -> executeClaimInTx(table, scope, nowUtc, leaseUntilUtc, batchSize, safeWorkerId));
    }

    public List<OutboxClaim> claimTenantBatch(UUID tenantId, String workerId, int batchSize, Duration leaseDuration) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        validateClaimArgs(workerId, batchSize, leaseDuration);
        Instant now = clock.instant();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime leaseUntilUtc = OffsetDateTime.ofInstant(now.plus(leaseDuration), ZoneOffset.UTC);
        String safeWorkerId = SafeMetadataSanitizer.sanitizeSummary(workerId, 128);

        return tenantTxExecutor.executeInNewTenantTransaction(
                tenantId,
                () -> executeClaimInTx(
                        OutboxTable.TENANT, OutboxScope.TENANT, nowUtc, leaseUntilUtc, batchSize, safeWorkerId));
    }

    /**
     * Sweeps expired PROCESSING leases directly to FAILED or DEAD_LETTER without blocking on active rows.
     */
    public int recoverExpiredLeases(OutboxScope scope) {
        Objects.requireNonNull(scope, "scope must not be null");
        if (scope == OutboxScope.TENANT) {
            return recoverExpiredTenantLeases(TenantContextHolder.requireCurrentTenantId());
        }
        OutboxTable table = OutboxTable.forScope(scope);
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        Integer recovered = requiresNewTx.execute(status -> recoverExpiredLeasesInTx(table, nowUtc));
        return recovered != null ? recovered : 0;
    }

    public int recoverExpiredTenantLeases(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        Integer recovered = tenantTxExecutor.executeInNewTenantTransaction(
                tenantId, () -> recoverExpiredLeasesInTx(OutboxTable.TENANT, nowUtc));
        return recovered != null ? recovered : 0;
    }

    /**
     * Completes a claimed row as PUBLISHED only when its fencing claim token still matches.
     */
    public boolean completePublished(OutboxClaim claim) {
        Objects.requireNonNull(claim, "claim must not be null");
        OutboxTable table = OutboxTable.forScope(claim.scope());
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

        Integer updated;
        if (claim.scope() == OutboxScope.TENANT) {
            UUID tenantId = Objects.requireNonNull(claim.tenantId(), "tenantId must not be null for tenant claim");
            updated = tenantTxExecutor.executeInNewTenantTransaction(
                    tenantId, () -> executeCompletePublished(table, claim, nowUtc));
        } else {
            updated = requiresNewTx.execute(status -> executeCompletePublished(table, claim, nowUtc));
        }

        boolean applied = updated != null && updated == 1;
        if (!applied) {
            log.warn(
                    "Rejected stale outbox completion for scope={} id={} eventId={} attempts={}",
                    claim.scope(),
                    claim.id(),
                    claim.eventId(),
                    claim.attempts());
        }
        return applied;
    }

    /**
     * Records handler failure using fencing token protection, scheduling exponential retry backoff
     * or transitioning to DEAD_LETTER when terminal or max attempts are exhausted.
     */
    public boolean recordFailure(OutboxClaim claim, String errorCode, String errorSummary, boolean terminal) {
        return recordFailure(claim, errorCode, errorSummary, terminal, null);
    }

    public boolean recordFailure(
            OutboxClaim claim, String errorCode, String errorSummary, boolean terminal, Duration retryAfter) {
        Objects.requireNonNull(claim, "claim must not be null");
        OutboxTable table = OutboxTable.forScope(claim.scope());
        Instant now = clock.instant();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        String safeCode = sanitizeErrorCode(errorCode);
        String safeSummary = SafeMetadataSanitizer.sanitizeSummary(errorSummary, MAX_ERROR_SUMMARY_LENGTH);

        boolean moveToDeadLetter = terminal || claim.attempts() >= claim.maxAttempts();
        long backoffSeconds = computeEffectiveBackoffSeconds(claim.attempts(), retryAfter);
        OffsetDateTime nextAvailableAt = OffsetDateTime.ofInstant(now.plusSeconds(backoffSeconds), ZoneOffset.UTC);

        Integer updated;
        if (claim.scope() == OutboxScope.TENANT) {
            UUID tenantId = Objects.requireNonNull(claim.tenantId(), "tenantId must not be null for tenant claim");
            updated = tenantTxExecutor.executeInNewTenantTransaction(
                    tenantId,
                    () -> executeRecordFailure(
                            table, claim, moveToDeadLetter, nowUtc, nextAvailableAt, safeCode, safeSummary));
        } else {
            updated = requiresNewTx.execute(status -> executeRecordFailure(
                    table, claim, moveToDeadLetter, nowUtc, nextAvailableAt, safeCode, safeSummary));
        }

        boolean applied = updated != null && updated == 1;
        if (!applied) {
            log.warn(
                    "Rejected stale outbox failure update for scope={} id={} eventId={} attempts={}",
                    claim.scope(),
                    claim.id(),
                    claim.eventId(),
                    claim.attempts());
        }
        return applied;
    }

    private static void validateClaimArgs(String workerId, int batchSize, Duration leaseDuration) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        if (batchSize < 1 || batchSize > MAX_BATCH_UPPER_BOUND) {
            throw new IllegalArgumentException("batchSize must be between 1 and " + MAX_BATCH_UPPER_BOUND);
        }
        Objects.requireNonNull(leaseDuration, "leaseDuration must not be null");
        if (leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration must be positive");
        }
    }

    private List<OutboxClaim> executeClaimInTx(
            OutboxTable table,
            OutboxScope scope,
            OffsetDateTime nowUtc,
            OffsetDateTime leaseUntilUtc,
            int batchSize,
            String safeWorkerId) {
        recoverExpiredLeasesInTx(table, nowUtc);
        return jdbcClient
                .sql(table.claimBatchSql())
                .param("now", nowUtc)
                .param("batchSize", batchSize)
                .param("workerId", safeWorkerId)
                .param("leaseUntil", leaseUntilUtc)
                .query((rs, rowNum) -> new OutboxClaim(
                        rs.getObject("id", UUID.class),
                        scope,
                        rs.getObject("tenant_id", UUID.class),
                        rs.getObject("event_id", UUID.class),
                        rs.getString("aggregate_type"),
                        rs.getString("aggregate_id"),
                        rs.getLong("aggregate_version"),
                        rs.getString("type"),
                        rs.getInt("schema_version"),
                        rs.getString("safe_payload_json"),
                        rs.getInt("attempts"),
                        rs.getInt("max_attempts"),
                        rs.getObject("claim_token", UUID.class),
                        rs.getObject("lease_until", OffsetDateTime.class).toInstant(),
                        rs.getString("replay_target_consumer")))
                .list();
    }

    private int executeCompletePublished(OutboxTable table, OutboxClaim claim, OffsetDateTime nowUtc) {
        return jdbcClient
                .sql(table.completePublishedSql())
                .param("id", claim.id())
                .param("claimToken", claim.claimToken())
                .param("now", nowUtc)
                .update();
    }

    private int executeRecordFailure(
            OutboxTable table,
            OutboxClaim claim,
            boolean moveToDeadLetter,
            OffsetDateTime nowUtc,
            OffsetDateTime nextAvailableAt,
            String safeCode,
            String safeSummary) {
        if (moveToDeadLetter) {
            return jdbcClient
                    .sql(table.recordDeadLetterSql())
                    .param("id", claim.id())
                    .param("claimToken", claim.claimToken())
                    .param("now", nowUtc)
                    .param("errorCode", safeCode)
                    .param("errorSummary", safeSummary)
                    .update();
        }
        return jdbcClient
                .sql(table.recordRetryFailureSql())
                .param("id", claim.id())
                .param("claimToken", claim.claimToken())
                .param("nextAvailableAt", nextAvailableAt)
                .param("errorCode", safeCode)
                .param("errorSummary", safeSummary)
                .update();
    }

    long computeEffectiveBackoffSeconds(int attemptNumber, Duration retryAfter) {
        long baseBackoff = computeBackoffSeconds(attemptNumber);
        if (retryAfter == null || retryAfter.isZero() || retryAfter.isNegative()) {
            return baseBackoff;
        }
        long clampedRetryAfter = Math.min(maxRetrySeconds, Math.max(baseRetrySeconds, retryAfter.toSeconds()));
        return Math.max(baseBackoff, clampedRetryAfter);
    }

    long computeBackoffSeconds(int attemptNumber) {
        int exponent = Math.max(0, attemptNumber - 1);
        if (exponent >= 31) {
            return maxRetrySeconds;
        }
        long multiplier = 1L << exponent;
        if (multiplier > Long.MAX_VALUE / baseRetrySeconds) {
            return maxRetrySeconds;
        }
        return Math.min(maxRetrySeconds, baseRetrySeconds * multiplier);
    }

    private int recoverExpiredLeasesInTx(OutboxTable table, OffsetDateTime nowUtc) {
        int deadLettered = jdbcClient
                .sql(table.recoverExpiredDeadLetterSql())
                .param("now", nowUtc)
                .update();
        int retried = jdbcClient
                .sql(table.recoverExpiredRetryableSql())
                .param("now", nowUtc)
                .update();
        return deadLettered + retried;
    }

    private void dispatchOutsideTransaction(OutboxClaim claim) {
        if (claim.scope() == OutboxScope.TENANT && claim.tenantId() != null) {
            TenantContextHolder.Scope scope = TenantContextHolder.open(TenantContext.ofId(claim.tenantId()));
            try {
                invokeHandlersOutsideTransaction(claim);
            } finally {
                scope.close();
            }
            return;
        }
        invokeHandlersOutsideTransaction(claim);
    }

    private void invokeHandlersOutsideTransaction(OutboxClaim claim) {
        try {
            List<OutboxEventHandler> matchingHandlers = handlers.stream()
                    .filter(handler -> handler.supports(claim))
                    .filter(handler -> matchesReplayConsumer(claim, handler))
                    .toList();
            if (matchingHandlers.isEmpty()) {
                throw new OutboxHandlingException(
                        "NO_OUTBOX_HANDLER", "No handler registered for event type " + claim.eventType(), false);
            }
            for (OutboxEventHandler handler : matchingHandlers) {
                handler.handle(claim);
            }
            completePublished(claim);
        } catch (OutboxHandlingException ex) {
            recordFailure(claim, ex.errorCode(), ex.getMessage(), ex.terminal(), ex.retryAfter());
        } catch (RuntimeException ex) {
            recordFailure(claim, "OUTBOX_HANDLER_ERROR", ex.getMessage(), false);
        }
    }

    private static boolean matchesReplayConsumer(OutboxClaim claim, OutboxEventHandler handler) {
        String target = claim.replayTargetConsumer();
        return target == null || "ALL".equals(target) || target.equals(handler.consumerGroup());
    }

    private static String sanitizeErrorCode(String errorCode) {
        if (errorCode == null || errorCode.isBlank()) {
            return "OUTBOX_ERROR";
        }
        String sanitized = SafeMetadataSanitizer.sanitizeSummary(errorCode, MAX_ERROR_CODE_LENGTH);
        return sanitized.isBlank() ? "OUTBOX_ERROR" : sanitized;
    }
}
