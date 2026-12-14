package com.commerceos.orders.internal.persistence;

import com.commerceos.orders.domain.Exchange;
import com.commerceos.orders.domain.ExchangeStatus;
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

/** Parameterized JDBC repository for {@code public.exchanges}. */
@Repository
public class ExchangeJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, return_request_id, return_item_id, return_resolution_obligation_id,
            original_order_id, original_order_item_id, replacement_order_id,
            source_variant_id, target_variant_id, quantity, status, operation_key, request_hash,
            fallback_reason, requested_by, requested_at, resolved_at, version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ExchangeJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insert(Exchange exchange) {
        tenantTxExecutor.bindCurrentTransactionToTenant(exchange.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.exchanges (
                            id, tenant_id, return_request_id, return_item_id, return_resolution_obligation_id,
                            original_order_id, original_order_item_id, replacement_order_id,
                            source_variant_id, target_variant_id, quantity, status, operation_key, request_hash,
                            fallback_reason, requested_by, requested_at, resolved_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :returnRequestId, :returnItemId, :obligationId,
                            :originalOrderId, :originalOrderItemId, :replacementOrderId,
                            :sourceVariantId, :targetVariantId, :quantity, :status, :operationKey, :requestHash,
                            :fallbackReason, :requestedBy, :requestedAt, :resolvedAt, :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", exchange.id())
                .param("tenantId", exchange.tenantId())
                .param("returnRequestId", exchange.returnRequestId())
                .param("returnItemId", exchange.returnItemId())
                .param("obligationId", exchange.returnResolutionObligationId())
                .param("originalOrderId", exchange.originalOrderId())
                .param("originalOrderItemId", exchange.originalOrderItemId())
                .param("replacementOrderId", exchange.replacementOrderId())
                .param("sourceVariantId", exchange.sourceVariantId())
                .param("targetVariantId", exchange.targetVariantId())
                .param("quantity", exchange.quantity())
                .param("status", exchange.status().name())
                .param("operationKey", exchange.operationKey())
                .param("requestHash", exchange.requestHash())
                .param("fallbackReason", exchange.fallbackReason())
                .param("requestedBy", exchange.requestedBy())
                .param("requestedAt", utc(exchange.requestedAt()))
                .param("resolvedAt", utc(exchange.resolvedAt()))
                .param("version", exchange.version())
                .param("createdAt", utc(exchange.createdAt()))
                .param("updatedAt", utc(exchange.updatedAt()))
                .update();
    }

    public Optional<Exchange> findById(UUID tenantId, UUID exchangeId) {
        return findOne(tenantId, "id = :exchangeId", "exchangeId", exchangeId, "");
    }

    public Optional<Exchange> lockByIdForUpdate(UUID tenantId, UUID exchangeId) {
        return findOne(tenantId, "id = :exchangeId", "exchangeId", exchangeId, " FOR UPDATE");
    }

    public Optional<Exchange> findByOperationKey(UUID tenantId, String operationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.exchanges WHERE tenant_id = :tenantId"
                        + " AND operation_key = :operationKey")
                .param("tenantId", tenantId)
                .param("operationKey", operationKey)
                .query(this::mapExchange)
                .optional();
    }

    public List<Exchange> findByOriginalOrderId(UUID tenantId, UUID originalOrderId) {
        return findMany(tenantId, "original_order_id = :orderId", "orderId", originalOrderId);
    }

    public List<Exchange> findByReturnRequestId(UUID tenantId, UUID returnRequestId) {
        return findMany(tenantId, "return_request_id = :requestId", "requestId", returnRequestId);
    }

    public List<Exchange> findByTenant(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.exchanges WHERE tenant_id = :tenantId ORDER BY created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .query(this::mapExchange)
                .list();
    }

    public int updateStatus(
            UUID tenantId,
            UUID exchangeId,
            long expectedVersion,
            ExchangeStatus expectedStatus,
            ExchangeStatus nextStatus,
            Instant resolvedAt,
            Instant updatedAt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.exchanges
                        SET status = :nextStatus,
                            resolved_at = COALESCE(:resolvedAt, resolved_at),
                            version = version + 1,
                            updated_at = :updatedAt
                        WHERE tenant_id = :tenantId
                          AND id = :exchangeId
                          AND version = :expectedVersion
                          AND status = :expectedStatus
                        """)
                .param("tenantId", tenantId)
                .param("exchangeId", exchangeId)
                .param("expectedVersion", expectedVersion)
                .param("expectedStatus", expectedStatus.name())
                .param("nextStatus", nextStatus.name())
                .param("resolvedAt", utc(resolvedAt))
                .param("updatedAt", utc(updatedAt))
                .update();
    }

    private Optional<Exchange> findOne(
            UUID tenantId, String predicate, String paramName, UUID paramValue, String lock) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.exchanges WHERE tenant_id = :tenantId AND " + predicate + lock)
                .param("tenantId", tenantId)
                .param(paramName, paramValue)
                .query(this::mapExchange)
                .optional();
    }

    private List<Exchange> findMany(UUID tenantId, String predicate, String paramName, UUID paramValue) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.exchanges WHERE tenant_id = :tenantId AND "
                        + predicate
                        + " ORDER BY created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .param(paramName, paramValue)
                .query(this::mapExchange)
                .list();
    }

    private Exchange mapExchange(ResultSet rs, int rowNum) throws SQLException {
        return new Exchange(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("return_request_id", UUID.class),
                rs.getObject("return_item_id", UUID.class),
                rs.getObject("return_resolution_obligation_id", UUID.class),
                rs.getObject("original_order_id", UUID.class),
                rs.getObject("original_order_item_id", UUID.class),
                rs.getObject("replacement_order_id", UUID.class),
                rs.getObject("source_variant_id", UUID.class),
                rs.getObject("target_variant_id", UUID.class),
                rs.getInt("quantity"),
                ExchangeStatus.valueOf(rs.getString("status")),
                rs.getString("operation_key"),
                rs.getString("request_hash"),
                rs.getString("fallback_reason"),
                rs.getString("requested_by"),
                toInstant(rs.getObject("requested_at", OffsetDateTime.class)),
                toInstant(rs.getObject("resolved_at", OffsetDateTime.class)),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
