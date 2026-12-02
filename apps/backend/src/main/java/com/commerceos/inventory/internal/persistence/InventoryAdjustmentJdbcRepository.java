package com.commerceos.inventory.internal.persistence;

import com.commerceos.inventory.domain.InventoryAdjustmentReason;
import com.commerceos.inventory.domain.InventoryAdjustmentRecord;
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
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only JDBC repository for {@code inventory_adjustments} supporting canonical request-hash
 * verification and immutable replay reconstruction under PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class InventoryAdjustmentJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public InventoryAdjustmentJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record AdjustmentReplayView(
            InventoryAdjustmentRecord adjustment, StockMovement movement, UUID variantId, UUID locationId) {}

    public void insert(InventoryAdjustmentRecord record) {
        tenantTxExecutor.bindCurrentTransactionToTenant(record.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.inventory_adjustments (
                            id, tenant_id, inventory_id, movement_id, reason_code, operation_key,
                            request_hash, actor_id, inventory_version_after, threshold_after,
                            low_stock_alert_active, low_stock_alert_triggered, low_stock_event_id, created_at
                        ) VALUES (
                            :id, :tenantId, :inventoryId, :movementId, :reasonCode, :operationKey,
                            :requestHash, :actorId, :inventoryVersionAfter, :thresholdAfter,
                            :lowStockAlertActive, :lowStockAlertTriggered, :lowStockEventId, :createdAt
                        )
                        """)
                .param("id", record.id())
                .param("tenantId", record.tenantId())
                .param("inventoryId", record.inventoryId())
                .param("movementId", record.movementId())
                .param("reasonCode", record.reasonCode().name())
                .param("operationKey", record.operationKey())
                .param("requestHash", record.requestHash())
                .param("actorId", record.actorId())
                .param("inventoryVersionAfter", record.inventoryVersionAfter())
                .param("thresholdAfter", record.thresholdAfter())
                .param("lowStockAlertActive", record.lowStockAlertActive())
                .param("lowStockAlertTriggered", record.lowStockAlertTriggered())
                .param("lowStockEventId", record.lowStockEventId())
                .param("createdAt", toUtcOffset(record.createdAt()))
                .update();
    }

    public Optional<AdjustmentReplayView> findReplayViewByOperationKey(UUID tenantId, String operationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT ia.id AS adj_id,
                               ia.tenant_id AS adj_tenant_id,
                               ia.inventory_id AS adj_inventory_id,
                               ia.movement_id AS adj_movement_id,
                               ia.reason_code AS adj_reason_code,
                               ia.operation_key AS adj_operation_key,
                               ia.request_hash AS adj_request_hash,
                               ia.actor_id AS adj_actor_id,
                               ia.inventory_version_after AS adj_version_after,
                               ia.threshold_after AS adj_threshold_after,
                               ia.low_stock_alert_active AS adj_low_stock_alert_active,
                               ia.low_stock_alert_triggered AS adj_low_stock_alert_triggered,
                               ia.low_stock_event_id AS adj_low_stock_event_id,
                               ia.created_at AS adj_created_at,
                               sm.type AS mov_type,
                               sm.delta_on_hand AS mov_delta_on_hand,
                               sm.delta_reserved AS mov_delta_reserved,
                               sm.delta_allocated AS mov_delta_allocated,
                               sm.delta_quarantine AS mov_delta_quarantine,
                               sm.resulting_on_hand AS mov_res_on_hand,
                               sm.resulting_reserved AS mov_res_reserved,
                               sm.resulting_allocated AS mov_res_allocated,
                               sm.resulting_quarantine AS mov_res_quarantine,
                               sm.reference_type AS mov_ref_type,
                               sm.reference_id AS mov_ref_id,
                               sm.actor_type AS mov_actor_type,
                               sm.actor_id AS mov_actor_id,
                               sm.reason AS mov_reason,
                               sm.occurred_at AS mov_occurred_at,
                               ii.variant_id AS inv_variant_id,
                               ii.location_id AS inv_location_id
                        FROM public.inventory_adjustments ia
                        JOIN public.stock_movements sm
                          ON sm.tenant_id = ia.tenant_id AND sm.id = ia.movement_id
                        JOIN public.inventory_items ii
                          ON ii.tenant_id = ia.tenant_id AND ii.id = ia.inventory_id
                        WHERE ia.tenant_id = :tenantId
                          AND ia.operation_key = :operationKey
                        """)
                .param("tenantId", tenantId)
                .param("operationKey", operationKey)
                .query(this::mapReplayView)
                .optional();
    }

    private AdjustmentReplayView mapReplayView(ResultSet rs, int rowNum) throws SQLException {
        UUID tenantId = rs.getObject("adj_tenant_id", UUID.class);
        UUID inventoryId = rs.getObject("adj_inventory_id", UUID.class);
        UUID movementId = rs.getObject("adj_movement_id", UUID.class);
        String operationKey = rs.getString("adj_operation_key");
        InventoryAdjustmentRecord record = new InventoryAdjustmentRecord(
                rs.getObject("adj_id", UUID.class),
                tenantId,
                inventoryId,
                movementId,
                InventoryAdjustmentReason.valueOf(rs.getString("adj_reason_code")),
                operationKey,
                rs.getString("adj_request_hash"),
                rs.getString("adj_actor_id"),
                rs.getLong("adj_version_after"),
                rs.getInt("adj_threshold_after"),
                rs.getBoolean("adj_low_stock_alert_active"),
                rs.getBoolean("adj_low_stock_alert_triggered"),
                rs.getObject("adj_low_stock_event_id", UUID.class),
                rs.getObject("adj_created_at", OffsetDateTime.class).toInstant());
        StockMovement movement = new StockMovement(
                movementId,
                tenantId,
                inventoryId,
                StockMovementType.valueOf(rs.getString("mov_type")),
                new StockMovementDelta(
                        rs.getInt("mov_delta_on_hand"),
                        rs.getInt("mov_delta_reserved"),
                        rs.getInt("mov_delta_allocated"),
                        rs.getInt("mov_delta_quarantine")),
                rs.getInt("mov_res_on_hand"),
                rs.getInt("mov_res_reserved"),
                rs.getInt("mov_res_allocated"),
                rs.getInt("mov_res_quarantine"),
                rs.getString("mov_ref_type"),
                rs.getObject("mov_ref_id", UUID.class),
                ActorType.valueOf(rs.getString("mov_actor_type")),
                rs.getString("mov_actor_id"),
                operationKey,
                rs.getString("mov_reason"),
                rs.getObject("mov_occurred_at", OffsetDateTime.class).toInstant());
        return new AdjustmentReplayView(
                record,
                movement,
                rs.getObject("inv_variant_id", UUID.class),
                rs.getObject("inv_location_id", UUID.class));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
