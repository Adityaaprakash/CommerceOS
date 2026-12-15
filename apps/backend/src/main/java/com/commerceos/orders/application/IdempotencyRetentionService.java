package com.commerceos.orders.application;

import com.commerceos.orders.internal.persistence.IdempotencyRecordJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Bounded retention service purging expired tenant-scoped {@code public.idempotency_records}
 * strictly older than the configured retention age (7 days default) only when no active request
 * or unresolved commerce/payment/fulfilment/refund operation depends on the record.
 */
@Service
public class IdempotencyRetentionService {

    private final IdempotencyRecordJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public IdempotencyRetentionService(
            IdempotencyRecordJdbcRepository repository, TenantTransactionExecutor tenantTxExecutor) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public int purgeExpiredForTenant(UUID tenantId, Instant now, Duration retentionAge, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(retentionAge, "retentionAge must not be null");
        if (retentionAge.isZero() || retentionAge.isNegative()) {
            throw new IllegalArgumentException("retentionAge must be positive");
        }
        if (batchSize < 1 || batchSize > 500) {
            throw new IllegalArgumentException("batchSize must be between 1 and 500");
        }
        Instant cutoff = now.minus(retentionAge);
        return tenantTxExecutor.executeInNewTenantTransaction(
                tenantId, () -> repository.purgeExpired(tenantId, now, cutoff, batchSize));
    }
}
