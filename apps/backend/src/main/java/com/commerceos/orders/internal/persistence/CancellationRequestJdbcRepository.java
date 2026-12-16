package com.commerceos.orders.internal.persistence;

import com.commerceos.orders.domain.CancellationRequest;
import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.shared.audit.ActorType;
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

/** JDBC persistence for immutable cancellation scope evidence and reviewed resolution state. */
@Repository
public class CancellationRequestJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, order_id, requester_type, requester_id, reason, items_snapshot::text AS items_snapshot_json,
            status, reviewed_by, reviewed_at, review_reason, resolved_at, idempotency_reference,
            financial_recovery_reference, version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public CancellationRequestJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insert(CancellationRequest request) {
        tenantTxExecutor.bindCurrentTransactionToTenant(request.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.cancellation_requests (
                            id, tenant_id, order_id, requester_type, requester_id, reason, items_snapshot, status,
                            reviewed_by, reviewed_at, review_reason, resolved_at, idempotency_reference,
                            financial_recovery_reference, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :orderId, :requesterType, :requesterId, :reason,
                            cast(:itemsSnapshot as jsonb),
                            :status, :reviewedBy, :reviewedAt, :reviewReason, :resolvedAt, :idempotencyReference,
                            :financialRecoveryReference, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", request.id())
                .param("tenantId", request.tenantId())
                .param("orderId", request.orderId())
                .param("requesterType", request.requesterType().name())
                .param("requesterId", request.requesterId())
                .param("reason", request.reason())
                .param("itemsSnapshot", request.itemsSnapshotJson())
                .param("status", request.status().name())
                .param("reviewedBy", request.reviewedBy())
                .param("reviewedAt", utc(request.reviewedAt()))
                .param("reviewReason", request.reviewReason())
                .param("resolvedAt", utc(request.resolvedAt()))
                .param("idempotencyReference", request.idempotencyReference())
                .param("financialRecoveryReference", request.financialRecoveryReference())
                .param("version", request.version())
                .param("createdAt", utc(request.createdAt()))
                .param("updatedAt", utc(request.updatedAt()))
                .update();
    }

    public Optional<CancellationRequest> findById(UUID tenantId, UUID requestId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.cancellation_requests WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", requestId)
                .query(this::map)
                .optional();
    }

    public Optional<CancellationRequest> lockByIdForUpdate(UUID tenantId, UUID requestId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.cancellation_requests WHERE tenant_id = :tenantId"
                        + " AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", requestId)
                .query(this::map)
                .optional();
    }

    public List<CancellationRequest> findByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.cancellation_requests WHERE tenant_id = :tenantId"
                        + " AND order_id = :orderId ORDER BY created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(this::map)
                .list();
    }

    public int resolve(
            UUID tenantId,
            UUID requestId,
            long expectedVersion,
            CancellationRequestStatus expectedStatus,
            CancellationRequestStatus nextStatus,
            String reviewedBy,
            Instant reviewedAt,
            String reviewReason,
            Instant resolvedAt,
            UUID financialRecoveryReference,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.cancellation_requests
                        SET status = :nextStatus, reviewed_by = COALESCE(:reviewedBy, reviewed_by),
                            reviewed_at = COALESCE(:reviewedAt, reviewed_at),
                            review_reason = COALESCE(:reviewReason, review_reason),
                            resolved_at = :resolvedAt, financial_recovery_reference = :financialRecoveryReference,
                            version = version + 1, updated_at = :updatedAt
                        WHERE tenant_id = :tenantId AND id = :id
                          AND version = :expectedVersion AND status = :expectedStatus
                        """)
                .param("tenantId", tenantId)
                .param("id", requestId)
                .param("expectedVersion", expectedVersion)
                .param("expectedStatus", expectedStatus.name())
                .param("nextStatus", nextStatus.name())
                .param("reviewedBy", reviewedBy)
                .param("reviewedAt", utc(reviewedAt))
                .param("reviewReason", reviewReason)
                .param("resolvedAt", utc(resolvedAt))
                .param("financialRecoveryReference", financialRecoveryReference)
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    private CancellationRequest map(ResultSet rs, int rowNum) throws SQLException {
        return new CancellationRequest(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                ActorType.valueOf(rs.getString("requester_type")),
                rs.getString("requester_id"),
                rs.getString("reason"),
                rs.getString("items_snapshot_json"),
                CancellationRequestStatus.valueOf(rs.getString("status")),
                rs.getString("reviewed_by"),
                instant(rs.getObject("reviewed_at", OffsetDateTime.class)),
                rs.getString("review_reason"),
                instant(rs.getObject("resolved_at", OffsetDateTime.class)),
                rs.getString("idempotency_reference"),
                rs.getObject("financial_recovery_reference", UUID.class),
                rs.getLong("version"),
                instant(rs.getObject("created_at", OffsetDateTime.class)),
                instant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    public List<CancellationRequest> listAppliedForAnalyticsBackfill(
            UUID tenantId, Instant cursorUpdatedAt, UUID cursorId, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.cancellation_requests"
                        + " WHERE tenant_id = :tenantId"
                        + " AND status IN ('APPLIED', 'RECOVERY_REQUIRED')"
                        + " AND (CAST(:cursorUpdatedAt AS timestamptz) IS NULL"
                        + "   OR (updated_at, id) > (:cursorUpdatedAt, CAST(:cursorId AS uuid)))"
                        + " ORDER BY updated_at ASC, id ASC"
                        + " LIMIT :limit")
                .param("tenantId", tenantId)
                .param("cursorUpdatedAt", utc(cursorUpdatedAt))
                .param("cursorId", cursorId)
                .param("limit", limit)
                .query(this::map)
                .list();
    }
}
