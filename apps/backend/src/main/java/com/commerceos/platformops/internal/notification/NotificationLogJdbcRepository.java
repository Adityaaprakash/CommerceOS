package com.commerceos.platformops.internal.notification;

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
 * Tenant-scoped PostgreSQL repository for {@code public.notification_logs} enforcing
 * database-backed deduplication, fenced worker leases, and PII minimization.
 */
@Repository
public class NotificationLogJdbcRepository {

    private final JdbcClient jdbcClient;

    public NotificationLogJdbcRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public RegisterResult registerOrFindExisting(
            UUID tenantId,
            UUID eventId,
            UUID sourceOutboxId,
            String eventType,
            int schemaVersion,
            String templateKey,
            int templateVersion,
            String dedupKey,
            String recipientRef,
            String recipientHint,
            int maxAttempts,
            String sentFromAddress,
            String replyToDomain,
            String correlationId,
            Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(now, "now must not be null");

        UUID candidateId = UUID.randomUUID();
        String providerIdemKey = "cos-notif:" + tenantId + ":" + candidateId;
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        Optional<UUID> insertedId = jdbcClient
                .sql("""
                        INSERT INTO public.notification_logs (
                            id, tenant_id, event_id, source_outbox_id, event_type, schema_version,
                            channel, template_key, template_version, dedup_key, recipient_ref,
                            recipient_hint, status, attempt_count, max_attempts,
                            provider_idempotency_key, outcome_certainty, sent_from_address,
                            reply_to_domain, correlation_id, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :eventId, :sourceOutboxId, :eventType, :schemaVersion,
                            'EMAIL', :templateKey, :templateVersion, :dedupKey, :recipientRef,
                            :recipientHint, 'PENDING', 0, :maxAttempts,
                            :providerIdemKey, 'NONE', :sentFromAddress,
                            :replyToDomain, :correlationId, :now, :now
                        )
                        ON CONFLICT (tenant_id, dedup_key) DO NOTHING
                        RETURNING id
                        """)
                .param("id", candidateId)
                .param("tenantId", tenantId)
                .param("eventId", eventId)
                .param("sourceOutboxId", sourceOutboxId)
                .param("eventType", SafeMetadataSanitizer.sanitizeSummary(eventType, 128))
                .param("schemaVersion", schemaVersion)
                .param("templateKey", SafeMetadataSanitizer.sanitizeSummary(templateKey, 120))
                .param("templateVersion", templateVersion)
                .param("dedupKey", dedupKey)
                .param("recipientRef", recipientRef)
                .param("recipientHint", recipientHint)
                .param("maxAttempts", maxAttempts)
                .param("providerIdemKey", providerIdemKey)
                .param("sentFromAddress", sentFromAddress)
                .param("replyToDomain", replyToDomain)
                .param(
                        "correlationId",
                        correlationId == null ? null : SafeMetadataSanitizer.sanitizeSummary(correlationId, 128))
                .param("now", nowUtc)
                .query(UUID.class)
                .optional();

        if (insertedId.isPresent()) {
            return new RegisterResult(findById(tenantId, insertedId.get()).orElseThrow(), true);
        }
        NotificationLogRecord existing = findByDedupKey(tenantId, dedupKey)
                .or(() -> findByEventAndChannelAndRecipient(tenantId, eventId, "EMAIL", recipientRef))
                .orElseThrow(
                        () -> new IllegalStateException("Notification dedup conflict occurred without readable row"));
        return new RegisterResult(existing, false);
    }

    public Optional<NotificationLogRecord> findById(UUID tenantId, UUID id) {
        return jdbcClient
                .sql("""
                        SELECT * FROM public.notification_logs
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .query(NotificationLogJdbcRepository::mapRow)
                .optional();
    }

    public Optional<NotificationLogRecord> findByDedupKey(UUID tenantId, String dedupKey) {
        return jdbcClient
                .sql("""
                        SELECT * FROM public.notification_logs
                        WHERE tenant_id = :tenantId AND dedup_key = :dedupKey
                        """)
                .param("tenantId", tenantId)
                .param("dedupKey", dedupKey)
                .query(NotificationLogJdbcRepository::mapRow)
                .optional();
    }

    public Optional<NotificationLogRecord> findByEventAndChannelAndRecipient(
            UUID tenantId, UUID eventId, String channel, String recipientRef) {
        return jdbcClient
                .sql("""
                        SELECT * FROM public.notification_logs
                        WHERE tenant_id = :tenantId
                          AND event_id = :eventId
                          AND channel = :channel
                          AND recipient_ref = :recipientRef
                        """)
                .param("tenantId", tenantId)
                .param("eventId", eventId)
                .param("channel", channel)
                .param("recipientRef", recipientRef)
                .query(NotificationLogJdbcRepository::mapRow)
                .optional();
    }

    public List<NotificationLogRecord> findBySourceOutboxId(UUID tenantId, UUID sourceOutboxId) {
        return jdbcClient
                .sql("""
                        SELECT * FROM public.notification_logs
                        WHERE tenant_id = :tenantId AND source_outbox_id = :sourceOutboxId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("sourceOutboxId", sourceOutboxId)
                .query(NotificationLogJdbcRepository::mapRow)
                .list();
    }

    public Optional<NotificationLogRecord> tryAcquireClaim(
            UUID tenantId, UUID notificationId, String workerId, Instant now, Instant leaseUntil) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime leaseUntilUtc = OffsetDateTime.ofInstant(leaseUntil, ZoneOffset.UTC);
        String safeWorker = SafeMetadataSanitizer.sanitizeSummary(workerId, 128);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET status = 'PROCESSING',
                            attempt_count = attempt_count + 1,
                            claim_token = gen_random_uuid(),
                            claimed_by = :workerId,
                            lease_until = :leaseUntil,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND (
                              status IN ('PENDING', 'RETRY_PENDING')
                              OR (status = 'FAILED' AND (next_attempt_at IS NULL OR next_attempt_at <= :now))
                              OR (status = 'PROCESSING' AND lease_until <= :now)
                          )
                          AND (next_attempt_at IS NULL OR next_attempt_at <= :now OR status = 'PENDING')
                          AND attempt_count < max_attempts
                          AND outcome_certainty NOT IN ('AMBIGUOUS', 'CONFIRMED_ACCEPTED')
                        RETURNING *
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("workerId", safeWorker)
                .param("leaseUntil", leaseUntilUtc)
                .param("now", nowUtc)
                .query(NotificationLogJdbcRepository::mapRow)
                .optional();
    }

    public int markDispatchInFlight(UUID tenantId, UUID notificationId, UUID claimToken, Instant now) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET outcome_certainty = 'AMBIGUOUS',
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("claimToken", claimToken)
                .param("now", nowUtc)
                .update();
    }

    public Optional<NotificationLogRecord> reclaimAmbiguousForReconcile(
            UUID tenantId, UUID notificationId, String workerId, Instant now, Instant leaseUntil) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime leaseUntilUtc = OffsetDateTime.ofInstant(leaseUntil, ZoneOffset.UTC);
        String safeWorker = SafeMetadataSanitizer.sanitizeSummary(workerId, 128);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET status = 'PROCESSING',
                            claim_token = gen_random_uuid(),
                            claimed_by = :workerId,
                            lease_until = :leaseUntil,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND outcome_certainty = 'AMBIGUOUS'
                          AND (
                              status = 'AMBIGUOUS'
                              OR (status = 'PROCESSING' AND lease_until <= :now)
                          )
                        RETURNING *
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("workerId", safeWorker)
                .param("leaseUntil", leaseUntilUtc)
                .param("now", nowUtc)
                .query(NotificationLogJdbcRepository::mapRow)
                .optional();
    }

    public int markAccepted(
            UUID tenantId, UUID notificationId, UUID claimToken, String providerName, String providerRef, Instant now) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET status = 'ACCEPTED',
                            provider_name = :providerName,
                            provider_ref = :providerRef,
                            outcome_certainty = 'CONFIRMED_ACCEPTED',
                            accepted_at = :now,
                            claim_token = NULL,
                            claimed_by = NULL,
                            lease_until = NULL,
                            next_attempt_at = NULL,
                            last_error_code = NULL,
                            last_error_summary = NULL,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("claimToken", claimToken)
                .param("providerName", SafeMetadataSanitizer.sanitizeSummary(providerName, 64))
                .param("providerRef", SafeMetadataSanitizer.sanitizeSummary(providerRef, 160))
                .param("now", nowUtc)
                .update();
    }

    public int markDevNoop(
            UUID tenantId, UUID notificationId, UUID claimToken, String providerName, String providerRef, Instant now) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET status = 'DEV_NOOP',
                            provider_name = :providerName,
                            provider_ref = :providerRef,
                            outcome_certainty = 'NONE',
                            claim_token = NULL,
                            claimed_by = NULL,
                            lease_until = NULL,
                            next_attempt_at = NULL,
                            last_error_code = NULL,
                            last_error_summary = NULL,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("claimToken", claimToken)
                .param("providerName", SafeMetadataSanitizer.sanitizeSummary(providerName, 64))
                .param("providerRef", SafeMetadataSanitizer.sanitizeSummary(providerRef, 160))
                .param("now", nowUtc)
                .update();
    }

    public int markRetryPending(
            UUID tenantId,
            UUID notificationId,
            UUID claimToken,
            Instant nextAttemptAt,
            String errorCode,
            String errorSummary,
            Instant now) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime nextUtc = OffsetDateTime.ofInstant(nextAttemptAt, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET status = 'RETRY_PENDING',
                            outcome_certainty = 'KNOWN_NOT_ACCEPTED',
                            next_attempt_at = :nextAttemptAt,
                            claim_token = NULL,
                            claimed_by = NULL,
                            lease_until = NULL,
                            last_error_code = :errorCode,
                            last_error_summary = :errorSummary,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("claimToken", claimToken)
                .param("nextAttemptAt", nextUtc)
                .param("errorCode", SafeMetadataSanitizer.sanitizeSummary(errorCode, 64))
                .param("errorSummary", SafeMetadataSanitizer.sanitizeSummary(errorSummary, 500))
                .param("now", nowUtc)
                .update();
    }

    public int markAmbiguous(
            UUID tenantId, UUID notificationId, UUID claimToken, String errorCode, String errorSummary, Instant now) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET status = 'AMBIGUOUS',
                            outcome_certainty = 'AMBIGUOUS',
                            claim_token = NULL,
                            claimed_by = NULL,
                            lease_until = NULL,
                            next_attempt_at = NULL,
                            last_error_code = :errorCode,
                            last_error_summary = :errorSummary,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("claimToken", claimToken)
                .param("errorCode", SafeMetadataSanitizer.sanitizeSummary(errorCode, 64))
                .param("errorSummary", SafeMetadataSanitizer.sanitizeSummary(errorSummary, 500))
                .param("now", nowUtc)
                .update();
    }

    public int markDeadLetter(
            UUID tenantId,
            UUID notificationId,
            UUID claimToken,
            NotificationOutcomeCertainty certainty,
            String errorCode,
            String errorSummary,
            Instant now) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET status = 'DEAD_LETTER',
                            outcome_certainty = :certainty,
                            dead_lettered_at = :now,
                            claim_token = NULL,
                            claimed_by = NULL,
                            lease_until = NULL,
                            next_attempt_at = NULL,
                            last_error_code = :errorCode,
                            last_error_summary = :errorSummary,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("claimToken", claimToken)
                .param("certainty", certainty.name())
                .param("errorCode", SafeMetadataSanitizer.sanitizeSummary(errorCode, 64))
                .param("errorSummary", SafeMetadataSanitizer.sanitizeSummary(errorSummary, 500))
                .param("now", nowUtc)
                .update();
    }

    public int markSkipped(
            UUID tenantId, UUID notificationId, UUID claimToken, String reasonCode, String reason, Instant now) {
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return jdbcClient
                .sql("""
                        UPDATE public.notification_logs
                        SET status = 'SKIPPED',
                            claim_token = NULL,
                            claimed_by = NULL,
                            lease_until = NULL,
                            next_attempt_at = NULL,
                            last_error_code = :reasonCode,
                            last_error_summary = :reason,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("tenantId", tenantId)
                .param("id", notificationId)
                .param("claimToken", claimToken)
                .param("reasonCode", SafeMetadataSanitizer.sanitizeSummary(reasonCode, 64))
                .param("reason", SafeMetadataSanitizer.sanitizeSummary(reason, 500))
                .param("now", nowUtc)
                .update();
    }

    private static NotificationLogRecord mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new NotificationLogRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getObject("source_outbox_id", UUID.class),
                rs.getString("event_type"),
                rs.getInt("schema_version"),
                rs.getString("channel"),
                rs.getString("template_key"),
                rs.getInt("template_version"),
                rs.getString("dedup_key"),
                rs.getString("recipient_ref"),
                rs.getString("recipient_hint"),
                NotificationStatus.valueOf(rs.getString("status")),
                rs.getInt("attempt_count"),
                rs.getInt("max_attempts"),
                rs.getObject("claim_token", UUID.class),
                rs.getString("claimed_by"),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                toInstant(rs.getObject("next_attempt_at", OffsetDateTime.class)),
                rs.getString("provider_name"),
                rs.getString("provider_ref"),
                rs.getString("provider_idempotency_key"),
                NotificationOutcomeCertainty.valueOf(rs.getString("outcome_certainty")),
                rs.getString("sent_from_address"),
                rs.getString("reply_to_domain"),
                rs.getString("last_error_code"),
                rs.getString("last_error_summary"),
                toInstant(rs.getObject("accepted_at", OffsetDateTime.class)),
                toInstant(rs.getObject("dead_lettered_at", OffsetDateTime.class)),
                rs.getString("correlation_id"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    public record RegisterResult(NotificationLogRecord record, boolean created) {}
}
