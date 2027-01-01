package com.commerceos.platformops.internal.billing;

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
 * Parameterized JDBC repository for the global {@code public.platform_webhook_events} durable
 * inbox, deduplication, conflict anomaly tracking, fenced multi-worker leases, and the narrow
 * {@code rls_lookup_owner} lookup {@code public.resolve_subscription_by_external_id}.
 */
@Repository
public class PlatformWebhookEventJdbcRepository {

    private static final String COLUMNS = """
            id, provider, environment, provider_event_id, event_type,
            external_subscription_id, provider_payment_id, payload_hash,
            encrypted_payload, encryption_key_id, status, conflict_detected,
            conflict_count, attempts, max_attempts, next_retry_at,
            lease_owner, lease_generation, lease_until,
            resolved_tenant_id, resolved_subscription_id,
            received_at, processed_at, last_error, version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;

    public PlatformWebhookEventJdbcRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public record PlatformWebhookEventRecord(
            UUID id,
            String provider,
            String environment,
            String providerEventId,
            String eventType,
            String externalSubscriptionId,
            String providerPaymentId,
            String payloadHash,
            String encryptedPayload,
            String encryptionKeyId,
            String status,
            boolean conflictDetected,
            int conflictCount,
            int attempts,
            int maxAttempts,
            Instant nextRetryAt,
            String leaseOwner,
            long leaseGeneration,
            Instant leaseUntil,
            UUID resolvedTenantId,
            UUID resolvedSubscriptionId,
            Instant receivedAt,
            Instant processedAt,
            String lastError,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    public record SubscriptionRoutingLookup(
            UUID tenantId, String tenantStatus, UUID subscriptionId, String state, long version) {}

    public record InsertOutcome(boolean inserted, PlatformWebhookEventRecord event) {}

    public record BacklogStats(long pendingOrProcessingCount, long reconciliationRequiredCount, long failedCount) {}

    public Instant dbClockNow() {
        return jdbcClient
                .sql("SELECT clock_timestamp()")
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }

    public Optional<SubscriptionRoutingLookup> resolveSubscriptionByExternalId(
            String provider, String externalSubscriptionId) {
        if (provider == null || externalSubscriptionId == null || externalSubscriptionId.isBlank()) {
            return Optional.empty();
        }
        return jdbcClient
                .sql("SELECT tenant_id, tenant_status, subscription_id, state, version"
                        + " FROM public.resolve_subscription_by_external_id(:provider, :extId)")
                .param("provider", provider)
                .param("extId", externalSubscriptionId.trim())
                .query((rs, rowNum) -> new SubscriptionRoutingLookup(
                        rs.getObject("tenant_id", UUID.class),
                        rs.getString("tenant_status"),
                        rs.getObject("subscription_id", UUID.class),
                        rs.getString("state"),
                        rs.getLong("version")))
                .optional();
    }

    public InsertOutcome insertIfAbsent(PlatformWebhookEventRecord ev) {
        Objects.requireNonNull(ev, "event must not be null");
        Optional<PlatformWebhookEventRecord> inserted = jdbcClient
                .sql("""
                        INSERT INTO public.platform_webhook_events (
                            id, provider, environment, provider_event_id, event_type,
                            external_subscription_id, provider_payment_id, payload_hash,
                            encrypted_payload, encryption_key_id, status, conflict_detected,
                            conflict_count, attempts, max_attempts, next_retry_at,
                            lease_owner, lease_generation, lease_until,
                            resolved_tenant_id, resolved_subscription_id,
                            received_at, processed_at, last_error, version, created_at, updated_at
                        ) VALUES (
                            :id, :provider, :env, :eventId, :eventType,
                            :extSubId, :payId, :payloadHash,
                            :encPayload, :keyId, :status, false,
                            0, 0, :maxAttempts, :nextRetryAt,
                            NULL, 0, NULL,
                            NULL, NULL,
                            :now, NULL, NULL, 1, :now, :now
                        )
                        ON CONFLICT (provider, environment, provider_event_id) DO NOTHING
                        RETURNING
                        """ + COLUMNS)
                .param("id", ev.id())
                .param("provider", ev.provider())
                .param("env", ev.environment())
                .param("eventId", ev.providerEventId())
                .param("eventType", ev.eventType())
                .param("extSubId", ev.externalSubscriptionId())
                .param("payId", ev.providerPaymentId())
                .param("payloadHash", ev.payloadHash())
                .param("encPayload", ev.encryptedPayload())
                .param("keyId", ev.encryptionKeyId())
                .param("status", ev.status())
                .param("maxAttempts", ev.maxAttempts())
                .param("nextRetryAt", toUtc(ev.nextRetryAt()))
                .param("now", toUtc(ev.receivedAt()))
                .query(PlatformWebhookEventJdbcRepository::mapRow)
                .optional();
        if (inserted.isPresent()) {
            return new InsertOutcome(true, inserted.get());
        }
        PlatformWebhookEventRecord existing = findByDedupKey(ev.provider(), ev.environment(), ev.providerEventId())
                .orElseThrow(() -> new IllegalStateException("Concurrent platform webhook dedup row missing"));
        return new InsertOutcome(false, existing);
    }

    public Optional<PlatformWebhookEventRecord> findByDedupKey(
            String provider, String environment, String providerEventId) {
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.platform_webhook_events"
                        + " WHERE provider = :provider AND environment = :env AND provider_event_id = :eventId")
                .param("provider", provider)
                .param("env", environment)
                .param("eventId", providerEventId)
                .query(PlatformWebhookEventJdbcRepository::mapRow)
                .optional();
    }

    public Optional<PlatformWebhookEventRecord> findById(UUID id) {
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.platform_webhook_events WHERE id = :id")
                .param("id", id)
                .query(PlatformWebhookEventJdbcRepository::mapRow)
                .optional();
    }

    public int recordConflictAnomaly(UUID id, String summary, Instant now) {
        return jdbcClient
                .sql("""
                        UPDATE public.platform_webhook_events
                        SET conflict_detected = true,
                            conflict_count = conflict_count + 1,
                            last_error = COALESCE(last_error, :summary),
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :id
                        """)
                .param("id", id)
                .param("summary", trimTo(summary, 255))
                .param("now", toUtc(now))
                .update();
    }

    public List<PlatformWebhookEventRecord> claimDueEvents(
            String leaseOwner, Instant leaseUntil, Instant dbNow, int limit) {
        return jdbcClient
                .sql("""
                        WITH candidates AS (
                            SELECT id
                            FROM public.platform_webhook_events
                            WHERE (status = 'RECEIVED' AND (next_retry_at IS NULL OR next_retry_at <= :now))
                               OR (status = 'PROCESSING' AND lease_until <= :now)
                            ORDER BY COALESCE(next_retry_at, received_at) ASC, id ASC
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE public.platform_webhook_events w
                        SET status = 'PROCESSING',
                            lease_owner = :leaseOwner,
                            lease_generation = w.lease_generation + 1,
                            lease_until = :leaseUntil,
                            version = w.version + 1,
                            updated_at = :now
                        FROM candidates c
                        WHERE w.id = c.id
                        RETURNING w.id, w.provider, w.environment, w.provider_event_id, w.event_type,
                                  w.external_subscription_id, w.provider_payment_id, w.payload_hash,
                                  w.encrypted_payload, w.encryption_key_id, w.status, w.conflict_detected,
                                  w.conflict_count, w.attempts, w.max_attempts, w.next_retry_at,
                                  w.lease_owner, w.lease_generation, w.lease_until,
                                  w.resolved_tenant_id, w.resolved_subscription_id,
                                  w.received_at, w.processed_at, w.last_error, w.version, w.created_at, w.updated_at
                        """)
                .param("leaseOwner", leaseOwner)
                .param("leaseUntil", toUtc(leaseUntil))
                .param("now", toUtc(dbNow))
                .param("limit", Math.max(1, limit))
                .query(PlatformWebhookEventJdbcRepository::mapRow)
                .list();
    }

    public int markCompletedWithLease(
            UUID id,
            String expectedLeaseOwner,
            long expectedLeaseGen,
            String targetStatus,
            UUID resolvedTenantId,
            UUID resolvedSubscriptionId,
            String lastError,
            Instant now) {
        return jdbcClient
                .sql("""
                        UPDATE public.platform_webhook_events
                        SET status = :status,
                            attempts = attempts + 1,
                            resolved_tenant_id = COALESCE(:tenantId, resolved_tenant_id),
                            resolved_subscription_id = COALESCE(:subId, resolved_subscription_id),
                            processed_at = :now,
                            next_retry_at = NULL,
                            last_error = :lastError,
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :id
                          AND status = 'PROCESSING'
                          AND lease_owner = :leaseOwner
                          AND lease_generation = :leaseGen
                        """)
                .param("status", targetStatus)
                .param("tenantId", resolvedTenantId)
                .param("subId", resolvedSubscriptionId)
                .param("lastError", trimTo(lastError, 255))
                .param("now", toUtc(now))
                .param("id", id)
                .param("leaseOwner", expectedLeaseOwner)
                .param("leaseGen", expectedLeaseGen)
                .update();
    }

    public int scheduleRetryOrTerminalFailureWithLease(
            UUID id,
            String expectedLeaseOwner,
            long expectedLeaseGen,
            boolean terminalFailure,
            Instant nextRetryAt,
            String lastError,
            Instant now) {
        String targetStatus = terminalFailure ? "FAILED" : "RECEIVED";
        return jdbcClient
                .sql("""
                        UPDATE public.platform_webhook_events
                        SET status = :status,
                            attempts = attempts + 1,
                            next_retry_at = :nextRetryAt,
                            last_error = :lastError,
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE id = :id
                          AND status = 'PROCESSING'
                          AND lease_owner = :leaseOwner
                          AND lease_generation = :leaseGen
                        """)
                .param("status", targetStatus)
                .param("nextRetryAt", toUtc(nextRetryAt))
                .param("lastError", trimTo(lastError, 255))
                .param("now", toUtc(now))
                .param("id", id)
                .param("leaseOwner", expectedLeaseOwner)
                .param("leaseGen", expectedLeaseGen)
                .update();
    }

    public BacklogStats backlogStats() {
        return jdbcClient
                .sql("""
                        SELECT
                            COUNT(*) FILTER (WHERE status IN ('RECEIVED', 'PROCESSING')) AS pending_count,
                            COUNT(*) FILTER (WHERE status = 'RECONCILIATION_REQUIRED') AS recon_count,
                            COUNT(*) FILTER (WHERE status = 'FAILED') AS failed_count
                        FROM public.platform_webhook_events
                        """)
                .query((rs, rowNum) -> new BacklogStats(
                        rs.getLong("pending_count"), rs.getLong("recon_count"), rs.getLong("failed_count")))
                .single();
    }

    private static PlatformWebhookEventRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new PlatformWebhookEventRecord(
                rs.getObject("id", UUID.class),
                rs.getString("provider"),
                rs.getString("environment"),
                rs.getString("provider_event_id"),
                rs.getString("event_type"),
                rs.getString("external_subscription_id"),
                rs.getString("provider_payment_id"),
                rs.getString("payload_hash"),
                rs.getString("encrypted_payload"),
                rs.getString("encryption_key_id"),
                rs.getString("status"),
                rs.getBoolean("conflict_detected"),
                rs.getInt("conflict_count"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                toInstant(rs.getObject("next_retry_at", OffsetDateTime.class)),
                rs.getString("lease_owner"),
                rs.getLong("lease_generation"),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                rs.getObject("resolved_tenant_id", UUID.class),
                rs.getObject("resolved_subscription_id", UUID.class),
                toInstant(rs.getObject("received_at", OffsetDateTime.class)),
                toInstant(rs.getObject("processed_at", OffsetDateTime.class)),
                rs.getString("last_error"),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toUtc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private static String trimTo(String raw, int max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
