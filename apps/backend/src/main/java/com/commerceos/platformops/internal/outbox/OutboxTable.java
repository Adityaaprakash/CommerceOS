package com.commerceos.platformops.internal.outbox;

import com.commerceos.shared.outbox.OutboxScope;

/**
 * Compile-time allowlist mapping each OutboxScope to static parameterized PostgreSQL statements.
 * Prevents any string interpolation of dynamic table identifiers.
 */
enum OutboxTable {
    PLATFORM(
            OutboxScope.PLATFORM,
            """
            INSERT INTO public.platform_outbox_events (
                id, event_id, aggregate_type, aggregate_id, aggregate_version,
                type, schema_version, safe_payload, created_at, available_at,
                state, attempts, max_attempts
            ) VALUES (
                :id, :eventId, :aggregateType, :aggregateId, :aggregateVersion,
                :eventType, :schemaVersion, CAST(:safePayload AS jsonb), :createdAt, :availableAt,
                'PENDING', 0, :maxAttempts
            )
            """,
            """
            WITH expired_dead_letter AS (
                SELECT id
                FROM public.platform_outbox_events
                WHERE state = 'PROCESSING'
                  AND lease_until <= :now
                  AND attempts >= max_attempts
                FOR UPDATE SKIP LOCKED
            )
            UPDATE public.platform_outbox_events e
            SET state = 'DEAD_LETTER',
                dead_lettered_at = :now,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = COALESCE(e.last_error_code, 'LEASE_EXPIRED'),
                last_error_summary = 'Outbox claim lease expired at max attempts'
            FROM expired_dead_letter ed
            WHERE e.id = ed.id
            """,
            """
            WITH expired_retryable AS (
                SELECT id
                FROM public.platform_outbox_events
                WHERE state = 'PROCESSING'
                  AND lease_until <= :now
                  AND attempts < max_attempts
                FOR UPDATE SKIP LOCKED
            )
            UPDATE public.platform_outbox_events e
            SET state = 'FAILED',
                available_at = :now,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = COALESCE(e.last_error_code, 'LEASE_EXPIRED'),
                last_error_summary = 'Outbox worker lease expired before completion'
            FROM expired_retryable er
            WHERE e.id = er.id
            """,
            """
            WITH candidates AS (
                SELECT id
                FROM public.platform_outbox_events
                WHERE state IN ('PENDING', 'FAILED')
                  AND available_at <= :now
                ORDER BY available_at ASC, id ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
            )
            UPDATE public.platform_outbox_events e
            SET state = 'PROCESSING',
                attempts = e.attempts + 1,
                claimed_by = :workerId,
                claim_token = gen_random_uuid(),
                lease_until = :leaseUntil
            FROM candidates c
            WHERE e.id = c.id
            RETURNING
                e.id,
                NULL::uuid AS tenant_id,
                e.event_id,
                e.aggregate_type,
                e.aggregate_id,
                e.aggregate_version,
                e.type,
                e.schema_version,
                e.safe_payload::text AS safe_payload_json,
                e.attempts,
                e.max_attempts,
                e.claim_token,
                e.lease_until
            """,
            """
            UPDATE public.platform_outbox_events
            SET state = 'PUBLISHED',
                published_at = :now,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = NULL,
                last_error_summary = NULL
            WHERE id = :id
              AND state = 'PROCESSING'
              AND claim_token = :claimToken
            """,
            """
            UPDATE public.platform_outbox_events
            SET state = 'FAILED',
                available_at = :nextAvailableAt,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = :errorCode,
                last_error_summary = :errorSummary
            WHERE id = :id
              AND state = 'PROCESSING'
              AND claim_token = :claimToken
            """,
            """
            UPDATE public.platform_outbox_events
            SET state = 'DEAD_LETTER',
                dead_lettered_at = :now,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = :errorCode,
                last_error_summary = :errorSummary
            WHERE id = :id
              AND state = 'PROCESSING'
              AND claim_token = :claimToken
            """),
    TENANT(
            OutboxScope.TENANT,
            """
            INSERT INTO public.outbox_events (
                id, tenant_id, event_id, aggregate_type, aggregate_id, aggregate_version,
                type, schema_version, safe_payload, created_at, available_at,
                state, attempts, max_attempts
            ) VALUES (
                :id, :tenantId, :eventId, :aggregateType, :aggregateId, :aggregateVersion,
                :eventType, :schemaVersion, CAST(:safePayload AS jsonb), :createdAt, :availableAt,
                'PENDING', 0, :maxAttempts
            )
            """,
            """
            WITH expired_dead_letter AS (
                SELECT id
                FROM public.outbox_events
                WHERE state = 'PROCESSING'
                  AND lease_until <= :now
                  AND attempts >= max_attempts
                FOR UPDATE SKIP LOCKED
            )
            UPDATE public.outbox_events e
            SET state = 'DEAD_LETTER',
                dead_lettered_at = :now,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = COALESCE(e.last_error_code, 'LEASE_EXPIRED'),
                last_error_summary = 'Outbox claim lease expired at max attempts'
            FROM expired_dead_letter ed
            WHERE e.id = ed.id
            """,
            """
            WITH expired_retryable AS (
                SELECT id
                FROM public.outbox_events
                WHERE state = 'PROCESSING'
                  AND lease_until <= :now
                  AND attempts < max_attempts
                FOR UPDATE SKIP LOCKED
            )
            UPDATE public.outbox_events e
            SET state = 'FAILED',
                available_at = :now,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = COALESCE(e.last_error_code, 'LEASE_EXPIRED'),
                last_error_summary = 'Outbox worker lease expired before completion'
            FROM expired_retryable er
            WHERE e.id = er.id
            """,
            """
            WITH candidates AS (
                SELECT id
                FROM public.outbox_events
                WHERE state IN ('PENDING', 'FAILED')
                  AND available_at <= :now
                ORDER BY available_at ASC, id ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
            )
            UPDATE public.outbox_events e
            SET state = 'PROCESSING',
                attempts = e.attempts + 1,
                claimed_by = :workerId,
                claim_token = gen_random_uuid(),
                lease_until = :leaseUntil
            FROM candidates c
            WHERE e.id = c.id
            RETURNING
                e.id,
                e.tenant_id,
                e.event_id,
                e.aggregate_type,
                e.aggregate_id,
                e.aggregate_version,
                e.type,
                e.schema_version,
                e.safe_payload::text AS safe_payload_json,
                e.attempts,
                e.max_attempts,
                e.claim_token,
                e.lease_until
            """,
            """
            UPDATE public.outbox_events
            SET state = 'PUBLISHED',
                published_at = :now,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = NULL,
                last_error_summary = NULL
            WHERE id = :id
              AND state = 'PROCESSING'
              AND claim_token = :claimToken
            """,
            """
            UPDATE public.outbox_events
            SET state = 'FAILED',
                available_at = :nextAvailableAt,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = :errorCode,
                last_error_summary = :errorSummary
            WHERE id = :id
              AND state = 'PROCESSING'
              AND claim_token = :claimToken
            """,
            """
            UPDATE public.outbox_events
            SET state = 'DEAD_LETTER',
                dead_lettered_at = :now,
                claim_token = NULL,
                claimed_by = NULL,
                lease_until = NULL,
                last_error_code = :errorCode,
                last_error_summary = :errorSummary
            WHERE id = :id
              AND state = 'PROCESSING'
              AND claim_token = :claimToken
            """);

    private final OutboxScope scope;
    private final String insertSql;
    private final String recoverExpiredDeadLetterSql;
    private final String recoverExpiredRetryableSql;
    private final String claimBatchSql;
    private final String completePublishedSql;
    private final String recordRetryFailureSql;
    private final String recordDeadLetterSql;

    OutboxTable(
            OutboxScope scope,
            String insertSql,
            String recoverExpiredDeadLetterSql,
            String recoverExpiredRetryableSql,
            String claimBatchSql,
            String completePublishedSql,
            String recordRetryFailureSql,
            String recordDeadLetterSql) {
        this.scope = scope;
        this.insertSql = insertSql;
        this.recoverExpiredDeadLetterSql = recoverExpiredDeadLetterSql;
        this.recoverExpiredRetryableSql = recoverExpiredRetryableSql;
        this.claimBatchSql = claimBatchSql;
        this.completePublishedSql = completePublishedSql;
        this.recordRetryFailureSql = recordRetryFailureSql;
        this.recordDeadLetterSql = recordDeadLetterSql;
    }

    static OutboxTable forScope(OutboxScope scope) {
        return switch (scope) {
            case PLATFORM -> PLATFORM;
            case TENANT -> TENANT;
        };
    }

    OutboxScope scope() {
        return scope;
    }

    String insertSql() {
        return insertSql;
    }

    String recoverExpiredDeadLetterSql() {
        return recoverExpiredDeadLetterSql;
    }

    String recoverExpiredRetryableSql() {
        return recoverExpiredRetryableSql;
    }

    String claimBatchSql() {
        return claimBatchSql;
    }

    String completePublishedSql() {
        return completePublishedSql;
    }

    String recordRetryFailureSql() {
        return recordRetryFailureSql;
    }

    String recordDeadLetterSql() {
        return recordDeadLetterSql;
    }
}
