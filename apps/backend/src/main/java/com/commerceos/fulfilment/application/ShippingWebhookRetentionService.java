package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.internal.persistence.ShippingWebhookEventJdbcRepository;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Redacts raw encrypted shipping webhook payloads older than the configured retention age (30 days
 * default) while preserving deduplication keys, {@code payload_hash}, and non-terminal shipment/RTO
 * confirmation evidence.
 */
@Service
public class ShippingWebhookRetentionService {

    public static final String REDACTION_POLICY = "SHIPPING_WEBHOOK_30D_V1";

    private final ShippingWebhookEventJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ShippingWebhookRetentionService(
            ShippingWebhookEventJdbcRepository repository, TenantTransactionExecutor tenantTxExecutor) {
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
