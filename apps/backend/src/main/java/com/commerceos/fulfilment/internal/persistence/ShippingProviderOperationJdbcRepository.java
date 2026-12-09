package com.commerceos.fulfilment.internal.persistence;

import com.commerceos.fulfilment.application.MerchantShippingConnectionService.ShippingOperationBlocker;
import com.commerceos.fulfilment.domain.ShippingMode;
import com.commerceos.fulfilment.domain.ShippingOperationState;
import com.commerceos.fulfilment.domain.ShippingOperationType;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.domain.ShippingProviderOperation;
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
 * Parameterized JDBC repository for {@code public.shipping_provider_operations}, managing durable
 * execution leases, concurrency fences, and timeout-ambiguity recovery state under {@code FORCE RLS}.
 */
@Repository
public class ShippingProviderOperationJdbcRepository implements ShippingOperationBlocker {

    private static final String COLUMNS = """
            id, tenant_id, shipment_id, connection_id, credential_version, provider, mode,
            operation_type, local_operation_key, request_hash, state, lease_owner,
            lease_generation, lease_until, provider_order_id, provider_shipment_id,
            awb_code, reconcile_attempts, safe_error_code, safe_error_summary,
            version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public ShippingProviderOperationJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insert(ShippingProviderOperation op) {
        Objects.requireNonNull(op, "operation must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(op.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.shipping_provider_operations (
                            id, tenant_id, shipment_id, connection_id, credential_version, provider, mode,
                            operation_type, local_operation_key, request_hash, state, lease_owner,
                            lease_generation, lease_until, provider_order_id, provider_shipment_id,
                            awb_code, reconcile_attempts, safe_error_code, safe_error_summary,
                            version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :shipmentId, :connectionId, :credentialVersion, :provider, :mode,
                            :operationType, :localOperationKey, :requestHash, :state, :leaseOwner,
                            :leaseGeneration, :leaseUntil, :providerOrderId, :providerShipmentId,
                            :awbCode, :reconcileAttempts, :safeErrorCode, :safeErrorSummary,
                            :version, :createdAt, :updatedAt
                        )
                        """)
                .param("id", op.id())
                .param("tenantId", op.tenantId())
                .param("shipmentId", op.shipmentId())
                .param("connectionId", op.connectionId())
                .param("credentialVersion", op.credentialVersion())
                .param("provider", op.provider().name())
                .param("mode", op.mode().name())
                .param("operationType", op.operationType().name())
                .param("localOperationKey", op.localOperationKey())
                .param("requestHash", op.requestHash())
                .param("state", op.state().name())
                .param("leaseOwner", op.leaseOwner())
                .param("leaseGeneration", op.leaseGeneration())
                .param("leaseUntil", utc(op.leaseUntil()))
                .param("providerOrderId", op.providerOrderId())
                .param("providerShipmentId", op.providerShipmentId())
                .param("awbCode", op.awbCode())
                .param("reconcileAttempts", op.reconcileAttempts())
                .param("safeErrorCode", op.safeErrorCode())
                .param("safeErrorSummary", op.safeErrorSummary())
                .param("version", op.version())
                .param("createdAt", utc(op.createdAt()))
                .param("updatedAt", utc(op.updatedAt()))
                .update();
    }

    public List<ShippingProviderOperation> findByShipmentId(UUID tenantId, UUID shipmentId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.shipping_provider_operations WHERE tenant_id = :tenantId AND shipment_id = :shipmentId"
                        + " ORDER BY created_at DESC, id DESC")
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .query(this::mapRow)
                .list();
    }

    public Optional<ShippingProviderOperation> lockByIdForUpdate(UUID tenantId, UUID operationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql(
                        "SELECT " + COLUMNS
                                + " FROM public.shipping_provider_operations WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", operationId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<ShippingProviderOperation> findActiveOrAmbiguous(
            UUID tenantId, UUID shipmentId, ShippingOperationType type) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.shipping_provider_operations"
                        + " WHERE tenant_id = :tenantId AND shipment_id = :shipmentId AND operation_type = :type"
                        + " AND state IN ('INITIATING', 'TIMEOUT_AMBIGUOUS')"
                        + " FOR UPDATE")
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .param("type", type.name())
                .query(this::mapRow)
                .optional();
    }

    public boolean hasUnresolvedOperationsForShipment(UUID tenantId, UUID shipmentId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1 FROM public.shipping_provider_operations
                            WHERE tenant_id = :tenantId
                              AND shipment_id = :shipmentId
                              AND state IN ('INITIATING', 'TIMEOUT_AMBIGUOUS')
                        )
                        """)
                .param("tenantId", tenantId)
                .param("shipmentId", shipmentId)
                .query(Boolean.class)
                .single();
    }

    @Override
    public boolean hasUnresolvedOperationsForConnection(UUID tenantId, UUID connectionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1 FROM public.shipping_provider_operations
                            WHERE tenant_id = :tenantId
                              AND connection_id = :connectionId
                              AND state IN ('INITIATING', 'TIMEOUT_AMBIGUOUS')
                        )
                        """)
                .param("tenantId", tenantId)
                .param("connectionId", connectionId)
                .query(Boolean.class)
                .single();
    }

    public int renewLeaseForRecovery(
            UUID tenantId,
            UUID operationId,
            long expectedVersion,
            String leaseOwner,
            long nextGeneration,
            Instant nextLeaseUntil,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipping_provider_operations
                        SET state = 'INITIATING',
                            lease_owner = :leaseOwner,
                            lease_generation = :leaseGen,
                            lease_until = :leaseUntil,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("leaseOwner", leaseOwner)
                .param("leaseGen", nextGeneration)
                .param("leaseUntil", utc(nextLeaseUntil))
                .param("now", utc(now))
                .param("tenantId", tenantId)
                .param("id", operationId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public int completeWithFence(
            UUID tenantId,
            UUID operationId,
            long expectedLeaseGeneration,
            ShippingOperationState newState,
            String providerOrderId,
            String providerShipmentId,
            String awbCode,
            int reconcileAttempts,
            String safeErrorCode,
            String safeErrorSummary,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.shipping_provider_operations
                        SET state = :newState,
                            lease_owner = NULL,
                            lease_until = NULL,
                            provider_order_id = COALESCE(:providerOrderId, provider_order_id),
                            provider_shipment_id = COALESCE(:providerShipmentId, provider_shipment_id),
                            awb_code = COALESCE(:awbCode, awb_code),
                            reconcile_attempts = :reconcileAttempts,
                            safe_error_code = :safeErrorCode,
                            safe_error_summary = :safeErrorSummary,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND lease_generation = :expectedLeaseGeneration
                          AND state = 'INITIATING'
                        """)
                .param("newState", newState.name())
                .param("providerOrderId", providerOrderId)
                .param("providerShipmentId", providerShipmentId)
                .param("awbCode", awbCode)
                .param("reconcileAttempts", reconcileAttempts)
                .param("safeErrorCode", safeErrorCode)
                .param("safeErrorSummary", safeErrorSummary)
                .param("now", utc(now))
                .param("tenantId", tenantId)
                .param("id", operationId)
                .param("expectedLeaseGeneration", expectedLeaseGeneration)
                .update();
    }

    public List<ShippingProviderOperation> findDueCreateReconciliationOps(
            UUID tenantId, Instant dbNow, int maxAttempts, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.shipping_provider_operations"
                        + " WHERE tenant_id = :tenantId"
                        + " AND operation_type = 'CREATE_ORDER'"
                        + " AND reconcile_attempts < :maxAttempts"
                        + " AND (state = 'TIMEOUT_AMBIGUOUS' OR (state = 'INITIATING' AND lease_until <= :now))"
                        + " ORDER BY updated_at ASC, id ASC"
                        + " LIMIT :limit")
                .param("tenantId", tenantId)
                .param("maxAttempts", maxAttempts)
                .param("now", utc(dbNow))
                .param("limit", limit)
                .query(this::mapRow)
                .list();
    }

    private ShippingProviderOperation mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ShippingProviderOperation(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("shipment_id", UUID.class),
                rs.getObject("connection_id", UUID.class),
                rs.getLong("credential_version"),
                ShippingProvider.valueOf(rs.getString("provider")),
                ShippingMode.valueOf(rs.getString("mode")),
                ShippingOperationType.valueOf(rs.getString("operation_type")),
                rs.getString("local_operation_key"),
                rs.getString("request_hash"),
                ShippingOperationState.valueOf(rs.getString("state")),
                rs.getString("lease_owner"),
                rs.getLong("lease_generation"),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                rs.getString("provider_order_id"),
                rs.getString("provider_shipment_id"),
                rs.getString("awb_code"),
                rs.getInt("reconcile_attempts"),
                rs.getString("safe_error_code"),
                rs.getString("safe_error_summary"),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
