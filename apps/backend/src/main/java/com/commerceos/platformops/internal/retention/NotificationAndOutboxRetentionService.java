package com.commerceos.platformops.internal.retention;

import com.commerceos.platformops.internal.retention.OutboxPayloadRedactionPolicy.RedactionDecision;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Bounded tenant-scoped PII redaction service for {@code public.notification_logs} and
 * {@code public.outbox_events}. Strictly runs under {@code app_runtime} {@code FORCE RLS},
 * preserves active/unresolved/replay-eligible records, maintains {@code ACCEPTED} anti-resend
 * guarantees, and supports DPDP customer privacy erasure.
 */
@Service
public class NotificationAndOutboxRetentionService {

    private static final String POLICY_NOTIF_30D = "NOTIFICATION_PII_30D_REDACTED";
    private static final String POLICY_NOTIF_ERASURE = "NOTIFICATION_PRIVACY_ERASURE_REDACTED";

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final OutboxPayloadRedactionPolicy redactionPolicy;

    public NotificationAndOutboxRetentionService(
            JdbcClient jdbcClient,
            TenantTransactionExecutor tenantTxExecutor,
            OutboxPayloadRedactionPolicy redactionPolicy) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.redactionPolicy = Objects.requireNonNull(redactionPolicy, "redactionPolicy must not be null");
    }

    public int redactExpiredNotificationLogs(UUID tenantId, Instant now, Duration retentionAge, int batchSize) {
        validateWindowArgs(tenantId, now, retentionAge, batchSize);
        Instant cutoff = now.minus(retentionAge);
        OffsetDateTime nowUtc = utc(now);
        OffsetDateTime cutoffUtc = utc(cutoff);

        return tenantTxExecutor.executeInNewTenantTransaction(tenantId, () -> {
            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            Integer updated = jdbcClient
                    .sql("""
                            WITH candidates AS (
                                SELECT nl.id
                                FROM public.notification_logs nl
                                WHERE nl.tenant_id = :tenantId
                                  AND nl.pii_redacted_at IS NULL
                                  AND nl.created_at < CAST(:cutoff AS timestamptz)
                                  AND nl.updated_at < CAST(:cutoff AS timestamptz)
                                  AND nl.outcome_certainty <> 'AMBIGUOUS'
                                  AND nl.status IN ('ACCEPTED', 'DEV_NOOP', 'SKIPPED', 'FAILED', 'DEAD_LETTER')
                                  AND NOT EXISTS (
                                      SELECT 1
                                      FROM public.outbox_events oe
                                      WHERE oe.tenant_id = nl.tenant_id
                                        AND (oe.id = nl.source_outbox_id OR oe.event_id = nl.event_id)
                                        AND oe.state IN ('PENDING', 'PROCESSING', 'FAILED')
                                  )
                                  AND (
                                      nl.status <> 'DEAD_LETTER'
                                      OR NOT EXISTS (
                                          SELECT 1
                                          FROM public.outbox_events oe
                                          WHERE oe.tenant_id = nl.tenant_id
                                            AND (oe.id = nl.source_outbox_id OR oe.event_id = nl.event_id)
                                            AND oe.state = 'DEAD_LETTER'
                                            AND COALESCE(oe.replay_blocked_reason, '') = ''
                                            AND (
                                                oe.last_error_code IS NULL
                                                OR oe.last_error_code NOT IN (
                                                    'PLATFORM_SENDER_INVALID',
                                                    'PLATFORM_SENDER_UNVERIFIED',
                                                    'SENDER_OVERRIDE_FORBIDDEN',
                                                    'UNSUPPORTED_TEMPLATE_VERSION',
                                                    'UNSUPPORTED_TEMPLATE_KEY',
                                                    'INVALID_RECIPIENT_DOMAIN',
                                                    'PERMANENT_RECIPIENT_REJECTED',
                                                    'INVALID_PAYLOAD',
                                                    'NO_OUTBOX_HANDLER',
                                                    'PROVIDER_DID_NOT_ACCEPT',
                                                    'INVALID_MEDIA_ID'
                                                )
                                            )
                                      )
                                  )
                                ORDER BY nl.created_at ASC, nl.id ASC
                                LIMIT :batchSize
                                FOR UPDATE OF nl SKIP LOCKED
                            )
                            UPDATE public.notification_logs target
                            SET recipient_hint = NULL,
                                last_error_summary = NULL,
                                pii_redacted_at = CAST(:now AS timestamptz),
                                pii_redaction_policy = :policy,
                                updated_at = CASE
                                    WHEN target.updated_at > CAST(:now AS timestamptz) THEN target.updated_at
                                    ELSE CAST(:now AS timestamptz)
                                END
                            FROM candidates c
                            WHERE target.tenant_id = :tenantId
                              AND target.id = c.id
                              AND target.pii_redacted_at IS NULL
                            """)
                    .param("tenantId", tenantId)
                    .param("now", nowUtc)
                    .param("cutoff", cutoffUtc)
                    .param("batchSize", batchSize)
                    .param("policy", POLICY_NOTIF_30D)
                    .update();
            return updated == null ? 0 : updated;
        });
    }

    public int redactExpiredOutboxEvents(UUID tenantId, Instant now, Duration retentionAge, int batchSize) {
        validateWindowArgs(tenantId, now, retentionAge, batchSize);
        Instant cutoff = now.minus(retentionAge);
        OffsetDateTime nowUtc = utc(now);
        OffsetDateTime cutoffUtc = utc(cutoff);

        return tenantTxExecutor.executeInNewTenantTransaction(tenantId, () -> {
            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            List<OutboxRedactionCandidate> candidates = jdbcClient
                    .sql("""
                            SELECT oe.id, oe.type, oe.schema_version, oe.safe_payload::text AS safe_payload_json,
                                   oe.state, oe.last_error_code, oe.last_error_summary, oe.pii_redacted_at
                            FROM public.outbox_events oe
                            WHERE oe.tenant_id = :tenantId
                              AND oe.pii_redacted_at IS NULL
                              AND oe.created_at < CAST(:cutoff AS timestamptz)
                              AND (
                                  (oe.state = 'PUBLISHED'
                                      AND COALESCE(oe.published_at, oe.created_at) < CAST(:cutoff AS timestamptz))
                                  OR (
                                      oe.state = 'DEAD_LETTER'
                                      AND COALESCE(oe.dead_lettered_at, oe.created_at) < CAST(:cutoff AS timestamptz)
                                      AND oe.replay_target_consumer IS NULL
                                      AND (
                                          oe.last_error_code IN (
                                              'PLATFORM_SENDER_INVALID',
                                              'PLATFORM_SENDER_UNVERIFIED',
                                              'SENDER_OVERRIDE_FORBIDDEN',
                                              'UNSUPPORTED_TEMPLATE_VERSION',
                                              'UNSUPPORTED_TEMPLATE_KEY',
                                              'INVALID_RECIPIENT_DOMAIN',
                                              'PERMANENT_RECIPIENT_REJECTED',
                                              'INVALID_PAYLOAD',
                                              'NO_OUTBOX_HANDLER',
                                              'PROVIDER_DID_NOT_ACCEPT',
                                              'INVALID_MEDIA_ID'
                                          )
                                          OR EXISTS (
                                              SELECT 1
                                              FROM public.notification_logs nl
                                              WHERE nl.tenant_id = oe.tenant_id
                                                AND (nl.source_outbox_id = oe.id OR nl.event_id = oe.event_id)
                                                AND (
                                                    nl.status IN ('ACCEPTED', 'DEV_NOOP', 'SKIPPED')
                                                    OR nl.outcome_certainty = 'CONFIRMED_ACCEPTED'
                                                )
                                          )
                                      )
                                  )
                              )
                              AND NOT EXISTS (
                                  SELECT 1
                                  FROM public.notification_logs nl
                                  WHERE nl.tenant_id = oe.tenant_id
                                    AND (nl.source_outbox_id = oe.id OR nl.event_id = oe.event_id)
                                    AND (
                                        nl.status IN ('PENDING', 'PROCESSING', 'RETRY_PENDING', 'AMBIGUOUS')
                                        OR nl.outcome_certainty = 'AMBIGUOUS'
                                    )
                              )
                            ORDER BY oe.created_at ASC, oe.id ASC
                            LIMIT :batchSize
                            FOR UPDATE OF oe SKIP LOCKED
                            """)
                    .param("tenantId", tenantId)
                    .param("cutoff", cutoffUtc)
                    .param("batchSize", batchSize)
                    .query((rs, rowNum) -> new OutboxRedactionCandidate(
                            rs.getObject("id", UUID.class),
                            rs.getString("type"),
                            rs.getInt("schema_version"),
                            rs.getString("safe_payload_json"),
                            rs.getString("state"),
                            rs.getString("last_error_code"),
                            rs.getString("last_error_summary"),
                            rs.getObject("pii_redacted_at", OffsetDateTime.class)))
                    .list();

            int count = 0;
            for (OutboxRedactionCandidate row : candidates) {
                count += applyOutboxRedaction(tenantId, row, nowUtc, false);
            }
            return count;
        });
    }

    /**
     * Participates in an active customer DPDP erasure transaction after {@code customers} and
     * customer {@code orders} have been deterministically locked {@code FOR UPDATE}.
     */
    public PrivacyRedactionCounts redactForCustomerPrivacyErasure(
            UUID tenantId, UUID customerId, List<UUID> orderIds, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(customerId, "customerId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        String customerIdText = customerId.toString();
        String orderIdsCsv =
                orderIds == null ? "" : orderIds.stream().map(UUID::toString).collect(Collectors.joining(","));
        OffsetDateTime nowUtc = utc(now);

        List<OutboxRedactionCandidate> lockedOutbox = jdbcClient
                .sql("""
                        SELECT oe.id, oe.type, oe.schema_version, oe.safe_payload::text AS safe_payload_json,
                               oe.state, oe.last_error_code, oe.last_error_summary, oe.pii_redacted_at
                        FROM public.outbox_events oe
                        WHERE oe.tenant_id = :tenantId
                          AND (
                              (oe.aggregate_type = 'CUSTOMER' AND oe.aggregate_id = :customerId)
                              OR (:orderIdsCsv <> '' AND (
                                  oe.aggregate_id = ANY(pg_catalog.string_to_array(:orderIdsCsv, ','))
                                  OR oe.safe_payload->>'orderId' = ANY(pg_catalog.string_to_array(:orderIdsCsv, ','))
                                  OR oe.safe_payload->>'originalOrderId'
                                      = ANY(pg_catalog.string_to_array(:orderIdsCsv, ','))
                                  OR oe.safe_payload->>'replacementOrderId'
                                      = ANY(pg_catalog.string_to_array(:orderIdsCsv, ','))
                              ))
                          )
                        ORDER BY oe.id ASC
                        FOR UPDATE OF oe
                        """)
                .param("tenantId", tenantId)
                .param("customerId", customerIdText)
                .param("orderIdsCsv", orderIdsCsv)
                .query((rs, rowNum) -> new OutboxRedactionCandidate(
                        rs.getObject("id", UUID.class),
                        rs.getString("type"),
                        rs.getInt("schema_version"),
                        rs.getString("safe_payload_json"),
                        rs.getString("state"),
                        rs.getString("last_error_code"),
                        rs.getString("last_error_summary"),
                        rs.getObject("pii_redacted_at", OffsetDateTime.class)))
                .list();

        if (lockedOutbox.isEmpty()) {
            return new PrivacyRedactionCounts(0, 0);
        }

        String outboxIdsCsv = lockedOutbox.stream().map(r -> r.id().toString()).collect(Collectors.joining(","));
        int notifRedacted = jdbcClient
                .sql("""
                        WITH locked_notif AS (
                            SELECT nl.id
                            FROM public.notification_logs nl
                            WHERE nl.tenant_id = :tenantId
                              AND nl.pii_redacted_at IS NULL
                              AND nl.status NOT IN ('PROCESSING', 'AMBIGUOUS')
                              AND nl.outcome_certainty <> 'AMBIGUOUS'
                              AND (
                                  nl.source_outbox_id = ANY(pg_catalog.string_to_array(:outboxIdsCsv, ',')::uuid[])
                                  OR nl.event_id IN (
                                      SELECT oe.event_id
                                      FROM public.outbox_events oe
                                      WHERE oe.tenant_id = :tenantId
                                        AND oe.id = ANY(pg_catalog.string_to_array(:outboxIdsCsv, ',')::uuid[])
                                  )
                              )
                            ORDER BY nl.id ASC
                            FOR UPDATE OF nl
                        )
                        UPDATE public.notification_logs target
                        SET recipient_hint = NULL,
                            last_error_summary = NULL,
                            pii_redacted_at = CAST(:now AS timestamptz),
                            pii_redaction_policy = :policy,
                            updated_at = CASE
                                WHEN target.updated_at > CAST(:now AS timestamptz) THEN target.updated_at
                                ELSE CAST(:now AS timestamptz)
                            END
                        FROM locked_notif ln
                        WHERE target.tenant_id = :tenantId
                          AND target.id = ln.id
                          AND target.pii_redacted_at IS NULL
                        """)
                .param("tenantId", tenantId)
                .param("outboxIdsCsv", outboxIdsCsv)
                .param("now", nowUtc)
                .param("policy", POLICY_NOTIF_ERASURE)
                .update();

        int outboxRedacted = 0;
        for (OutboxRedactionCandidate row : lockedOutbox) {
            if ("PROCESSING".equals(row.state()) || row.alreadyRedacted()) {
                continue;
            }
            outboxRedacted += applyOutboxRedaction(tenantId, row, nowUtc, true);
        }
        return new PrivacyRedactionCounts(outboxRedacted, notifRedacted);
    }

    private int applyOutboxRedaction(
            UUID tenantId, OutboxRedactionCandidate row, OffsetDateTime nowUtc, boolean customerPrivacyErasure) {
        RedactionDecision decision = redactionPolicy.redact(
                row.eventType(), row.schemaVersion(), row.safePayloadJson(), customerPrivacyErasure);
        String sanitizedSummary = sanitizeOutboxErrorSummary(row.state(), row.lastErrorCode(), row.lastErrorSummary());

        return jdbcClient
                .sql("""
                        UPDATE public.outbox_events
                        SET safe_payload = CAST(:safePayload AS jsonb),
                            pii_redacted_at = COALESCE(pii_redacted_at, CAST(:now AS timestamptz)),
                            pii_redaction_policy = :policy,
                            replay_blocked_reason = :blockedReason,
                            last_error_summary = :errorSummary
                        WHERE tenant_id = :tenantId
                          AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", row.id())
                .param("safePayload", decision.sanitizedPayloadJson())
                .param("now", nowUtc)
                .param("policy", decision.policy())
                .param("blockedReason", decision.replayBlockedReason())
                .param("errorSummary", sanitizedSummary)
                .update();
    }

    private static String sanitizeOutboxErrorSummary(String state, String errorCode, String existingSummary) {
        if ("PUBLISHED".equals(state)) {
            return null;
        }
        if (existingSummary == null || existingSummary.isBlank()) {
            return null;
        }
        String code = errorCode == null || errorCode.isBlank() ? "ERROR" : errorCode;
        return SafeMetadataSanitizer.sanitizeSummary("Redacted after retention (" + code + ")", 500);
    }

    private static void validateWindowArgs(UUID tenantId, Instant now, Duration retentionAge, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(retentionAge, "retentionAge must not be null");
        if (retentionAge.isZero() || retentionAge.isNegative()) {
            throw new IllegalArgumentException("retentionAge must be positive");
        }
        if (batchSize < 1 || batchSize > 500) {
            throw new IllegalArgumentException("batchSize must be between 1 and 500");
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private record OutboxRedactionCandidate(
            UUID id,
            String eventType,
            int schemaVersion,
            String safePayloadJson,
            String state,
            String lastErrorCode,
            String lastErrorSummary,
            OffsetDateTime piiRedactedAt) {

        boolean alreadyRedacted() {
            return piiRedactedAt != null;
        }
    }

    public record PrivacyRedactionCounts(int outboxEventsRedacted, int notificationLogsRedacted) {}
}
