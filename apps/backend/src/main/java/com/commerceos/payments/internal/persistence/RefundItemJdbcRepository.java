package com.commerceos.payments.internal.persistence;

import com.commerceos.payments.domain.RefundItem;
import com.commerceos.payments.domain.RefundItemComponentType;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only JDBC repository for {@code public.refund_items} under {@code FORCE ROW LEVEL SECURITY},
 * providing cumulative item quantity and component-level monetary totals against non-failed refunds.
 */
@Repository
public class RefundItemJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public RefundItemJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insertAll(List<RefundItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        UUID tenantId = items.getFirst().tenantId();
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        for (RefundItem item : items) {
            jdbcClient
                    .sql("""
                            INSERT INTO public.refund_items (
                                id, tenant_id, refund_id, order_id, order_item_id, return_item_id,
                                return_resolution_obligation_id, component_type, quantity, amount_paise, created_at
                            ) VALUES (
                                :id, :tenantId, :refundId, :orderId, :orderItemId, :returnItemId,
                                :obligationId, :componentType, :quantity, :amountPaise, :createdAt
                            )
                            """)
                    .param("id", item.id())
                    .param("tenantId", item.tenantId())
                    .param("refundId", item.refundId())
                    .param("orderId", item.orderId())
                    .param("orderItemId", item.orderItemId())
                    .param("returnItemId", item.returnItemId())
                    .param("obligationId", item.returnResolutionObligationId())
                    .param("componentType", item.componentType().name())
                    .param("quantity", item.quantity())
                    .param("amountPaise", item.amountPaise())
                    .param("createdAt", item.createdAt().atOffset(ZoneOffset.UTC))
                    .update();
        }
    }

    public List<RefundItem> findByRefundId(UUID tenantId, UUID refundId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, refund_id, order_id, order_item_id, return_item_id,
                               return_resolution_obligation_id, component_type, quantity, amount_paise, created_at
                        FROM public.refund_items
                        WHERE tenant_id = :tenantId AND refund_id = :refundId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("refundId", refundId)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public List<RefundItem> findByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, refund_id, order_id, order_item_id, return_item_id,
                               return_resolution_obligation_id, component_type, quantity, amount_paise, created_at
                        FROM public.refund_items
                        WHERE tenant_id = :tenantId AND order_id = :orderId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public Map<UUID, CommittedItemTotals> sumCommittedByOrderItemId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Map<UUID, CommittedItemTotals> totals = new HashMap<>();
        jdbcClient
                .sql("""
                        SELECT ri.order_item_id,
                               COALESCE(SUM(ri.quantity), 0)::int AS total_qty,
                               COALESCE(SUM(ri.amount_paise), 0)::bigint AS total_amount
                        FROM public.refund_items ri
                        JOIN public.refunds r ON r.tenant_id = ri.tenant_id AND r.id = ri.refund_id
                        WHERE ri.tenant_id = :tenantId
                          AND ri.order_id = :orderId
                          AND ri.component_type = 'ITEM'
                          AND ri.order_item_id IS NOT NULL
                          AND (r.status IN ('REQUESTED', 'SUBMITTED', 'SUCCEEDED')
                               OR r.outcome_uncertainty <> 'NONE')
                        GROUP BY ri.order_item_id
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(rs -> {
                    totals.put(
                            rs.getObject("order_item_id", UUID.class),
                            new CommittedItemTotals(rs.getInt("total_qty"), rs.getLong("total_amount")));
                });
        return totals;
    }

    public Map<RefundItemComponentType, Long> sumCommittedAncillaryByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Map<RefundItemComponentType, Long> totals = new HashMap<>();
        jdbcClient
                .sql("""
                        SELECT ri.component_type,
                               COALESCE(SUM(ri.amount_paise), 0)::bigint AS total_amount
                        FROM public.refund_items ri
                        JOIN public.refunds r ON r.tenant_id = ri.tenant_id AND r.id = ri.refund_id
                        WHERE ri.tenant_id = :tenantId
                          AND ri.order_id = :orderId
                          AND ri.component_type IN ('SHIPPING', 'COD_FEE', 'ORDER_ADJUSTMENT')
                          AND (r.status IN ('REQUESTED', 'SUBMITTED', 'SUCCEEDED')
                               OR r.outcome_uncertainty <> 'NONE')
                        GROUP BY ri.component_type
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(rs -> {
                    totals.put(
                            RefundItemComponentType.valueOf(rs.getString("component_type")),
                            rs.getLong("total_amount"));
                });
        return totals;
    }

    public record CommittedItemTotals(int quantity, long amountPaise) {}

    private static RefundItem mapRow(ResultSet rs) throws SQLException {
        return new RefundItem(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("refund_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("order_item_id", UUID.class),
                rs.getObject("return_item_id", UUID.class),
                rs.getObject("return_resolution_obligation_id", UUID.class),
                RefundItemComponentType.valueOf(rs.getString("component_type")),
                rs.getInt("quantity"),
                rs.getLong("amount_paise"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
