package com.commerceos.fulfilment.internal.persistence;

import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.domain.ShippingWebhookEvent;
import com.commerceos.fulfilment.domain.ShippingWebhookEventStatus;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Parameterized JDBC repository for tenant-scoped {@code public.shipping_webhook_events}. */
@Repository
public class ShippingWebhookEventJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, connection_id, connection_ref, provider, mode, dedup_key, event_type,
            provider_order_id, provider_shipment_id, awb_code, provider_status_code, payload_hash,
            encrypted_payload, encryption_key_id, signature_verified_version, status,
            conflict_detected, conflict_count, attempts, max_attempts, next_retry_at,
            lease_owner, lease_generation, lease_until, received_at, processed_at,
            last_error, version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ShippingWebhookEventJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record InsertOutcome(boolean inserted, ShippingWebhookEvent event) {}

    public record BacklogStats(long receivedOrProcessingCount, long oldestPendingAgeSeconds) {}

    public InsertOutcome insertIfAbsent(ShippingWebhookEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(event.tenantId());
        Optional<ShippingWebhookEvent> inserted = jdbcClient
                .sql("""
                        INSERT INTO public.shipping_webhook_events (
                            id, tenant_id, connection_id, connection_ref, provider, mode, dedup_key,
                            event_type, provider_order_id, provider_shipment_id, awb_code,
                            provider_status_code, payload_hash, encrypted_payload, encryption_key_id,
                            signature_verified_version, status, conflict_detected, conflict_count,
                            attempts, max_attempts, next_retry_at, lease_owner, lease_generation,
                            lease_until, received_at, processed_at, last_error, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :connectionId, :connectionRef, :provider, :mode, :dedupKey,
                            :eventType, :providerOrderId, :providerShipmentId, :awbCode,
                            :providerStatusCode, :payloadHash, :encryptedPayload, :encryptionKeyId,
                            :sigVer, :status, :conflictDetected, :conflictCount,
                            :attempts, :maxAttempts, :nextRetryAt, :leaseOwner, :leaseGen,
                            :leaseUntil, :receivedAt, :processedAt, :lastError, :version, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, provider, connection_id, dedup_key) DO NOTHING
                        RETURNING
                        """ + COLUMNS)
                .param("id", event.id())
                .param("tenantId", event.tenantId())
                .param("connectionId", event.connectionId())
                .param("connectionRef", event.connectionRef())
                .param("provider", event.provider().name())
                .param("mode", event.mode().name())
                .param("dedupKey", event.dedupKey())
                .param("eventType", event.eventType())
                .param("providerOrderId", event.providerOrderId())
                .param("providerShipmentId", event.providerShipmentId())
                .param("awbCode", event.awbCode())
                .param("providerStatusCode", event.providerStatusCode())
                .param("payloadHash", event.payloadHash())
                .param("encryptedPayload", event.encryptedPayload())
                .param("encryptionKeyId", event.encryptionKeyId())
                .param("sigVer", event.signatureVerifiedVersion())
                .param("status", event.status().name())
                .param("conflictDetected", event.conflictDetected())
                .param("conflictCount", event.conflictCount())
                .param("attempts", event.attempts())
                .param("maxAttempts", event.maxAttempts())
                .param("nextRetryAt", utc(event.nextRetryAt()))
                .param("leaseOwner", event.leaseOwner())
                .param("leaseGen", event.leaseGeneration())
                .param("leaseUntil", utc(event.leaseUntil()))
                .param("receivedAt", utc(event.receivedAt()))
                .param("processedAt", utc(event.processedAt()))
                .param("lastError", event.lastError())
                .param("version", event.version())
                .param("createdAt", utc(event.createdAt()))
                .param("updatedAt", utc(event.updatedAt()))
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
        if (inserted.isPresent()) {
            return new InsertOutcome(true, inserted.get());
        }
        ShippingWebhookEvent existing = findByDedupKey(
                        event.tenantId(), event.provider(), event.connectionId(), event.dedupKey())
                .orElseThrow(() -> new IllegalStateException("Concurrent shipping webhook dedup row missing"));
        return new InsertOutcome(false, existing);
    }

    public Optional<ShippingWebhookEvent> findById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.shipping_webhook_events WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", id)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<ShippingWebhookEvent> findByDedupKey(
            UUID tenantId, ShippingProvider provider, UUID connectionId, String dedupKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.shipping_webhook_events
                        WHERE tenant_id = :tenantId
                          AND provider = :provider
                          AND connection_id = :connectionId
                          AND dedup_key = :dedupKey
                        """)
                .param("tenantId", tenantId)
                .param("provider", provider.name())
                .param("connectionId", connectionId)
                .param("dedupKey", dedupKey)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public int recordConflictAnomaly(UUID tenantId, UUID id, String conflictSummary, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipping_webhook_events
                        SET conflict_detected = true,
                            conflict_count = conflict_count + 1,
                            last_error = COALESCE(last_error, :summary),
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .param("summary", conflictSummary)
                .param("now", utc(now))
                .update();
    }

    public List<ShippingWebhookEvent> claimDueEvents(
            UUID tenantId, String leaseOwner, Instant leaseUntil, Instant dbNow, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        WITH candidates AS (
                            SELECT id
                            FROM public.shipping_webhook_events
                            WHERE tenant_id = :tenantId
                              AND (
                                  (status = 'RECEIVED' AND (next_retry_at IS NULL OR next_retry_at <= :now))
                                  OR (status = 'PROCESSING' AND lease_until <= :now)
                              )
                            ORDER BY COALESCE(next_retry_at, received_at) ASC, id ASC
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE public.shipping_webhook_events w
                        SET status = 'PROCESSING',
                            lease_owner = :leaseOwner,
                            lease_generation = w.lease_generation + 1,
                            lease_until = :leaseUntil,
                            version = w.version + 1,
                            updated_at = :now
                        FROM candidates c
                        WHERE w.tenant_id = :tenantId
                          AND w.id = c.id
                        RETURNING w.id, w.tenant_id, w.connection_id, w.connection_ref, w.provider, w.mode,
                                  w.dedup_key, w.event_type, w.provider_order_id, w.provider_shipment_id,
                                  w.awb_code, w.provider_status_code, w.payload_hash, w.encrypted_payload,
                                  w.encryption_key_id, w.signature_verified_version, w.status,
                                  w.conflict_detected, w.conflict_count, w.attempts, w.max_attempts,
                                  w.next_retry_at, w.lease_owner, w.lease_generation, w.lease_until,
                                  w.received_at, w.processed_at, w.last_error, w.version, w.created_at, w.updated_at
                        """)
                .param("tenantId", tenantId)
                .param("leaseOwner", leaseOwner)
                .param("leaseUntil", utc(leaseUntil))
                .param("now", utc(dbNow))
                .param("limit", limit)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public int markCompletedWithLease(
            UUID tenantId,
            UUID id,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            ShippingWebhookEventStatus targetStatus,
            String errorSummary,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipping_webhook_events
                        SET status = :status,
                            attempts = attempts + 1,
                            processed_at = :now,
                            next_retry_at = NULL,
                            last_error = :lastError,
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND lease_owner = :leaseOwner
                          AND lease_generation = :leaseGen
                        """)
                .param("status", targetStatus.name())
                .param("lastError", errorSummary)
                .param("now", utc(now))
                .param("tenantId", tenantId)
                .param("id", id)
                .param("leaseOwner", expectedLeaseOwner)
                .param("leaseGen", expectedLeaseGeneration)
                .update();
    }

    public int scheduleRetryOrTerminalFailureWithLease(
            UUID tenantId,
            UUID id,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            boolean terminalFailure,
            Instant nextRetryAt,
            String errorSummary,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        ShippingWebhookEventStatus targetStatus =
                terminalFailure ? ShippingWebhookEventStatus.FAILED : ShippingWebhookEventStatus.RECEIVED;
        return jdbcClient
                .sql("""
                        UPDATE public.shipping_webhook_events
                        SET status = :status,
                            attempts = attempts + 1,
                            next_retry_at = :nextRetryAt,
                            last_error = :lastError,
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND lease_owner = :leaseOwner
                          AND lease_generation = :leaseGen
                        """)
                .param("status", targetStatus.name())
                .param("nextRetryAt", utc(nextRetryAt))
                .param("lastError", errorSummary)
                .param("now", utc(now))
                .param("tenantId", tenantId)
                .param("id", id)
                .param("leaseOwner", expectedLeaseOwner)
                .param("leaseGen", expectedLeaseGeneration)
                .update();
    }

    public int redactEligiblePayloads(UUID tenantId, Instant cutoff, String policy, Instant now, int batchSize) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        WITH candidates AS (
                            SELECT w.id
                            FROM public.shipping_webhook_events w
                            WHERE w.tenant_id = :tenantId
                              AND w.payload_redacted_at IS NULL
                              AND w.encrypted_payload IS NOT NULL
                              AND w.conflict_detected = false
                              AND w.status IN ('PROCESSED', 'IGNORED')
                              AND w.received_at < :cutoff
                              AND COALESCE(w.processed_at, w.received_at) < :cutoff
                              AND NOT EXISTS (
                                  SELECT 1 FROM public.shipments sh
                                  WHERE sh.tenant_id = w.tenant_id
                                    AND (
                                        (w.provider_shipment_id IS NOT NULL
                                            AND sh.provider_shipment_id = w.provider_shipment_id)
                                        OR (w.awb_code IS NOT NULL AND sh.tracking_number = w.awb_code)
                                        OR (w.provider_order_id IS NOT NULL
                                            AND sh.provider_order_id = w.provider_order_id)
                                    )
                                    AND (
                                        sh.state NOT IN ('DELIVERED', 'RETURNED_TO_ORIGIN')
                                        OR EXISTS (
                                            SELECT 1 FROM public.shipping_provider_operations spo
                                            WHERE spo.tenant_id = sh.tenant_id
                                              AND spo.shipment_id = sh.id
                                              AND spo.state IN ('INITIATING', 'TIMEOUT_AMBIGUOUS')
                                        )
                                    )
                              )
                            ORDER BY w.received_at ASC, w.id ASC
                            LIMIT :batchSize
                            FOR UPDATE OF w SKIP LOCKED
                        )
                        UPDATE public.shipping_webhook_events target
                        SET encrypted_payload = NULL,
                            payload_redacted_at = :now,
                            payload_redaction_policy = :policy,
                            version = target.version + 1,
                            updated_at = :now
                        FROM candidates c
                        WHERE target.tenant_id = :tenantId
                          AND target.id = c.id
                          AND target.payload_redacted_at IS NULL
                          AND target.encrypted_payload IS NOT NULL
                          AND target.conflict_detected = false
                          AND target.status IN ('PROCESSED', 'IGNORED')
                        """)
                .param("tenantId", tenantId)
                .param("cutoff", utc(cutoff))
                .param("policy", policy)
                .param("now", utc(now))
                .param("batchSize", batchSize)
                .update();
    }

    public BacklogStats backlogStats(UUID tenantId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                            COUNT(*) FILTER (WHERE status IN ('RECEIVED', 'PROCESSING')) AS pending_count,
                            COALESCE(
                                FLOOR(EXTRACT(EPOCH FROM (
                                    :now - MIN(received_at) FILTER (WHERE status IN ('RECEIVED', 'PROCESSING'))
                                ))),
                                0
                            )::bigint AS oldest_age_seconds
                        FROM public.shipping_webhook_events
                        WHERE tenant_id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .param("now", utc(now))
                .query((rs, rowNum) ->
                        new BacklogStats(rs.getLong("pending_count"), Math.max(0L, rs.getLong("oldest_age_seconds"))))
                .single();
    }

    private static ShippingWebhookEvent mapRow(ResultSet rs) throws SQLException {
        return new ShippingWebhookEvent(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("connection_id", UUID.class),
                rs.getString("connection_ref"),
                ShippingProvider.valueOf(rs.getString("provider")),
                ShippingMode.valueOf(rs.getString("mode")),
                rs.getString("dedup_key"),
                rs.getString("event_type"),
                rs.getString("provider_order_id"),
                rs.getString("provider_shipment_id"),
                rs.getString("awb_code"),
                rs.getObject("provider_status_code", Integer.class),
                rs.getString("payload_hash"),
                rs.getString("encrypted_payload"),
                rs.getString("encryption_key_id"),
                rs.getLong("signature_verified_version"),
                ShippingWebhookEventStatus.valueOf(rs.getString("status")),
                rs.getBoolean("conflict_detected"),
                rs.getInt("conflict_count"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                toInstant(rs.getObject("next_retry_at", OffsetDateTime.class)),
                rs.getString("lease_owner"),
                rs.getLong("lease_generation"),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                toInstant(rs.getObject("received_at", OffsetDateTime.class)),
                toInstant(rs.getObject("processed_at", OffsetDateTime.class)),
                rs.getString("last_error"),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
