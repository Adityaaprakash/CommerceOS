package com.commerceos.payments.application;

import com.commerceos.payments.internal.persistence.WebhookEventJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Redacts raw encrypted payment webhook payloads older than the configured retention age (30 days
 * default) while preserving deduplication identities, {@code payload_hash}, and unresolved
 * payment/refund reconciliation evidence.
 */
@Service
public class PaymentWebhookRetentionService {

    public static final String REDACTION_POLICY = "PAYMENT_WEBHOOK_30D_V1";

    private final WebhookEventJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public PaymentWebhookRetentionService(
            WebhookEventJdbcRepository repository, TenantTransactionExecutor tenantTxExecutor) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public int redactEligiblePayloadsForTenant(UUID tenantId, Instant now, Duration retentionAge, int batchSize) {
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
                tenantId, () -> repository.redactEligiblePayloads(tenantId, cutoff, REDACTION_POLICY, now, batchSize));
    }
}
