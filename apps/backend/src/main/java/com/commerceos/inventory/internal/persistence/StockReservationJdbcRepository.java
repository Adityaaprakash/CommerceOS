package com.commerceos.inventory.internal.persistence;

import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.inventory.domain.StockReservation;
import com.commerceos.inventory.domain.StockReservationGroup;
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
 * JDBC persistence repository for tenant-scoped {@code stock_reservation_groups} and
 * {@code stock_reservations} protected by PostgreSQL {@code FORCE ROW LEVEL SECURITY}.
 */
@Repository
public class StockReservationJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public StockReservationJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record ReservationLineView(StockReservation reservation, UUID variantId, UUID locationId) {}

    public record ReservationReconciliationRow(
            UUID inventoryId, UUID variantId, UUID locationId, int persistedReserved, long activeReservedSum) {}

    public Optional<StockReservationGroup> insertGroupIfAbsent(StockReservationGroup group) {
        tenantTxExecutor.bindCurrentTransactionToTenant(group.tenantId());
        return jdbcClient
                .sql("""
                        INSERT INTO public.stock_reservation_groups (
                            id, tenant_id, operation_key, request_hash, order_id,
                            status, expires_at, resolved_at, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :operationKey, :requestHash, :orderId,
                            :status, :expiresAt, :resolvedAt, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, operation_key) DO NOTHING
                        RETURNING id, tenant_id, operation_key, request_hash, order_id,
                                  status, expires_at, resolved_at, created_at, updated_at
                        """)
                .param("id", group.id())
                .param("tenantId", group.tenantId())
                .param("operationKey", group.operationKey())
                .param("requestHash", group.requestHash())
                .param("orderId", group.orderId())
                .param("status", group.status().name())
                .param("expiresAt", toUtcOffset(group.expiresAt()))
                .param("resolvedAt", toUtcOffset(group.resolvedAt()))
                .param("createdAt", toUtcOffset(group.createdAt()))
                .param("updatedAt", toUtcOffset(group.updatedAt()))
                .query(this::mapGroup)
                .optional();
    }

    public Optional<StockReservationGroup> findGroupById(UUID tenantId, UUID reservationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, operation_key, request_hash, order_id,
                               status, expires_at, resolved_at, created_at, updated_at
                        FROM public.stock_reservation_groups
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", reservationId)
                .query(this::mapGroup)
                .optional();
    }

    public Optional<StockReservationGroup> findGroupByOperationKey(UUID tenantId, String operationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, operation_key, request_hash, order_id,
                               status, expires_at, resolved_at, created_at, updated_at
                        FROM public.stock_reservation_groups
                        WHERE tenant_id = :tenantId AND operation_key = :operationKey
                        """)
                .param("tenantId", tenantId)
                .param("operationKey", operationKey)
                .query(this::mapGroup)
                .optional();
    }

    public Optional<StockReservationGroup> lockGroupById(UUID tenantId, UUID reservationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, operation_key, request_hash, order_id,
                               status, expires_at, resolved_at, created_at, updated_at
                        FROM public.stock_reservation_groups
                        WHERE tenant_id = :tenantId AND id = :id
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("id", reservationId)
                .query(this::mapGroup)
                .optional();
    }

    public Optional<StockReservationGroup> lockGroupByOperationKey(UUID tenantId, String operationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, operation_key, request_hash, order_id,
                               status, expires_at, resolved_at, created_at, updated_at
                        FROM public.stock_reservation_groups
                        WHERE tenant_id = :tenantId AND operation_key = :operationKey
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("operationKey", operationKey)
                .query(this::mapGroup)
                .optional();
    }

    public List<UUID> findDueExpiredGroupIds(UUID tenantId, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id
                        FROM public.stock_reservation_groups
                        WHERE tenant_id = :tenantId
                          AND status = 'ACTIVE'
                          AND expires_at <= clock_timestamp()
                        ORDER BY expires_at ASC, id ASC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("limit", limit)
                .query((rs, rowNum) -> rs.getObject("id", UUID.class))
                .list();
    }

    public Optional<StockReservationGroup> lockDueGroupCandidate(UUID tenantId, UUID reservationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, operation_key, request_hash, order_id,
                               status, expires_at, resolved_at, created_at, updated_at
                        FROM public.stock_reservation_groups
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'ACTIVE'
                          AND expires_at <= clock_timestamp()
                        FOR UPDATE SKIP LOCKED
                        """)
                .param("tenantId", tenantId)
                .param("id", reservationId)
                .query(this::mapGroup)
                .optional();
    }

    public int updateGroupStatus(
            UUID tenantId,
            UUID reservationId,
            ReservationStatus expectedStatus,
            ReservationStatus nextStatus,
            UUID orderId,
            Instant resolvedAt,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.stock_reservation_groups
                        SET status = :nextStatus,
                            order_id = COALESCE(:orderId, order_id),
                            resolved_at = :resolvedAt,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = :expectedStatus
                        """)
                .param("tenantId", tenantId)
                .param("id", reservationId)
                .param("expectedStatus", expectedStatus.name())
                .param("nextStatus", nextStatus.name())
                .param("orderId", orderId)
                .param("resolvedAt", toUtcOffset(resolvedAt))
                .param("updatedAt", toUtcOffset(updatedAt))
                .update();
    }

    public void insertLines(UUID tenantId, List<StockReservation> lines) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        for (StockReservation line : lines) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.stock_reservations (
                                id, tenant_id, reservation_id, order_id, order_item_id, order_item_addon_id,
                                inventory_id, quantity, status, expires_at, operation_key, created_at, updated_at
                            ) VALUES (
                                :id, :tenantId, :reservationId, :orderId, :orderItemId, :orderItemAddonId,
                                :inventoryId, :quantity, :status, :expiresAt, :operationKey, :createdAt, :updatedAt
                            )
                            """)
                    .param("id", line.id())
                    .param("tenantId", line.tenantId())
                    .param("reservationId", line.reservationId())
                    .param("orderId", line.orderId())
                    .param("orderItemId", line.orderItemId())
                    .param("orderItemAddonId", line.orderItemAddonId())
                    .param("inventoryId", line.inventoryId())
                    .param("quantity", line.quantity())
                    .param("status", line.status().name())
                    .param("expiresAt", toUtcOffset(line.expiresAt()))
                    .param("operationKey", line.operationKey())
                    .param("createdAt", toUtcOffset(line.createdAt()))
                    .param("updatedAt", toUtcOffset(line.updatedAt()))
                    .update();
        }
    }

    public List<StockReservation> lockLinesByReservationIdAscending(UUID tenantId, UUID reservationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, reservation_id, order_id, order_item_id, order_item_addon_id,
                               inventory_id, quantity, status, expires_at, operation_key, created_at, updated_at
                        FROM public.stock_reservations
                        WHERE tenant_id = :tenantId AND reservation_id = :reservationId
                        ORDER BY inventory_id ASC, id ASC
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("reservationId", reservationId)
                .query(this::mapLine)
                .list();
    }

    public List<ReservationLineView> findLineViewsByReservationId(UUID tenantId, UUID reservationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT sr.id, sr.tenant_id, sr.reservation_id, sr.order_id, sr.order_item_id,
                               sr.order_item_addon_id, sr.inventory_id, sr.quantity, sr.status, sr.expires_at,
                               sr.operation_key, sr.created_at, sr.updated_at,
                               ii.variant_id, ii.location_id
                        FROM public.stock_reservations sr
                        JOIN public.inventory_items ii
                          ON ii.tenant_id = sr.tenant_id AND ii.id = sr.inventory_id
                        WHERE sr.tenant_id = :tenantId AND sr.reservation_id = :reservationId
                        ORDER BY sr.inventory_id ASC, sr.id ASC
                        """)
                .param("tenantId", tenantId)
                .param("reservationId", reservationId)
                .query(this::mapLineView)
                .list();
    }

    public int updateLinesStatusByReservationId(
            UUID tenantId,
            UUID reservationId,
            ReservationStatus expectedStatus,
            ReservationStatus nextStatus,
            UUID orderId,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.stock_reservations
                        SET status = :nextStatus,
                            order_id = COALESCE(:orderId, order_id),
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND reservation_id = :reservationId
                          AND status = :expectedStatus
                        """)
                .param("tenantId", tenantId)
                .param("reservationId", reservationId)
                .param("expectedStatus", expectedStatus.name())
                .param("nextStatus", nextStatus.name())
                .param("orderId", orderId)
                .param("updatedAt", toUtcOffset(updatedAt))
                .update();
    }

    public int attachOrderToAllocatedGroup(
            UUID tenantId, UUID reservationId, UUID orderId, UUID orderItemId, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        int groupRows = jdbcClient
                .sql("""
                        UPDATE public.stock_reservation_groups
                        SET order_id = :orderId,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :reservationId
                          AND status = 'ALLOCATED'
                          AND order_id IS NULL
                        """)
                .param("tenantId", tenantId)
                .param("reservationId", reservationId)
                .param("orderId", orderId)
                .param("updatedAt", toUtcOffset(updatedAt))
                .update();
        if (groupRows == 1) {
            jdbcClient
                    .sql("""
                            UPDATE public.stock_reservations
                            SET order_id = :orderId,
                                order_item_id = COALESCE(order_item_id, :orderItemId),
                                updated_at = :updatedAt
                            WHERE tenant_id = :tenantId
                              AND reservation_id = :reservationId
                              AND status = 'ALLOCATED'
                            """)
                    .param("tenantId", tenantId)
                    .param("reservationId", reservationId)
                    .param("orderId", orderId)
                    .param("orderItemId", orderItemId)
                    .param("updatedAt", toUtcOffset(updatedAt))
                    .update();
        }
        return groupRows;
    }

    public int reduceAllocatedLineQuantity(UUID tenantId, UUID lineId, int reduction, Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.stock_reservations
                        SET quantity = quantity - :reduction,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'ALLOCATED'
                          AND quantity > :reduction
                        """)
                .param("tenantId", tenantId)
                .param("id", lineId)
                .param("reduction", reduction)
                .param("updatedAt", toUtcOffset(updatedAt))
                .update();
    }

    public int markAllocatedLinesReleased(UUID tenantId, UUID reservationId, Instant updatedAt) {
        return updateLinesStatusByReservationId(
                tenantId, reservationId, ReservationStatus.ALLOCATED, ReservationStatus.RELEASED, null, updatedAt);
    }

    public Instant fetchDatabaseClockTimestamp() {
        OffsetDateTime ts = jdbcClient
                .sql("SELECT clock_timestamp()")
                .query((rs, rowNum) -> rs.getObject(1, OffsetDateTime.class))
                .single();
        return ts.toInstant();
    }

    public long findOldestExpiredActiveLagSeconds(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long lag = jdbcClient
                .sql("""
                        SELECT COALESCE(
                            GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (clock_timestamp() - MIN(expires_at)))))::bigint,
                            0
                        )
                        FROM public.stock_reservation_groups
                        WHERE tenant_id = :tenantId
                          AND status = 'ACTIVE'
                          AND expires_at <= clock_timestamp()
                        """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> rs.getLong(1))
                .single();
        return lag == null ? 0L : lag;
    }

    public List<ReservationReconciliationRow> fetchReservationReconciliationSnapshot(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT ii.id AS inventory_id,
                               ii.variant_id,
                               ii.location_id,
                               ii.reserved AS persisted_reserved,
                               COALESCE(SUM(sr.quantity) FILTER (WHERE sr.status = 'ACTIVE'), 0) AS active_reserved_sum
                        FROM public.inventory_items ii
                        LEFT JOIN public.stock_reservations sr
                          ON sr.tenant_id = ii.tenant_id AND sr.inventory_id = ii.id
                        WHERE ii.tenant_id = :tenantId
                        GROUP BY ii.id, ii.variant_id, ii.location_id, ii.reserved
                        ORDER BY ii.id ASC
                        """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> new ReservationReconciliationRow(
                        rs.getObject("inventory_id", UUID.class),
                        rs.getObject("variant_id", UUID.class),
                        rs.getObject("location_id", UUID.class),
                        rs.getInt("persisted_reserved"),
                        rs.getLong("active_reserved_sum")))
                .list();
    }

    public int countGroupConsistencyErrors(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer count = jdbcClient
                .sql("""
                        SELECT (
                            SELECT COUNT(*)
                            FROM public.stock_reservation_groups g
                            WHERE g.tenant_id = :tenantId
                              AND (
                                  NOT EXISTS (
                                      SELECT 1
                                      FROM public.stock_reservations sr
                                      WHERE sr.tenant_id = g.tenant_id AND sr.reservation_id = g.id
                                  )
                                  OR EXISTS (
                                      SELECT 1
                                      FROM public.stock_reservations sr
                                      WHERE sr.tenant_id = g.tenant_id
                                        AND sr.reservation_id = g.id
                                        AND (sr.status <> g.status OR sr.expires_at <> g.expires_at)
                                  )
                              )
                        )::int
                        """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> rs.getInt(1))
                .single();
        return count == null ? 0 : count;
    }

    private StockReservationGroup mapGroup(ResultSet rs, int rowNum) throws SQLException {
        OffsetDateTime resolvedAt = rs.getObject("resolved_at", OffsetDateTime.class);
        return new StockReservationGroup(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("operation_key"),
                rs.getString("request_hash"),
                rs.getObject("order_id", UUID.class),
                ReservationStatus.valueOf(rs.getString("status")),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                resolvedAt == null ? null : resolvedAt.toInstant(),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private StockReservation mapLine(ResultSet rs, int rowNum) throws SQLException {
        return new StockReservation(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("reservation_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("order_item_id", UUID.class),
                rs.getObject("order_item_addon_id", UUID.class),
                rs.getObject("inventory_id", UUID.class),
                rs.getInt("quantity"),
                ReservationStatus.valueOf(rs.getString("status")),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getString("operation_key"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private ReservationLineView mapLineView(ResultSet rs, int rowNum) throws SQLException {
        return new ReservationLineView(
                mapLine(rs, rowNum), rs.getObject("variant_id", UUID.class), rs.getObject("location_id", UUID.class));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
