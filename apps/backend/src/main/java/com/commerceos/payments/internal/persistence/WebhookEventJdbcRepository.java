package com.commerceos.payments.internal.persistence;

import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.WebhookEvent;
import com.commerceos.payments.domain.WebhookEventStatus;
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

/**
 * Parameterized JDBC repository for tenant-scoped {@code public.webhook_events} durable inbox,
 * idempotent deduplication, anomaly tracking, and multi-worker lease claims.
 */
@Repository
public class WebhookEventJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, connection_id, connection_ref, provider, mode, external_account_id,
            provider_event_id, event_type, provider_order_id, provider_payment_id, payload_hash,
            encrypted_payload, encryption_key_id, signature_verified_version, status,
            conflict_detected, conflict_count, attempts, max_attempts, next_retry_at,
            lease_owner, lease_generation, lease_until, received_at, processed_at,
            last_error, version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public WebhookEventJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record InsertOutcome(boolean inserted, WebhookEvent event) {}

    public record BacklogStats(long receivedOrProcessingCount, long oldestPendingAgeSeconds) {}

    public InsertOutcome insertIfAbsent(WebhookEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(event.tenantId());
        Optional<WebhookEvent> inserted = jdbcClient
                .sql("""
                        INSERT INTO public.webhook_events (
                            id, tenant_id, connection_id, connection_ref, provider, mode,
                            external_account_id, provider_event_id, event_type,
                            provider_order_id, provider_payment_id, payload_hash,
                            encrypted_payload, encryption_key_id, signature_verified_version,
                            status, conflict_detected, conflict_count, attempts, max_attempts,
                            next_retry_at, lease_owner, lease_generation, lease_until,
                            received_at, processed_at, last_error, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :connectionId, :connectionRef, :provider, :mode,
                            :externalAccountId, :providerEventId, :eventType,
                            :providerOrderId, :providerPaymentId, :payloadHash,
                            :encryptedPayload, :encryptionKeyId, :sigVer,
                            :status, :conflictDetected, :conflictCount, :attempts, :maxAttempts,
                            :nextRetryAt, :leaseOwner, :leaseGen, :leaseUntil,
                            :receivedAt, :processedAt, :lastError, :version, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, provider, connection_id, provider_event_id) DO NOTHING
                        RETURNING
                        """ + COLUMNS)
                .param("id", event.id())
                .param("tenantId", event.tenantId())
                .param("connectionId", event.connectionId())
                .param("connectionRef", event.connectionRef())
                .param("provider", event.provider().name())
                .param("mode", event.mode().name())
                .param("externalAccountId", event.externalAccountId())
                .param("providerEventId", event.providerEventId())
                .param("eventType", event.eventType())
                .param("providerOrderId", event.providerOrderId())
                .param("providerPaymentId", event.providerPaymentId())
                .param("payloadHash", event.payloadHash())
                .param("encryptedPayload", event.encryptedPayload())
                .param("encryptionKeyId", event.encryptionKeyId())
                .param("sigVer", event.signatureVerifiedVersion())
                .param("status", event.status().name())
                .param("conflictDetected", event.conflictDetected())
                .param("conflictCount", event.conflictCount())
                .param("attempts", event.attempts())
                .param("maxAttempts", event.maxAttempts())
                .param("nextRetryAt", toUtcOffset(event.nextRetryAt()))
                .param("leaseOwner", event.leaseOwner())
                .param("leaseGen", event.leaseGeneration())
                .param("leaseUntil", toUtcOffset(event.leaseUntil()))
                .param("receivedAt", toUtcOffset(event.receivedAt()))
                .param("processedAt", toUtcOffset(event.processedAt()))
                .param("lastError", event.lastError())
                .param("version", event.version())
                .param("createdAt", toUtcOffset(event.createdAt()))
                .param("updatedAt", toUtcOffset(event.updatedAt()))
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
        if (inserted.isPresent()) {
            return new InsertOutcome(true, inserted.get());
        }
        WebhookEvent existing = findByDedupKey(
                        event.tenantId(), event.provider(), event.connectionId(), event.providerEventId())
                .orElseThrow(() -> new IllegalStateException("Concurrent webhook dedup row missing"));
        return new InsertOutcome(false, existing);
    }

    public Optional<WebhookEvent> findById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.webhook_events WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", id)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<WebhookEvent> findByDedupKey(
            UUID tenantId, PaymentProvider provider, UUID connectionId, String providerEventId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.webhook_events
                        WHERE tenant_id = :tenantId
                          AND provider = :provider
                          AND connection_id = :connectionId
                          AND provider_event_id = :providerEventId
                        """)
                .param("tenantId", tenantId)
                .param("provider", provider.name())
                .param("connectionId", connectionId)
                .param("providerEventId", providerEventId)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public int recordConflictAnomaly(UUID tenantId, UUID id, String conflictSummary, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.webhook_events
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
                .param("now", toUtcOffset(now))
                .update();
    }

    public List<WebhookEvent> claimDueEvents(
            UUID tenantId, String leaseOwner, Instant leaseUntil, Instant dbNow, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        WITH candidates AS (
                            SELECT id
                            FROM public.webhook_events
                            WHERE tenant_id = :tenantId
                              AND (
                                  (status = 'RECEIVED' AND (next_retry_at IS NULL OR next_retry_at <= :now))
                                  OR (status = 'PROCESSING' AND lease_until <= :now)
                              )
                            ORDER BY COALESCE(next_retry_at, received_at) ASC, id ASC
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE public.webhook_events w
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
                                  w.external_account_id, w.provider_event_id, w.event_type,
                                  w.provider_order_id, w.provider_payment_id, w.payload_hash,
                                  w.encrypted_payload, w.encryption_key_id, w.signature_verified_version,
                                  w.status, w.conflict_detected, w.conflict_count, w.attempts, w.max_attempts,
                                  w.next_retry_at, w.lease_owner, w.lease_generation, w.lease_until,
                                  w.received_at, w.processed_at, w.last_error, w.version, w.created_at, w.updated_at
                        """)
                .param("tenantId", tenantId)
                .param("leaseOwner", leaseOwner)
                .param("leaseUntil", toUtcOffset(leaseUntil))
                .param("now", toUtcOffset(dbNow))
                .param("limit", limit)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public int markCompletedWithLease(
            UUID tenantId,
            UUID id,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            WebhookEventStatus targetStatus,
            String errorSummary,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.webhook_events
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
                .param("now", toUtcOffset(now))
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
        WebhookEventStatus targetStatus = terminalFailure ? WebhookEventStatus.FAILED : WebhookEventStatus.RECEIVED;
        return jdbcClient
                .sql("""
                        UPDATE public.webhook_events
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
                .param("nextRetryAt", toUtcOffset(nextRetryAt))
                .param("lastError", errorSummary)
                .param("now", toUtcOffset(now))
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
                            FROM public.webhook_events w
                            WHERE w.tenant_id = :tenantId
                              AND w.payload_redacted_at IS NULL
                              AND w.encrypted_payload IS NOT NULL
                              AND w.conflict_detected = false
                              AND w.status IN ('PROCESSED', 'IGNORED')
                              AND w.received_at < :cutoff
                              AND COALESCE(w.processed_at, w.received_at) < :cutoff
                              AND NOT EXISTS (
                                  SELECT 1 FROM public.payment_attempts pa
                                  WHERE pa.tenant_id = w.tenant_id
                                    AND (
                                        (w.provider_order_id IS NOT NULL AND pa.provider_order_id = w.provider_order_id)
                                        OR (w.provider_payment_id IS NOT NULL
                                            AND pa.provider_payment_id = w.provider_payment_id)
                                    )
                                    AND (
                                        pa.state IN ('CREATED', 'INITIATING', 'PENDING', 'AUTHORIZED')
                                        OR pa.outcome_uncertainty <> 'NONE'
                                    )
                              )
                              AND NOT EXISTS (
                                  SELECT 1 FROM public.payment_transactions pt
                                  WHERE pt.tenant_id = w.tenant_id
                                    AND (
                                        (pt.connection_id = w.connection_id
                                            AND pt.provider_event_id = w.provider_event_id)
                                        OR (w.provider_payment_id IS NOT NULL
                                            AND pt.provider_payment_id = w.provider_payment_id)
                                    )
                                    AND pt.commercial_status IN (
                                        'PENDING_PROCESSING', 'REFUND_REQUIRED', 'DUPLICATE_EXCESS_CAPTURE'
                                    )
                                    AND pt.resolved_at IS NULL
                              )
                              AND NOT EXISTS (
                                  SELECT 1 FROM public.refunds rf
                                  WHERE rf.tenant_id = w.tenant_id
                                    AND w.provider_payment_id IS NOT NULL
                                    AND rf.provider_payment_id = w.provider_payment_id
                                    AND (
                                        rf.status IN ('REQUESTED', 'SUBMITTED')
                                        OR rf.execution_stage IN (
                                            'PENDING_CLAIM', 'IN_PROGRESS', 'PROVIDER_PENDING',
                                            'RECONCILIATION_REQUIRED', 'MANUAL_REVIEW_REQUIRED'
                                        )
                                        OR rf.outcome_uncertainty <> 'NONE'
                                    )
                              )
                            ORDER BY w.received_at ASC, w.id ASC
                            LIMIT :batchSize
                            FOR UPDATE OF w SKIP LOCKED
                        )
                        UPDATE public.webhook_events target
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
                .param("cutoff", toUtcOffset(cutoff))
                .param("policy", policy)
                .param("now", toUtcOffset(now))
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
                        FROM public.webhook_events
                        WHERE tenant_id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .query((rs, rowNum) ->
                        new BacklogStats(rs.getLong("pending_count"), Math.max(0L, rs.getLong("oldest_age_seconds"))))
                .single();
    }

    private static WebhookEvent mapRow(ResultSet rs) throws SQLException {
        return new WebhookEvent(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("connection_id", UUID.class),
                rs.getString("connection_ref"),
                PaymentProvider.valueOf(rs.getString("provider")),
                PaymentMode.valueOf(rs.getString("mode")),
                rs.getString("external_account_id"),
                rs.getString("provider_event_id"),
                rs.getString("event_type"),
                rs.getString("provider_order_id"),
                rs.getString("provider_payment_id"),
                rs.getString("payload_hash"),
                rs.getString("encrypted_payload"),
                rs.getString("encryption_key_id"),
                rs.getLong("signature_verified_version"),
                WebhookEventStatus.valueOf(rs.getString("status")),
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

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
