package com.commerceos.inventory.internal.persistence;

import com.commerceos.inventory.domain.InventoryBalance;
import com.commerceos.inventory.domain.InventoryItem;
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
 * JDBC repository for tenant-scoped {@code inventory_items} protected by PostgreSQL {@code FORCE RLS}.
 */
@Repository
public class InventoryItemJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public InventoryItemJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record InventoryItemWithLocation(
            InventoryItem item, String locationCode, String locationName, boolean locationActive) {}

    public Optional<InventoryItem> insertIfAbsent(InventoryItem item) {
        tenantTxExecutor.bindCurrentTransactionToTenant(item.tenantId());
        return jdbcClient
                .sql("""
                        INSERT INTO public.inventory_items (
                            id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                            quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :variantId, :locationId, :onHand, :reserved, :allocated,
                            :quarantine, :threshold, :lowStockAlertActive, :version, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, variant_id, location_id) DO NOTHING
                        RETURNING id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                                  quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                        """)
                .param("id", item.id())
                .param("tenantId", item.tenantId())
                .param("variantId", item.variantId())
                .param("locationId", item.locationId())
                .param("onHand", item.balance().onHand())
                .param("reserved", item.balance().reserved())
                .param("allocated", item.balance().allocated())
                .param("quarantine", item.balance().quarantine())
                .param("threshold", item.balance().threshold())
                .param("lowStockAlertActive", item.lowStockAlertActive())
                .param("version", item.version())
                .param("createdAt", toUtcOffset(item.createdAt()))
                .param("updatedAt", toUtcOffset(item.updatedAt()))
                .query(this::mapItem)
                .optional();
    }

    public Optional<InventoryItem> findById(UUID tenantId, UUID inventoryId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                               quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                        FROM public.inventory_items
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", inventoryId)
                .query(this::mapItem)
                .optional();
    }

    public Optional<InventoryItemWithLocation> findViewById(UUID tenantId, UUID inventoryId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT ii.id, ii.tenant_id, ii.variant_id, ii.location_id, ii.on_hand, ii.reserved,
                               ii.allocated, ii.quarantine, ii.threshold, ii.low_stock_alert_active,
                               ii.version, ii.created_at, ii.updated_at,
                               sl.code AS location_code, sl.name AS location_name, sl.active AS location_active
                        FROM public.inventory_items ii
                        JOIN public.stock_locations sl
                          ON sl.tenant_id = ii.tenant_id AND sl.id = ii.location_id
                        WHERE ii.tenant_id = :tenantId AND ii.id = :id
                        """)
                .param("tenantId", tenantId)
                .param("id", inventoryId)
                .query(this::mapItemWithLocation)
                .optional();
    }

    public Optional<InventoryItem> findByVariantAndLocation(UUID tenantId, UUID variantId, UUID locationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                               quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                        FROM public.inventory_items
                        WHERE tenant_id = :tenantId AND variant_id = :variantId AND location_id = :locationId
                        """)
                .param("tenantId", tenantId)
                .param("variantId", variantId)
                .param("locationId", locationId)
                .query(this::mapItem)
                .optional();
    }

    public List<InventoryItem> findByVariantIdsAndLocation(UUID tenantId, List<UUID> variantIds, UUID locationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (variantIds == null || variantIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                               quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                        FROM public.inventory_items
                        WHERE tenant_id = :tenantId AND location_id = :locationId AND variant_id IN (:variantIds)
                        """)
                .param("tenantId", tenantId)
                .param("locationId", locationId)
                .param("variantIds", variantIds)
                .query(this::mapItem)
                .list();
    }

    public Optional<InventoryItemWithLocation> findActiveByVariant(UUID tenantId, UUID variantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT ii.id, ii.tenant_id, ii.variant_id, ii.location_id, ii.on_hand, ii.reserved,
                               ii.allocated, ii.quarantine, ii.threshold, ii.low_stock_alert_active,
                               ii.version, ii.created_at, ii.updated_at,
                               sl.code AS location_code, sl.name AS location_name, sl.active AS location_active
                        FROM public.inventory_items ii
                        JOIN public.stock_locations sl
                          ON sl.tenant_id = ii.tenant_id AND sl.id = ii.location_id
                        WHERE ii.tenant_id = :tenantId AND ii.variant_id = :variantId AND sl.active = true
                        """)
                .param("tenantId", tenantId)
                .param("variantId", variantId)
                .query(this::mapItemWithLocation)
                .optional();
    }

    public List<InventoryItemWithLocation> findActiveByVariantIds(UUID tenantId, List<UUID> variantIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (variantIds == null || variantIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT ii.id, ii.tenant_id, ii.variant_id, ii.location_id, ii.on_hand, ii.reserved,
                               ii.allocated, ii.quarantine, ii.threshold, ii.low_stock_alert_active,
                               ii.version, ii.created_at, ii.updated_at,
                               sl.code AS location_code, sl.name AS location_name, sl.active AS location_active
                        FROM public.inventory_items ii
                        JOIN public.stock_locations sl
                          ON sl.tenant_id = ii.tenant_id AND sl.id = ii.location_id
                        WHERE ii.tenant_id = :tenantId AND sl.active = true AND ii.variant_id IN (:variantIds)
                        """)
                .param("tenantId", tenantId)
                .param("variantIds", variantIds)
                .query(this::mapItemWithLocation)
                .list();
    }

    /**
     * Acquires deterministic ascending row locks for single or multi-item atomic stock updates
     * (aligned with Phase 4B BR-INV-02 lock ordering).
     */
    public List<InventoryItem> lockByIdsAscending(UUID tenantId, List<UUID> sortedIds) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        if (sortedIds == null || sortedIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, variant_id, location_id, on_hand, reserved, allocated,
                               quarantine, threshold, low_stock_alert_active, version, created_at, updated_at
                        FROM public.inventory_items
                        WHERE tenant_id = :tenantId AND id IN (:ids)
                        ORDER BY id ASC
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("ids", sortedIds)
                .query(this::mapItem)
                .list();
    }

    public List<InventoryItemWithLocation> listKeyset(
            UUID tenantId,
            UUID locationIdFilter,
            UUID variantIdFilter,
            Boolean lowStockFilter,
            Instant cursorCreatedAt,
            UUID cursorId,
            int limitPlusOne) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT ii.id, ii.tenant_id, ii.variant_id, ii.location_id, ii.on_hand, ii.reserved,
                       ii.allocated, ii.quarantine, ii.threshold, ii.low_stock_alert_active,
                       ii.version, ii.created_at, ii.updated_at,
                       sl.code AS location_code, sl.name AS location_name, sl.active AS location_active
                FROM public.inventory_items ii
                JOIN public.stock_locations sl
                  ON sl.tenant_id = ii.tenant_id AND sl.id = ii.location_id
                WHERE ii.tenant_id = :tenantId
                """);
        if (locationIdFilter != null) {
            sql.append(" AND ii.location_id = :locationId");
        }
        if (variantIdFilter != null) {
            sql.append(" AND ii.variant_id = :variantId");
        }
        if (Boolean.TRUE.equals(lowStockFilter)) {
            sql.append(
                    " AND (ii.on_hand::bigint - ii.reserved::bigint - ii.allocated::bigint) <= ii.threshold::bigint");
        } else if (Boolean.FALSE.equals(lowStockFilter)) {
            sql.append(" AND (ii.on_hand::bigint - ii.reserved::bigint - ii.allocated::bigint) > ii.threshold::bigint");
        }
        if (cursorCreatedAt != null && cursorId != null) {
            sql.append(
                    " AND (ii.created_at < :cursorCreatedAt OR (ii.created_at = :cursorCreatedAt AND ii.id < :cursorId))");
        }
        sql.append(" ORDER BY ii.created_at DESC, ii.id DESC LIMIT :limit");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString()).param("tenantId", tenantId);
        if (locationIdFilter != null) {
            spec = spec.param("locationId", locationIdFilter);
        }
        if (variantIdFilter != null) {
            spec = spec.param("variantId", variantIdFilter);
        }
        if (cursorCreatedAt != null && cursorId != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursorCreatedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limitPlusOne)
                .query(this::mapItemWithLocation)
                .list();
    }

    public List<InventoryItemWithLocation> listForExportSnapshot(
            UUID tenantId,
            UUID locationIdFilter,
            Boolean lowStockFilter,
            Instant snapshotAt,
            Instant cursorCreatedAt,
            UUID cursorId,
            int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        StringBuilder sql = new StringBuilder("""
                SELECT ii.id, ii.tenant_id, ii.variant_id, ii.location_id, ii.on_hand, ii.reserved,
                       ii.allocated, ii.quarantine, ii.threshold, ii.low_stock_alert_active,
                       ii.version, ii.created_at, ii.updated_at,
                       sl.code AS location_code, sl.name AS location_name, sl.active AS location_active
                FROM public.inventory_items ii
                JOIN public.stock_locations sl
                  ON sl.tenant_id = ii.tenant_id AND sl.id = ii.location_id
                WHERE ii.tenant_id = :tenantId
                  AND ii.created_at <= :snapshotAt
                """);
        if (locationIdFilter != null) {
            sql.append(" AND ii.location_id = :locationId");
        }
        if (Boolean.TRUE.equals(lowStockFilter)) {
            sql.append(
                    " AND (ii.on_hand::bigint - ii.reserved::bigint - ii.allocated::bigint) <= ii.threshold::bigint");
        } else if (Boolean.FALSE.equals(lowStockFilter)) {
            sql.append(" AND (ii.on_hand::bigint - ii.reserved::bigint - ii.allocated::bigint) > ii.threshold::bigint");
        }
        if (cursorCreatedAt != null && cursorId != null) {
            sql.append(
                    " AND (ii.created_at > :cursorCreatedAt OR (ii.created_at = :cursorCreatedAt AND ii.id > :cursorId))");
        }
        sql.append(" ORDER BY ii.created_at ASC, ii.id ASC LIMIT :limit");

        JdbcClient.StatementSpec spec =
                jdbcClient.sql(sql.toString()).param("tenantId", tenantId).param("snapshotAt", toUtcOffset(snapshotAt));
        if (locationIdFilter != null) {
            spec = spec.param("locationId", locationIdFilter);
        }
        if (cursorCreatedAt != null && cursorId != null) {
            spec = spec.param("cursorCreatedAt", toUtcOffset(cursorCreatedAt)).param("cursorId", cursorId);
        }
        return spec.param("limit", limit).query(this::mapItemWithLocation).list();
    }

    public int applyBalanceUpdate(
            UUID tenantId,
            UUID inventoryId,
            long expectedVersion,
            InventoryBalance nextBalance,
            boolean lowStockAlertActive,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.inventory_items
                        SET on_hand = :onHand,
                            reserved = :reserved,
                            allocated = :allocated,
                            quarantine = :quarantine,
                            threshold = :threshold,
                            low_stock_alert_active = :lowStockAlertActive,
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                          AND :onHand >= 0
                          AND :reserved >= 0
                          AND :allocated >= 0
                          AND :quarantine >= 0
                          AND CAST(:onHand AS bigint) >= CAST(:reserved AS bigint) + CAST(:allocated AS bigint)
                        """)
                .param("tenantId", tenantId)
                .param("id", inventoryId)
                .param("expectedVersion", expectedVersion)
                .param("onHand", nextBalance.onHand())
                .param("reserved", nextBalance.reserved())
                .param("allocated", nextBalance.allocated())
                .param("quarantine", nextBalance.quarantine())
                .param("threshold", nextBalance.threshold())
                .param("lowStockAlertActive", lowStockAlertActive)
                .param("updatedAt", toUtcOffset(now))
                .update();
    }

    private InventoryItem mapItem(ResultSet rs, int rowNum) throws SQLException {
        return new InventoryItem(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("variant_id", UUID.class),
                rs.getObject("location_id", UUID.class),
                new InventoryBalance(
                        rs.getInt("on_hand"),
                        rs.getInt("reserved"),
                        rs.getInt("allocated"),
                        rs.getInt("quarantine"),
                        rs.getInt("threshold")),
                rs.getBoolean("low_stock_alert_active"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private InventoryItemWithLocation mapItemWithLocation(ResultSet rs, int rowNum) throws SQLException {
        return new InventoryItemWithLocation(
                mapItem(rs, rowNum),
                rs.getString("location_code"),
                rs.getString("location_name"),
                rs.getBoolean("location_active"));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
