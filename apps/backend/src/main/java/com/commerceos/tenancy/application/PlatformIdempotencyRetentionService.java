package com.commerceos.tenancy.application;

import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Bounded retention service purging expired {@code public.platform_idempotency_records} strictly
 * older than the configured retention age (7 days default) when provisioning has completed.
 */
@Service
public class PlatformIdempotencyRetentionService {

    private final TenancyJdbcRepository repository;
    private final TransactionTemplate txTemplate;

    public PlatformIdempotencyRetentionService(
            TenancyJdbcRepository repository, PlatformTransactionManager transactionManager) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public int purgeExpired(Instant now, Duration retentionAge, int batchSize) {
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(retentionAge, "retentionAge must not be null");
        if (retentionAge.isZero() || retentionAge.isNegative()) {
            throw new IllegalArgumentException("retentionAge must be positive");
        }
        if (batchSize < 1 || batchSize > 500) {
            throw new IllegalArgumentException("batchSize must be between 1 and 500");
        }
        Instant cutoff = now.minus(retentionAge);
        Integer purged =
                txTemplate.execute(status -> repository.purgeExpiredPlatformIdempotency(now, cutoff, batchSize));
        return purged == null ? 0 : purged;
    }
}
