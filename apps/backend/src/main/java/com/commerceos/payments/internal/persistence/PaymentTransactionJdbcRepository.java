package com.commerceos.payments.internal.persistence;

import com.commerceos.payments.domain.CommercialProcessingStatus;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentProvider;
import com.commerceos.payments.domain.PaymentTransaction;
import com.commerceos.payments.domain.PaymentTransactionSource;
import com.commerceos.payments.domain.PaymentTransactionType;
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
 * Parameterized JDBC repository for tenant-scoped {@code public.payment_transactions} protected by
 * PostgreSQL {@code FORCE ROW LEVEL SECURITY} and unique single-order funding enforcement.
 */
@Repository
public class PaymentTransactionJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, order_id, attempt_id, connection_id, expected_external_account_id,
            mode, provider, provider_order_id, provider_payment_id, type, amount_paise, currency,
            provider_state, signature_verified, authoritative_source, provider_event_id,
            commercial_status, exception_code, exception_reason, occurred_at, resolved_at,
            lease_owner, lease_generation, lease_until, reconcile_attempts, next_reconcile_at,
            version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public PaymentTransactionJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record InsertOutcome(boolean inserted, PaymentTransaction transaction) {}

    public InsertOutcome insertIfAbsent(PaymentTransaction tx) {
        Objects.requireNonNull(tx, "tx must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tx.tenantId());
        Optional<PaymentTransaction> inserted = jdbcClient
                .sql("""
                        INSERT INTO public.payment_transactions (
                            id, tenant_id, order_id, attempt_id, connection_id,
                            expected_external_account_id, mode, provider, provider_order_id,
                            provider_payment_id, type, amount_paise, currency, provider_state,
                            signature_verified, authoritative_source, provider_event_id,
                            commercial_status, exception_code, exception_reason, occurred_at,
                            resolved_at, lease_owner, lease_generation, lease_until,
                            reconcile_attempts, next_reconcile_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :orderId, :attemptId, :connectionId,
                            :expectedExternalAccountId, :mode, :provider, :providerOrderId,
                            :providerPaymentId, :type, :amountPaise, :currency, :providerState,
                            :signatureVerified, :authoritativeSource, :providerEventId,
                            :commercialStatus, :exceptionCode, :exceptionReason, :occurredAt,
                            :resolvedAt, :leaseOwner, :leaseGen, :leaseUntil,
                            :reconcileAttempts, :nextReconcileAt, :version, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, connection_id, provider_payment_id, type) DO NOTHING
                        RETURNING
                        """ + COLUMNS)
                .param("id", tx.id())
                .param("tenantId", tx.tenantId())
                .param("orderId", tx.orderId())
                .param("attemptId", tx.attemptId())
                .param("connectionId", tx.connectionId())
                .param("expectedExternalAccountId", tx.expectedExternalAccountId())
                .param("mode", tx.mode().name())
                .param("provider", tx.provider().name())
                .param("providerOrderId", tx.providerOrderId())
                .param("providerPaymentId", tx.providerPaymentId())
                .param("type", tx.type().name())
                .param("amountPaise", tx.amountPaise())
                .param("currency", tx.currency())
                .param("providerState", tx.providerState())
                .param("signatureVerified", tx.signatureVerified())
                .param("authoritativeSource", tx.authoritativeSource().name())
                .param("providerEventId", tx.providerEventId())
                .param("commercialStatus", tx.commercialStatus().name())
                .param("exceptionCode", tx.exceptionCode())
                .param("exceptionReason", tx.exceptionReason())
                .param("occurredAt", toUtcOffset(tx.occurredAt()))
                .param("resolvedAt", toUtcOffset(tx.resolvedAt()))
                .param("leaseOwner", tx.leaseOwner())
                .param("leaseGen", tx.leaseGeneration())
                .param("leaseUntil", toUtcOffset(tx.leaseUntil()))
                .param("reconcileAttempts", tx.reconcileAttempts())
                .param("nextReconcileAt", toUtcOffset(tx.nextReconcileAt()))
                .param("version", tx.version())
                .param("createdAt", toUtcOffset(tx.createdAt()))
                .param("updatedAt", toUtcOffset(tx.updatedAt()))
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
        if (inserted.isPresent()) {
            return new InsertOutcome(true, inserted.get());
        }
        PaymentTransaction existing = findByDedupKey(
                        tx.tenantId(), tx.connectionId(), tx.providerPaymentId(), tx.type())
                .orElseThrow(() -> new IllegalStateException("Concurrent payment transaction dedup row missing"));
        return new InsertOutcome(false, existing);
    }

    public Optional<PaymentTransaction> findById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.payment_transactions WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", id)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<PaymentTransaction> lockByIdForUpdate(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.payment_transactions WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", id)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<PaymentTransaction> findByDedupKey(
            UUID tenantId, UUID connectionId, String providerPaymentId, PaymentTransactionType type) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.payment_transactions
                        WHERE tenant_id = :tenantId
                          AND connection_id = :connectionId
                          AND provider_payment_id = :providerPaymentId
                          AND type = :type
                        """)
                .param("tenantId", tenantId)
                .param("connectionId", connectionId)
                .param("providerPaymentId", providerPaymentId)
                .param("type", type.name())
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<PaymentTransaction> findOrderFundingTransaction(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.payment_transactions
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND commercial_status IN ('CONFIRMED_ORDER', 'LATE_CAPTURE_RECOVERED')
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public List<PaymentTransaction> findByOrderId(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.payment_transactions
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                        ORDER BY created_at DESC, id DESC
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public List<PaymentTransaction> findPendingProcessingTransactions(UUID tenantId, Instant now, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.payment_transactions
                        WHERE tenant_id = :tenantId
                          AND commercial_status = 'PENDING_PROCESSING'
                          AND (next_reconcile_at IS NULL OR next_reconcile_at <= :now)
                        ORDER BY COALESCE(next_reconcile_at, created_at) ASC, id ASC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .param("limit", limit)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public int markSignatureVerified(UUID tenantId, UUID id, boolean signatureVerified, Instant now) {
        if (!signatureVerified) {
            return 0;
        }
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.payment_transactions
                        SET signature_verified = true,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND signature_verified = false
                        """)
                .param("tenantId", tenantId)
                .param("id", id)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int updateCommercialOutcome(
            UUID tenantId,
            UUID id,
            long expectedVersion,
            CommercialProcessingStatus nextStatus,
            String exceptionCode,
            String exceptionReason,
            Instant resolvedAt,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.payment_transactions
                        SET commercial_status = :nextStatus,
                            exception_code = :exceptionCode,
                            exception_reason = :exceptionReason,
                            resolved_at = :resolvedAt,
                            lease_owner = NULL,
                            lease_until = NULL,
                            next_reconcile_at = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("nextStatus", nextStatus.name())
                .param("exceptionCode", exceptionCode)
                .param("exceptionReason", exceptionReason)
                .param("resolvedAt", toUtcOffset(resolvedAt))
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", id)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public long countPendingProcessing(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long count = jdbcClient
                .sql("""
                        SELECT count(*)
                        FROM public.payment_transactions
                        WHERE tenant_id = :tenantId
                          AND commercial_status = 'PENDING_PROCESSING'
                        """)
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();
        return count == null ? 0L : count;
    }

    private static PaymentTransaction mapRow(ResultSet rs) throws SQLException {
        return new PaymentTransaction(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("attempt_id", UUID.class),
                rs.getObject("connection_id", UUID.class),
                rs.getString("expected_external_account_id"),
                PaymentMode.valueOf(rs.getString("mode")),
                PaymentProvider.valueOf(rs.getString("provider")),
                rs.getString("provider_order_id"),
                rs.getString("provider_payment_id"),
                PaymentTransactionType.valueOf(rs.getString("type")),
                rs.getLong("amount_paise"),
                rs.getString("currency"),
                rs.getString("provider_state"),
                rs.getBoolean("signature_verified"),
                PaymentTransactionSource.valueOf(rs.getString("authoritative_source")),
                rs.getString("provider_event_id"),
                CommercialProcessingStatus.valueOf(rs.getString("commercial_status")),
                rs.getString("exception_code"),
                rs.getString("exception_reason"),
                toInstant(rs.getObject("occurred_at", OffsetDateTime.class)),
                toInstant(rs.getObject("resolved_at", OffsetDateTime.class)),
                rs.getString("lease_owner"),
                rs.getLong("lease_generation"),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                rs.getInt("reconcile_attempts"),
                toInstant(rs.getObject("next_reconcile_at", OffsetDateTime.class)),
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
