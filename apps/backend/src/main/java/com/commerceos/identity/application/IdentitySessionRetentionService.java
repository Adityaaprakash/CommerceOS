package com.commerceos.identity.application;

import com.commerceos.identity.internal.persistence.IdentityRetentionJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Bounded retention service removing expired/revoked sessions and verification tokens beyond their
 * retention age while protecting active sessions, live rotation families, and recent tombstones.
 */
@Service
public class IdentitySessionRetentionService {

    private final IdentityRetentionJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final TransactionTemplate globalTxTemplate;

    public IdentitySessionRetentionService(
            IdentityRetentionJdbcRepository repository,
            TenantTransactionExecutor tenantTxExecutor,
            PlatformTransactionManager transactionManager) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.globalTxTemplate = new TransactionTemplate(transactionManager);
        this.globalTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record GlobalSessionCleanupOutcome(
            int merchantSessionsPurged, int platformSessionsPurged, int merchantTokensPurged) {

        public int totalSessionsPurged() {
            return merchantSessionsPurged + platformSessionsPurged;
        }
    }

    public record ShopperSessionCleanupOutcome(int shopperSessionsPurged, int shopperTokensPurged) {}

    public GlobalSessionCleanupOutcome purgeGlobalSessionsAndTokens(Instant now, Duration retentionAge, int batchSize) {
        Instant cutoff = validateAndComputeCutoff(now, retentionAge, batchSize);
        return Objects.requireNonNull(globalTxTemplate.execute(status -> {
            int merchantSessions = repository.purgeExpiredMerchantSessions(now, cutoff, batchSize);
            int platformSessions = repository.purgeExpiredPlatformSessions(now, cutoff, batchSize);
            int merchantTokens = repository.purgeExpiredMerchantVerificationTokens(cutoff, batchSize);
            return new GlobalSessionCleanupOutcome(merchantSessions, platformSessions, merchantTokens);
        }));
    }

    public ShopperSessionCleanupOutcome purgeTenantShopperSessionsAndTokens(
            UUID tenantId, Instant now, Duration retentionAge, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Instant cutoff = validateAndComputeCutoff(now, retentionAge, batchSize);
        return tenantTxExecutor.executeInNewTenantTransaction(tenantId, () -> {
            int sessions = repository.purgeExpiredShopperSessions(tenantId, now, cutoff, batchSize);
            int tokens = repository.purgeExpiredShopperVerificationTokens(tenantId, cutoff, batchSize);
            return new ShopperSessionCleanupOutcome(sessions, tokens);
        });
    }

    private static Instant validateAndComputeCutoff(Instant now, Duration retentionAge, int batchSize) {
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(retentionAge, "retentionAge must not be null");
        if (retentionAge.isZero() || retentionAge.isNegative()) {
            throw new IllegalArgumentException("retentionAge must be positive");
        }
        if (batchSize < 1 || batchSize > 500) {
            throw new IllegalArgumentException("batchSize must be between 1 and 500");
        }
        return now.minus(retentionAge);
    }
}
