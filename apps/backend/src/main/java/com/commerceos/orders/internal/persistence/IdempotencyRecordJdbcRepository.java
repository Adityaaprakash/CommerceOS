package com.commerceos.orders.internal.persistence;

import com.commerceos.orders.domain.IdempotencyRecord;
import com.commerceos.orders.domain.IdempotencyResponseState;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * JDBC repository for tenant-scoped {@code public.idempotency_records} protected by
 * {@code FORCE ROW LEVEL SECURITY} and unique scope constraint.
 */
@Repository
public class IdempotencyRecordJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, actor_scope, operation, key_hash, request_hash,
            resource_id, response_state, expires_at, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public IdempotencyRecordJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void acquireOperationLock(UUID tenantId, String actorScope, String operation, String keyHash) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))")
                .param("lockKey", "idemp:" + tenantId + ":" + actorScope + ":" + operation + ":" + keyHash)
                .query(Object.class)
                .optional();
    }

    public Optional<IdempotencyRecord> findByScope(UUID tenantId, String actorScope, String operation, String keyHash) {
        return queryByScope(tenantId, actorScope, operation, keyHash, "");
    }

    public Optional<IdempotencyRecord> lockByScopeForUpdate(
            UUID tenantId, String actorScope, String operation, String keyHash) {
        return queryByScope(tenantId, actorScope, operation, keyHash, " FOR UPDATE");
    }

    public Optional<IdempotencyRecord> insertIfAbsent(IdempotencyRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(record.tenantId());
        return jdbcClient
                .sql("""
                        INSERT INTO public.idempotency_records (
                            id, tenant_id, actor_scope, operation, key_hash, request_hash,
                            resource_id, response_state, expires_at, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :actorScope, :operation, :keyHash, :requestHash,
                            :resourceId, :responseState, :expiresAt, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, actor_scope, operation, key_hash) DO NOTHING
                        RETURNING\s""" + " " + COLUMNS)
                .param("id", record.id())
                .param("tenantId", record.tenantId())
                .param("actorScope", record.actorScope())
                .param("operation", record.operation())
                .param("keyHash", record.keyHash())
                .param("requestHash", record.requestHash())
                .param("resourceId", record.resourceId())
                .param("responseState", record.responseState().name())
                .param("expiresAt", utc(record.expiresAt()))
                .param("createdAt", utc(record.createdAt()))
                .param("updatedAt", utc(record.updatedAt()))
                .query(this::mapRecord)
                .optional();
    }

    public int markCompleted(UUID tenantId, UUID id, UUID resourceId, Instant updatedAt) {
        Objects.requireNonNull(resourceId, "resourceId must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.idempotency_records
                        SET resource_id = :resourceId,
                            response_state = :state,
                            updated_at = GREATEST(created_at, :updatedAt)
                        WHERE tenant_id = :tenantId
                          AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .param("resourceId", resourceId)
                .param("state", IdempotencyResponseState.COMPLETED.name())
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int markFailed(UUID tenantId, UUID id, String requestHash, Instant expiresAt, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.idempotency_records
                        SET response_state = :state,
                            request_hash = :requestHash,
                            expires_at = :expiresAt,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .param("state", IdempotencyResponseState.FAILED.name())
                .param("requestHash", requestHash)
                .param("expiresAt", utc(expiresAt))
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int refreshRetryInProgress(
            UUID tenantId, UUID id, String requestHash, Instant expiresAt, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.idempotency_records
                        SET response_state = :state,
                            request_hash = :requestHash,
                            resource_id = NULL,
                            expires_at = :expiresAt,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .param("state", IdempotencyResponseState.IN_PROGRESS.name())
                .param("requestHash", requestHash)
                .param("expiresAt", utc(expiresAt))
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    public int purgeExpired(UUID tenantId, Instant now, Instant cutoff, int batchSize) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer count = jdbcClient
                .sql(
                        "SELECT public.purge_expired_tenant_idempotency_records(:tenantId, CAST(:now AS timestamptz), CAST(:cutoff AS timestamptz), :batchSize)")
                .param("tenantId", tenantId)
                .param("now", utc(now))
                .param("cutoff", utc(cutoff))
                .param("batchSize", batchSize)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private Optional<IdempotencyRecord> queryByScope(
            UUID tenantId, String actorScope, String operation, String keyHash, String lockSuffix) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.idempotency_records WHERE tenant_id = :tenantId"
                        + " AND actor_scope = :actorScope AND operation = :operation AND key_hash = :keyHash"
                        + lockSuffix)
                .param("tenantId", tenantId)
                .param("actorScope", actorScope)
                .param("operation", operation)
                .param("keyHash", keyHash)
                .query(this::mapRecord)
                .optional();
    }

    private IdempotencyRecord mapRecord(ResultSet rs, int rowNum) throws SQLException {
        return new IdempotencyRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("actor_scope"),
                rs.getString("operation"),
                rs.getString("key_hash"),
                rs.getString("request_hash"),
                rs.getObject("resource_id", UUID.class),
                IdempotencyResponseState.valueOf(rs.getString("response_state")),
                toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
