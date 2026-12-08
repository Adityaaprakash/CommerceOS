package com.commerceos.payments.internal.persistence;

import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundStatus;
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
 * Parameterized JDBC repository for durable {@code public.refunds} financial obligations created
 * atomically on unrecoverable late captures, duplicate excess captures, and capture anomalies
 * for Phase 6C.5 execution.
 */
@Repository
public class RefundRecordJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, order_id, payment_transaction_id, connection_id, provider_payment_id,
            refund_channel, operation_key, provider_refund_id, amount_paise, currency, status,
            reason_code, reason, initiated_by, attempts, max_attempts, next_retry_at,
            lease_owner, lease_generation, lease_until, last_error, resolved_at,
            version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public RefundRecordJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record InsertOutcome(boolean inserted, RefundRecord refund) {}

    public InsertOutcome insertIfAbsent(RefundRecord refund) {
        Objects.requireNonNull(refund, "refund must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(refund.tenantId());
        Optional<RefundRecord> inserted = jdbcClient
                .sql("""
                        INSERT INTO public.refunds (
                            id, tenant_id, order_id, payment_transaction_id, connection_id,
                            provider_payment_id, refund_channel, operation_key, provider_refund_id,
                            amount_paise, currency, status, reason_code, reason, initiated_by,
                            attempts, max_attempts, next_retry_at, lease_owner, lease_generation,
                            lease_until, last_error, resolved_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :orderId, :paymentTransactionId, :connectionId,
                            :providerPaymentId, :refundChannel, :operationKey, :providerRefundId,
                            :amountPaise, :currency, :status, :reasonCode, :reason, :initiatedBy,
                            :attempts, :maxAttempts, :nextRetryAt, :leaseOwner, :leaseGen,
                            :leaseUntil, :lastError, :resolvedAt, :version, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, operation_key) DO NOTHING
                        RETURNING
                        """ + COLUMNS)
                .param("id", refund.id())
                .param("tenantId", refund.tenantId())
                .param("orderId", refund.orderId())
                .param("paymentTransactionId", refund.paymentTransactionId())
                .param("connectionId", refund.connectionId())
                .param("providerPaymentId", refund.providerPaymentId())
                .param("refundChannel", refund.refundChannel().name())
                .param("operationKey", refund.operationKey())
                .param("providerRefundId", refund.providerRefundId())
                .param("amountPaise", refund.amountPaise())
                .param("currency", refund.currency())
                .param("status", refund.status().name())
                .param("reasonCode", refund.reasonCode())
                .param("reason", refund.reason())
                .param("initiatedBy", refund.initiatedBy())
                .param("attempts", refund.attempts())
                .param("maxAttempts", refund.maxAttempts())
                .param("nextRetryAt", toUtcOffset(refund.nextRetryAt()))
                .param("leaseOwner", refund.leaseOwner())
                .param("leaseGen", refund.leaseGeneration())
                .param("leaseUntil", toUtcOffset(refund.leaseUntil()))
                .param("lastError", refund.lastError())
                .param("resolvedAt", toUtcOffset(refund.resolvedAt()))
                .param("version", refund.version())
                .param("createdAt", toUtcOffset(refund.createdAt()))
                .param("updatedAt", toUtcOffset(refund.updatedAt()))
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
        if (inserted.isPresent()) {
            return new InsertOutcome(true, inserted.get());
        }
        RefundRecord existing = findByOperationKey(refund.tenantId(), refund.operationKey())
                .orElseThrow(() -> new IllegalStateException("Concurrent refund obligation row missing"));
        return new InsertOutcome(false, existing);
    }

    public Optional<RefundRecord> findByOperationKey(UUID tenantId, String operationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND operation_key = :operationKey
                        """)
                .param("tenantId", tenantId)
                .param("operationKey", operationKey)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public List<RefundRecord> findByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                        ORDER BY created_at DESC, id DESC
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    private static RefundRecord mapRow(ResultSet rs) throws SQLException {
        return new RefundRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("payment_transaction_id", UUID.class),
                rs.getObject("connection_id", UUID.class),
                rs.getString("provider_payment_id"),
                RefundChannel.valueOf(rs.getString("refund_channel")),
                rs.getString("operation_key"),
                rs.getString("provider_refund_id"),
                rs.getLong("amount_paise"),
                rs.getString("currency"),
                RefundStatus.valueOf(rs.getString("status")),
                rs.getString("reason_code"),
                rs.getString("reason"),
                rs.getString("initiated_by"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                toInstant(rs.getObject("next_retry_at", OffsetDateTime.class)),
                rs.getString("lease_owner"),
                rs.getLong("lease_generation"),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                rs.getString("last_error"),
                toInstant(rs.getObject("resolved_at", OffsetDateTime.class)),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
