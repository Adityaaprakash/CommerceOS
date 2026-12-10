package com.commerceos.inventory.internal.persistence;

import com.commerceos.inventory.domain.StockMovement;
import com.commerceos.inventory.domain.StockMovementDelta;
import com.commerceos.inventory.domain.StockMovementType;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only JDBC repository for {@code stock_movements}. Exposes strictly insert and query
 * operations aligned with {@code app_runtime} database privileges ({@code SELECT, INSERT} only).
 */
@Repository
public class StockMovementJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public StockMovementJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record ReconciliationSnapshotRow(
            UUID inventoryId,
            UUID variantId,
            UUID locationId,
            int persistedOnHand,
            int persistedReserved,
            int persistedAllocated,
            int persistedQuarantine,
            long ledgerOnHand,
            long ledgerReserved,
            long ledgerAllocated,
            long ledgerQuarantine,
            int movementCount,
            boolean hasInitMovement) {}

    public void insert(StockMovement movement) {
        tenantTxExecutor.bindCurrentTransactionToTenant(movement.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.stock_movements (
                            id, tenant_id, inventory_id, type, delta_on_hand, delta_reserved,
                            delta_allocated, delta_quarantine, resulting_on_hand, resulting_reserved,
                            resulting_allocated, resulting_quarantine, reference_type, reference_id,
                            actor_type, actor_id, operation_key, reason, occurred_at
                        ) VALUES (
                            :id, :tenantId, :inventoryId, :type, :deltaOnHand, :deltaReserved,
                            :deltaAllocated, :deltaQuarantine, :resultingOnHand, :resultingReserved,
                            :resultingAllocated, :resultingQuarantine, :referenceType, :referenceId,
                            :actorType, :actorId, :operationKey, :reason, :occurredAt
                        )
                        """)
                .param("id", movement.id())
                .param("tenantId", movement.tenantId())
                .param("inventoryId", movement.inventoryId())
                .param("type", movement.type().name())
                .param("deltaOnHand", movement.delta().deltaOnHand())
                .param("deltaReserved", movement.delta().deltaReserved())
                .param("deltaAllocated", movement.delta().deltaAllocated())
                .param("deltaQuarantine", movement.delta().deltaQuarantine())
                .param("resultingOnHand", movement.resultingOnHand())
                .param("resultingReserved", movement.resultingReserved())
                .param("resultingAllocated", movement.resultingAllocated())
                .param("resultingQuarantine", movement.resultingQuarantine())
                .param("referenceType", movement.referenceType())
                .param("referenceId", movement.referenceId())
                .param("actorType", toPersistedActorType(movement.actorType()))
                .param("actorId", movement.actorId())
                .param("operationKey", movement.operationKey())
                .param("reason", movement.reason())
                .param("occurredAt", toUtcOffset(movement.occurredAt()))
                .update();
    }

    public List<StockMovement> listKeyset(
            UUID tenantId, UUID inventoryId, Instant cursorOccurredAt, UUID cursorId, int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, tenant_id, inventory_id, type, delta_on_hand, delta_reserved,
                       delta_allocated, delta_quarantine, resulting_on_hand, resulting_reserved,
                       resulting_allocated, resulting_quarantine, reference_type, reference_id,
                       actor_type, actor_id, operation_key, reason, occurred_at
                FROM public.stock_movements
                WHERE tenant_id = :tenantId
                  AND inventory_id = :inventoryId
                """);
        if (cursorOccurredAt != null && cursorId != null) {
            sql.append(
                    " AND (occurred_at < :cursorOccurredAt OR (occurred_at = :cursorOccurredAt AND id < :cursorId))");
        }
        sql.append(" ORDER BY occurred_at DESC, id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec =
                jdbcClient.sql(sql.toString()).param("tenantId", tenantId).param("inventoryId", inventoryId);
        if (cursorOccurredAt != null && cursorId != null) {
            spec = spec.param("cursorOccurredAt", toUtcOffset(cursorOccurredAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne).query(this::mapMovement).list();
    }

    public List<ReconciliationSnapshotRow> fetchReconciliationSnapshot(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT ii.id AS inventory_id,
                               ii.variant_id,
                               ii.location_id,
                               ii.on_hand AS persisted_on_hand,
                               ii.reserved AS persisted_reserved,
                               ii.allocated AS persisted_allocated,
                               ii.quarantine AS persisted_quarantine,
                               COALESCE(m.sum_on_hand, 0) AS ledger_on_hand,
                               COALESCE(m.sum_reserved, 0) AS ledger_reserved,
                               COALESCE(m.sum_allocated, 0) AS ledger_allocated,
                               COALESCE(m.sum_quarantine, 0) AS ledger_quarantine,
                               COALESCE(m.mv_count, 0) AS movement_count,
                               COALESCE(m.has_init, false) AS has_init_movement
                        FROM public.inventory_items ii
                        LEFT JOIN (
                            SELECT inventory_id,
                                   SUM(delta_on_hand) AS sum_on_hand,
                                   SUM(delta_reserved) AS sum_reserved,
                                   SUM(delta_allocated) AS sum_allocated,
                                   SUM(delta_quarantine) AS sum_quarantine,
                                   COUNT(*) AS mv_count,
                                   BOOL_OR(type = 'INITIALIZE') AS has_init
                            FROM public.stock_movements
                            WHERE tenant_id = :tenantId
                            GROUP BY inventory_id
                        ) m ON m.inventory_id = ii.id
                        WHERE ii.tenant_id = :tenantId
                        ORDER BY ii.id ASC
                        """)
                .param("tenantId", tenantId)
                .query(this::mapReconciliationRow)
                .list();
    }

    private StockMovement mapMovement(ResultSet rs, int rowNum) throws SQLException {
        return new StockMovement(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("inventory_id", UUID.class),
                StockMovementType.valueOf(rs.getString("type")),
                new StockMovementDelta(
                        rs.getInt("delta_on_hand"),
                        rs.getInt("delta_reserved"),
                        rs.getInt("delta_allocated"),
                        rs.getInt("delta_quarantine")),
                rs.getInt("resulting_on_hand"),
                rs.getInt("resulting_reserved"),
                rs.getInt("resulting_allocated"),
                rs.getInt("resulting_quarantine"),
                rs.getString("reference_type"),
                rs.getObject("reference_id", UUID.class),
                fromPersistedActorType(rs.getString("actor_type")),
                rs.getString("actor_id"),
                rs.getString("operation_key"),
                rs.getString("reason"),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant());
    }

    private ReconciliationSnapshotRow mapReconciliationRow(ResultSet rs, int rowNum) throws SQLException {
        return new ReconciliationSnapshotRow(
                rs.getObject("inventory_id", UUID.class),
                rs.getObject("variant_id", UUID.class),
                rs.getObject("location_id", UUID.class),
                rs.getInt("persisted_on_hand"),
                rs.getInt("persisted_reserved"),
                rs.getInt("persisted_allocated"),
                rs.getInt("persisted_quarantine"),
                rs.getLong("ledger_on_hand"),
                rs.getLong("ledger_reserved"),
                rs.getLong("ledger_allocated"),
                rs.getLong("ledger_quarantine"),
                rs.getInt("movement_count"),
                rs.getBoolean("has_init_movement"));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static String toPersistedActorType(ActorType actorType) {
        return switch (actorType) {
            case SHOPPER -> "SHOPPER_USER";
            case MERCHANT_USER, PLATFORM_USER, SYSTEM -> actorType.name();
            case WEBHOOK, ANONYMOUS -> "SYSTEM";
        };
    }

    private static ActorType fromPersistedActorType(String persistedActorType) {
        return switch (persistedActorType) {
            case "SHOPPER_USER" -> ActorType.SHOPPER;
            case "WORKER" -> ActorType.SYSTEM;
            default -> ActorType.valueOf(persistedActorType);
        };
    }
}
