package com.commerceos.platformops.internal.exports;

import com.commerceos.platformops.internal.analytics.AnalyticsTimezone;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.CRC32;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Tenant-bound JDBC repository for {@code public.export_jobs} under {@code FORCE ROW LEVEL SECURITY}.
 */
@Repository
public class ExportJobJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, requester_id, type, filters::text AS filters_json, timezone,
            range_start_date, range_end_date, status, idempotency_key_hash, request_hash,
            attempt_count, next_attempt_at, claim_token, lease_until, source_watermark_seq,
            snapshot_at, object_key, file_name, content_type, row_count, file_size_bytes,
            checksum_sha256, expires_at, artifact_cleanup_status, artifact_cleaned_at,
            safe_error, requested_at, started_at, completed_at, updated_at, version
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ExportJobJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void acquireIdempotencyLock(UUID tenantId, String idempotencyKeyHash) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int k1 = crc32("export_jobs|" + tenantId);
        int k2 = crc32(idempotencyKeyHash);
        jdbcClient
                .sql("SELECT pg_advisory_xact_lock(:k1, :k2)")
                .param("k1", k1)
                .param("k2", k2)
                .query((rs, rowNum) -> 1)
                .single();
    }

    public void insert(ExportJobRecord job) {
        tenantTxExecutor.bindCurrentTransactionToTenant(job.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.export_jobs (
                            id, tenant_id, requester_id, type, filters, timezone,
                            range_start_date, range_end_date, status, idempotency_key_hash, request_hash,
                            attempt_count, next_attempt_at, claim_token, lease_until, source_watermark_seq,
                            snapshot_at, object_key, file_name, content_type, row_count, file_size_bytes,
                            checksum_sha256, expires_at, artifact_cleanup_status, artifact_cleaned_at,
                            safe_error, requested_at, started_at, completed_at, updated_at, version
                        ) VALUES (
                            :id, :tenantId, :requesterId, :type, cast(:filtersJson as jsonb), :timezone,
                            :startDate, :endDate, :status, :idempotencyKeyHash, :requestHash,
                            :attemptCount, :nextAttemptAt, :claimToken, :leaseUntil, :sourceWatermarkSeq,
                            :snapshotAt, :objectKey, :fileName, :contentType, :rowCount, :fileSizeBytes,
                            :checksumSha256, :expiresAt, :artifactCleanupStatus, :artifactCleanedAt,
                            :safeError, :requestedAt, :startedAt, :completedAt, :updatedAt, :version
                        )
                        """)
                .param("id", job.id())
                .param("tenantId", job.tenantId())
                .param("requesterId", job.requesterId())
                .param("type", job.type().name())
                .param("filtersJson", job.filtersJson())
                .param("timezone", job.timezone().zoneName())
                .param("startDate", job.rangeStartDate())
                .param("endDate", job.rangeEndDate())
                .param("status", job.status().name())
                .param("idempotencyKeyHash", job.idempotencyKeyHash())
                .param("requestHash", job.requestHash())
                .param("attemptCount", job.attemptCount())
                .param("nextAttemptAt", utc(job.nextAttemptAt()))
                .param("claimToken", job.claimToken())
                .param("leaseUntil", utc(job.leaseUntil()))
                .param("sourceWatermarkSeq", job.sourceWatermarkSeq())
                .param("snapshotAt", utc(job.snapshotAt()))
                .param("objectKey", job.objectKey())
                .param("fileName", job.fileName())
                .param("contentType", job.contentType())
                .param("rowCount", job.rowCount())
                .param("fileSizeBytes", job.fileSizeBytes())
                .param("checksumSha256", job.checksumSha256())
                .param("expiresAt", utc(job.expiresAt()))
                .param("artifactCleanupStatus", job.artifactCleanupStatus().name())
                .param("artifactCleanedAt", utc(job.artifactCleanedAt()))
                .param("safeError", job.safeError())
                .param("requestedAt", utc(job.requestedAt()))
                .param("startedAt", utc(job.startedAt()))
                .param("completedAt", utc(job.completedAt()))
                .param("updatedAt", utc(job.updatedAt()))
                .param("version", job.version())
                .update();
    }

    public Optional<ExportJobRecord> findById(UUID tenantId, UUID jobId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.export_jobs WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", jobId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<ExportJobRecord> lockByIdForUpdate(UUID tenantId, UUID jobId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.export_jobs WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", jobId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<ExportJobRecord> findByIdempotencyKeyHash(UUID tenantId, String idempotencyKeyHash) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.export_jobs WHERE tenant_id = :tenantId AND idempotency_key_hash = :keyHash")
                .param("tenantId", tenantId)
                .param("keyHash", idempotencyKeyHash)
                .query(this::mapRow)
                .optional();
    }

    public List<ExportJobRecord> listKeyset(
            UUID tenantId,
            ExportJobType typeFilter,
            ExportJobStatus statusFilter,
            Instant cursorRequestedAt,
            UUID cursorId,
            int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql =
                new StringBuilder("SELECT " + COLUMNS + " FROM public.export_jobs WHERE tenant_id = :tenantId");
        if (typeFilter != null) {
            sql.append(" AND type = :type");
        }
        if (statusFilter != null) {
            sql.append(" AND status = :status");
        }
        if (cursorRequestedAt != null && cursorId != null) {
            sql.append(" AND (requested_at < :cursorAt OR (requested_at = :cursorAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY requested_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (typeFilter != null) {
            spec = spec.param("type", typeFilter.name());
        }
        if (statusFilter != null) {
            spec = spec.param("status", statusFilter.name());
        }
        if (cursorRequestedAt != null && cursorId != null) {
            spec = spec.param("cursorAt", utc(cursorRequestedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne).query(this::mapRow).list();
    }

    public int failExhaustedExpiredLeases(UUID tenantId, int maxAttempts, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.export_jobs
                        SET status = 'FAILED',
                            claim_token = NULL,
                            lease_until = NULL,
                            safe_error = 'LEASE_EXPIRED_MAX_ATTEMPTS',
                            completed_at = :now,
                            updated_at = :now,
                            version = version + 1
                        WHERE tenant_id = :tenantId
                          AND status = 'PROCESSING'
                          AND lease_until <= :now
                          AND attempt_count >= :maxAttempts
                        """)
                .param("tenantId", tenantId)
                .param("now", utc(now))
                .param("maxAttempts", maxAttempts)
                .update();
    }

    public List<ExportJobRecord> claimDueJobs(
            UUID tenantId, int maxAttempts, int batchSize, Instant leaseUntil, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        List<UUID> candidateIds = jdbcClient
                .sql("""
                        SELECT id
                        FROM public.export_jobs
                        WHERE tenant_id = :tenantId
                          AND (
                              (status IN ('PENDING', 'RETRY_PENDING') AND next_attempt_at <= :now)
                              OR (status = 'PROCESSING' AND lease_until <= :now AND attempt_count < :maxAttempts)
                          )
                        ORDER BY next_attempt_at ASC, requested_at ASC, id ASC
                        LIMIT :batchSize
                        FOR UPDATE SKIP LOCKED
                        """)
                .param("tenantId", tenantId)
                .param("now", utc(now))
                .param("maxAttempts", maxAttempts)
                .param("batchSize", batchSize)
                .query(UUID.class)
                .list();
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        List<ExportJobRecord> claimed = new ArrayList<>(candidateIds.size());
        for (UUID jobId : candidateIds) {
            UUID token = UUID.randomUUID();
            int updated = jdbcClient
                    .sql("""
                            UPDATE public.export_jobs
                            SET status = 'PROCESSING',
                                claim_token = :claimToken,
                                lease_until = :leaseUntil,
                                attempt_count = attempt_count + 1,
                                started_at = COALESCE(started_at, :now),
                                safe_error = NULL,
                                updated_at = :now,
                                version = version + 1
                            WHERE tenant_id = :tenantId
                              AND id = :id
                            """)
                    .param("claimToken", token)
                    .param("leaseUntil", utc(leaseUntil))
                    .param("now", utc(now))
                    .param("tenantId", tenantId)
                    .param("id", jobId)
                    .update();
            if (updated == 1) {
                findById(tenantId, jobId).ifPresent(claimed::add);
            }
        }
        return List.copyOf(claimed);
    }

    public record ReadyArtifactMetadata(
            Long sourceWatermarkSeq,
            Instant snapshotAt,
            String objectKey,
            String fileName,
            String contentType,
            int rowCount,
            long fileSizeBytes,
            String checksumSha256,
            Instant expiresAt) {}

    public boolean markReadyFenced(
            UUID tenantId, UUID jobId, UUID claimToken, ReadyArtifactMetadata meta, Instant completedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int rows = jdbcClient
                .sql("""
                        UPDATE public.export_jobs
                        SET status = 'READY',
                            claim_token = NULL,
                            lease_until = NULL,
                            source_watermark_seq = :watermarkSeq,
                            snapshot_at = :snapshotAt,
                            object_key = :objectKey,
                            file_name = :fileName,
                            content_type = :contentType,
                            row_count = :rowCount,
                            file_size_bytes = :fileSizeBytes,
                            checksum_sha256 = :checksum,
                            expires_at = :expiresAt,
                            artifact_cleanup_status = 'RETAINED',
                            safe_error = NULL,
                            completed_at = :completedAt,
                            updated_at = :completedAt,
                            version = version + 1
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("watermarkSeq", meta.sourceWatermarkSeq())
                .param("snapshotAt", utc(meta.snapshotAt()))
                .param("objectKey", meta.objectKey())
                .param("fileName", meta.fileName())
                .param("contentType", meta.contentType())
                .param("rowCount", meta.rowCount())
                .param("fileSizeBytes", meta.fileSizeBytes())
                .param("checksum", meta.checksumSha256())
                .param("expiresAt", utc(meta.expiresAt()))
                .param("completedAt", utc(completedAt))
                .param("tenantId", tenantId)
                .param("id", jobId)
                .param("claimToken", claimToken)
                .update();
        return rows == 1;
    }

    public boolean markRetryFenced(
            UUID tenantId, UUID jobId, UUID claimToken, Instant nextAttemptAt, String safeError, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int rows = jdbcClient
                .sql("""
                        UPDATE public.export_jobs
                        SET status = 'RETRY_PENDING',
                            claim_token = NULL,
                            lease_until = NULL,
                            next_attempt_at = :nextAttemptAt,
                            safe_error = :safeError,
                            updated_at = :now,
                            version = version + 1
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("nextAttemptAt", utc(nextAttemptAt))
                .param("safeError", safeError)
                .param("now", utc(now))
                .param("tenantId", tenantId)
                .param("id", jobId)
                .param("claimToken", claimToken)
                .update();
        return rows == 1;
    }

    public boolean markFailedFenced(UUID tenantId, UUID jobId, UUID claimToken, String safeError, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int rows = jdbcClient
                .sql("""
                        UPDATE public.export_jobs
                        SET status = 'FAILED',
                            claim_token = NULL,
                            lease_until = NULL,
                            safe_error = :safeError,
                            completed_at = :now,
                            updated_at = :now,
                            version = version + 1
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'PROCESSING'
                          AND claim_token = :claimToken
                        """)
                .param("safeError", safeError)
                .param("now", utc(now))
                .param("tenantId", tenantId)
                .param("id", jobId)
                .param("claimToken", claimToken)
                .update();
        return rows == 1;
    }

    public List<ExportJobRecord> claimExpiredArtifactsForCleanup(UUID tenantId, Instant now, int batchSize) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        List<UUID> ids = jdbcClient
                .sql("""
                        SELECT id
                        FROM public.export_jobs
                        WHERE tenant_id = :tenantId
                          AND (
                              (status = 'READY'
                               AND artifact_cleanup_status = 'RETAINED'
                               AND expires_at IS NOT NULL
                               AND expires_at <= :now)
                              OR (status = 'EXPIRED'
                                  AND artifact_cleanup_status = 'CLEANUP_PENDING')
                          )
                        ORDER BY expires_at ASC NULLS FIRST, id ASC
                        LIMIT :batchSize
                        FOR UPDATE SKIP LOCKED
                        """)
                .param("tenantId", tenantId)
                .param("now", utc(now))
                .param("batchSize", batchSize)
                .query(UUID.class)
                .list();
        if (ids.isEmpty()) {
            return List.of();
        }
        List<ExportJobRecord> pendingCleanup = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            jdbcClient
                    .sql("""
                            UPDATE public.export_jobs
                            SET status = 'EXPIRED',
                                artifact_cleanup_status = CASE
                                    WHEN object_key IS NULL THEN 'CLEANED'
                                    ELSE 'CLEANUP_PENDING'
                                END,
                                artifact_cleaned_at = CASE
                                    WHEN object_key IS NULL THEN COALESCE(artifact_cleaned_at, :now)
                                    ELSE artifact_cleaned_at
                                END,
                                updated_at = :now,
                                version = version + 1
                            WHERE tenant_id = :tenantId
                              AND id = :id
                            """)
                    .param("now", utc(now))
                    .param("tenantId", tenantId)
                    .param("id", id)
                    .update();
            findById(tenantId, id).ifPresent(pendingCleanup::add);
        }
        return List.copyOf(pendingCleanup);
    }

    public boolean markArtifactCleaned(UUID tenantId, UUID jobId, String expectedObjectKey, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int rows = jdbcClient
                .sql("""
                        UPDATE public.export_jobs
                        SET status = 'EXPIRED',
                            object_key = NULL,
                            artifact_cleanup_status = 'CLEANED',
                            artifact_cleaned_at = :now,
                            updated_at = :now,
                            version = version + 1
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'EXPIRED'
                          AND artifact_cleanup_status = 'CLEANUP_PENDING'
                          AND object_key = :expectedObjectKey
                        """)
                .param("now", utc(now))
                .param("tenantId", tenantId)
                .param("id", jobId)
                .param("expectedObjectKey", expectedObjectKey)
                .update();
        return rows == 1;
    }

    public boolean transitionReadyToExpired(UUID tenantId, UUID jobId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int rows = jdbcClient
                .sql("""
                        UPDATE public.export_jobs
                        SET status = 'EXPIRED',
                            artifact_cleanup_status = CASE
                                WHEN object_key IS NULL THEN 'CLEANED'
                                ELSE 'CLEANUP_PENDING'
                            END,
                            artifact_cleaned_at = CASE
                                WHEN object_key IS NULL THEN COALESCE(artifact_cleaned_at, :now)
                                ELSE artifact_cleaned_at
                            END,
                            updated_at = :now,
                            version = version + 1
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'READY'
                          AND expires_at IS NOT NULL
                          AND expires_at <= :now
                        """)
                .param("now", utc(now))
                .param("tenantId", tenantId)
                .param("id", jobId)
                .update();
        return rows == 1;
    }

    private ExportJobRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ExportJobRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("requester_id", UUID.class),
                ExportJobType.valueOf(rs.getString("type")),
                rs.getString("filters_json"),
                AnalyticsTimezone.fromZoneName(rs.getString("timezone")),
                rs.getObject("range_start_date", LocalDate.class),
                rs.getObject("range_end_date", LocalDate.class),
                ExportJobStatus.valueOf(rs.getString("status")),
                rs.getString("idempotency_key_hash"),
                rs.getString("request_hash"),
                rs.getInt("attempt_count"),
                toInstant(rs.getObject("next_attempt_at", OffsetDateTime.class)),
                rs.getObject("claim_token", UUID.class),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                rs.getObject("source_watermark_seq", Long.class),
                toInstant(rs.getObject("snapshot_at", OffsetDateTime.class)),
                rs.getString("object_key"),
                rs.getString("file_name"),
                rs.getString("content_type"),
                rs.getObject("row_count", Integer.class),
                rs.getObject("file_size_bytes", Long.class),
                rs.getString("checksum_sha256"),
                toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
                ExportArtifactCleanupStatus.valueOf(rs.getString("artifact_cleanup_status")),
                toInstant(rs.getObject("artifact_cleaned_at", OffsetDateTime.class)),
                rs.getString("safe_error"),
                toInstant(rs.getObject("requested_at", OffsetDateTime.class)),
                toInstant(rs.getObject("started_at", OffsetDateTime.class)),
                toInstant(rs.getObject("completed_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)),
                rs.getLong("version"));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private static int crc32(String s) {
        CRC32 crc = new CRC32();
        crc.update(s.getBytes(StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
