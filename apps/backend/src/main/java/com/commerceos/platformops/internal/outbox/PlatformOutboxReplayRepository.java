package com.commerceos.platformops.internal.outbox;

import com.commerceos.platformops.application.PlatformOutboxReplayDtos.OutboxReplayHistoryEntry;
import com.commerceos.platformops.application.PlatformOutboxReplayDtos.PlatformOutboxSummary;
import com.commerceos.platformops.internal.notification.NotificationLogJdbcRepository;
import com.commerceos.platformops.internal.notification.NotificationLogRecord;
import com.commerceos.platformops.internal.outbox.OutboxReplayEligibilityPolicy.LockedOutboxEvent;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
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
 * Persistence gateway for platform outbox target discovery ({@code rls_lookup_owner}),
 * tenant-locked outbox/notification scheduling under {@code FORCE RLS}, and append-only replay history.
 */
@Repository
public class PlatformOutboxReplayRepository {

    private final JdbcClient jdbcClient;
    private final NotificationLogJdbcRepository notificationLogRepository;

    public PlatformOutboxReplayRepository(
            JdbcClient jdbcClient, NotificationLogJdbcRepository notificationLogRepository) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.notificationLogRepository =
                Objects.requireNonNull(notificationLogRepository, "notificationLogRepository must not be null");
    }

    public Optional<PlatformOutboxSummary> resolveOutboxTarget(UUID outboxId) {
        return jdbcClient
                .sql("SELECT * FROM public.resolve_outbox_event_target(:id)")
                .param("id", outboxId)
                .query(PlatformOutboxReplayRepository::mapSummary)
                .optional();
    }

    public List<PlatformOutboxSummary> listPlatformOutboxOperations(String state, UUID tenantId, int limit) {
        return jdbcClient
                .sql("SELECT * FROM public.list_platform_outbox_operations(:state, :tenantId, :limit)")
                .param("state", state)
                .param("tenantId", tenantId)
                .param("limit", limit)
                .query(PlatformOutboxReplayRepository::mapSummary)
                .list();
    }

    public Optional<LockedOutboxEvent> lockOutboxEventForUpdate(UUID tenantId, UUID outboxId) {
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, event_id, aggregate_type, aggregate_id, type AS event_type,
                               schema_version, safe_payload::text AS safe_payload_json, state, attempts,
                               max_attempts, last_error_code, last_error_summary, dead_lettered_at,
                               created_at, replay_count, last_replayed_at,
                               pii_redacted_at, pii_redaction_policy, replay_blocked_reason
                        FROM public.outbox_events
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", outboxId)
                .query(PlatformOutboxReplayRepository::mapLocked)
                .optional();
    }

    public Optional<LockedOutboxEvent> findOutboxEventReadOnly(UUID tenantId, UUID outboxId) {
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, event_id, aggregate_type, aggregate_id, type AS event_type,
                               schema_version, safe_payload::text AS safe_payload_json, state, attempts,
                               max_attempts, last_error_code, last_error_summary, dead_lettered_at,
                               created_at, replay_count, last_replayed_at,
                               pii_redacted_at, pii_redaction_policy, replay_blocked_reason
                        FROM public.outbox_events
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", outboxId)
                .query(PlatformOutboxReplayRepository::mapLocked)
                .optional();
    }

    public Optional<NotificationLogRecord> lockLinkedNotificationForUpdate(UUID tenantId, UUID outboxId, UUID eventId) {
        return jdbcClient
                .sql("""
                        SELECT id FROM public.notification_logs
                        WHERE tenant_id = :tenantId
                          AND (source_outbox_id = :outboxId OR event_id = :eventId)
                        ORDER BY created_at ASC, id ASC
                        LIMIT 1
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("outboxId", outboxId)
                .param("eventId", eventId)
                .query(UUID.class)
                .optional()
                .flatMap(id -> notificationLogRepository.findById(tenantId, id));
    }

    public Optional<NotificationLogRecord> findLinkedNotificationReadOnly(UUID tenantId, UUID outboxId, UUID eventId) {
        return jdbcClient
                .sql("""
                        SELECT id FROM public.notification_logs
                        WHERE tenant_id = :tenantId
                          AND (source_outbox_id = :outboxId OR event_id = :eventId)
                        ORDER BY created_at ASC, id ASC
                        LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .param("outboxId", outboxId)
                .param("eventId", eventId)
                .query(UUID.class)
                .optional()
                .flatMap(id -> notificationLogRepository.findById(tenantId, id));
    }

    public int scheduleOutboxReplay(
            UUID tenantId,
            UUID outboxId,
            int newMaxAttempts,
            String targetConsumer,
            String actorId,
            String reason,
            Instant now) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        UPDATE public.outbox_events
                        SET state = 'PENDING',
                            available_at = :now,
                            claim_token = NULL,
                            claimed_by = NULL,
                            lease_until = NULL,
                            max_attempts = :newMaxAttempts,
                            replay_count = replay_count + 1,
                            last_replayed_at = :now,
                            last_replayed_by = :actorId,
                            replay_target_consumer = :targetConsumer,
                            last_replay_reason = :reason
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state = 'DEAD_LETTER'
                        """)
                .param("tenantId", tenantId)
                .param("id", outboxId)
                .param("newMaxAttempts", newMaxAttempts)
                .param("targetConsumer", targetConsumer)
                .param("actorId", SafeMetadataSanitizer.sanitizeSummary(actorId, 128))
                .param("reason", SafeMetadataSanitizer.sanitizeSummary(reason, 500))
                .param("now", nowUtc)
                .update();
    }

    public int scheduleNotificationReplay(UUID tenantId, UUID notificationId, int newMaxAttempts, Instant now) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET status = 'PENDING',
                            next_attempt_at = :now,
                            claim_token = NULL,
                            claimed_by = NULL,
                            lease_until = NULL,
                            max_attempts = :newMaxAttempts,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'DEAD_LETTER'
                          AND outcome_certainty IN ('NONE', 'KNOWN_NOT_ACCEPTED')
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("newMaxAttempts", newMaxAttempts)
                .param("now", nowUtc)
                .update();
    }

    public UUID insertReplayHistory(
            UUID tenantId,
            UUID outboxEventId,
            UUID notificationLogId,
            String targetConsumer,
            String actorId,
            String reason,
            String ticketRef,
            LockedOutboxEvent prior,
            String correlationId,
            Instant now) {
        UUID historyId = UUID.randomUUID();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        jdbcClient
                .sql("""
                        INSERT INTO public.outbox_replay_history (
                            id, tenant_id, outbox_event_id, notification_log_id, target_consumer,
                            actor_id, reason, ticket_ref, prior_state, prior_attempts,
                            prior_error_code, prior_error_summary, scheduled_state, correlation_id, created_at
                        ) VALUES (
                            :id, :tenantId, :outboxEventId, :notificationLogId, :targetConsumer,
                            :actorId, :reason, :ticketRef, :priorState, :priorAttempts,
                            :priorErrorCode, :priorErrorSummary, 'PENDING', :correlationId, :now
                        )
                        """)
                .param("id", historyId)
                .param("tenantId", tenantId)
                .param("outboxEventId", outboxEventId)
                .param("notificationLogId", notificationLogId)
                .param("targetConsumer", targetConsumer)
                .param("actorId", SafeMetadataSanitizer.sanitizeSummary(actorId, 128))
                .param("reason", SafeMetadataSanitizer.sanitizeSummary(reason, 500))
                .param("ticketRef", ticketRef == null ? null : SafeMetadataSanitizer.sanitizeSummary(ticketRef, 64))
                .param("priorState", prior.state())
                .param("priorAttempts", prior.attempts())
                .param("priorErrorCode", prior.lastErrorCode())
                .param(
                        "priorErrorSummary",
                        prior.lastErrorSummary() == null
                                ? null
                                : SafeMetadataSanitizer.sanitizeSummary(prior.lastErrorSummary(), 500))
                .param(
                        "correlationId",
                        correlationId == null ? null : SafeMetadataSanitizer.sanitizeSummary(correlationId, 128))
                .param("now", nowUtc)
                .update();
        return historyId;
    }

    public List<OutboxReplayHistoryEntry> findReplayHistory(UUID tenantId, UUID outboxId) {
        return jdbcClient
                .sql("""
                        SELECT id, target_consumer, actor_id, reason, ticket_ref,
                               prior_state, prior_attempts, prior_error_code, scheduled_state, created_at
                        FROM public.outbox_replay_history
                        WHERE tenant_id = :tenantId AND outbox_event_id = :outboxId
                        ORDER BY created_at DESC, id DESC
                        """)
                .param("tenantId", tenantId)
                .param("outboxId", outboxId)
                .query((rs, rowNum) -> new OutboxReplayHistoryEntry(
                        rs.getObject("id", UUID.class),
                        rs.getString("target_consumer"),
                        rs.getString("actor_id"),
                        rs.getString("reason"),
                        rs.getString("ticket_ref"),
                        rs.getString("prior_state"),
                        rs.getInt("prior_attempts"),
                        rs.getString("prior_error_code"),
                        rs.getString("scheduled_state"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private static PlatformOutboxSummary mapSummary(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new PlatformOutboxSummary(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getString("aggregate_type"),
                rs.getString("aggregate_id"),
                rs.getString("event_type"),
                rs.getInt("schema_version"),
                rs.getString("state"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                rs.getString("last_error_code"),
                toInstant(rs.getObject("dead_lettered_at", OffsetDateTime.class)),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getInt("replay_count"),
                toInstant(rs.getObject("last_replayed_at", OffsetDateTime.class)));
    }

    private static LockedOutboxEvent mapLocked(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new LockedOutboxEvent(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getString("aggregate_type"),
                rs.getString("aggregate_id"),
                rs.getString("event_type"),
                rs.getInt("schema_version"),
                rs.getString("safe_payload_json"),
                rs.getString("state"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                rs.getString("last_error_code"),
                rs.getString("last_error_summary"),
                toInstant(rs.getObject("dead_lettered_at", OffsetDateTime.class)),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getInt("replay_count"),
                toInstant(rs.getObject("last_replayed_at", OffsetDateTime.class)),
                toInstant(rs.getObject("pii_redacted_at", OffsetDateTime.class)),
                rs.getString("pii_redaction_policy"),
                rs.getString("replay_blocked_reason"));
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
