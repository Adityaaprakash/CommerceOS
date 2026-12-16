package com.commerceos.payments.internal.persistence;

import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.RefundChannel;
import com.commerceos.payments.domain.RefundExecutionStage;
import com.commerceos.payments.domain.RefundOutcomeUncertainty;
import com.commerceos.payments.domain.RefundRecord;
import com.commerceos.payments.domain.RefundSourceType;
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
 * Parameterized JDBC repository for durable {@code public.refunds} financial obligations,
 * cumulative balance queries, fenced execution/reconciliation leases, and monotonic provider state
 * persistence under {@code FORCE ROW LEVEL SECURITY}.
 */
@Repository
public class RefundRecordJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, order_id, payment_transaction_id, cod_collection_id,
            return_request_id, cancellation_request_id, connection_id, provider_payment_id,
            mode, expected_external_account_id, refund_channel, refund_source_type,
            operation_key, request_hash, provider_receipt, provider_refund_id,
            offline_payout_ref, offline_settled_at, amount_paise, currency, status,
            execution_stage, outcome_uncertainty, provider_refund_status, exception_required,
            reason_code, reason, initiated_by, attempts, max_attempts, next_retry_at,
            lease_owner, lease_generation, lease_until, last_error_code, last_error,
            last_reconciled_at, resolved_at, version, created_at, updated_at
            """;

    private static final String TABLE_COLUMNS = """
            r.id, r.tenant_id, r.order_id, r.payment_transaction_id, r.cod_collection_id,
            r.return_request_id, r.cancellation_request_id, r.connection_id,
            r.provider_payment_id, r.mode, r.expected_external_account_id, r.refund_channel,
            r.refund_source_type, r.operation_key, r.request_hash, r.provider_receipt,
            r.provider_refund_id, r.offline_payout_ref, r.offline_settled_at,
            r.amount_paise, r.currency, r.status, r.execution_stage, r.outcome_uncertainty,
            r.provider_refund_status, r.exception_required, r.reason_code, r.reason,
            r.initiated_by, r.attempts, r.max_attempts, r.next_retry_at, r.lease_owner,
            r.lease_generation, r.lease_until, r.last_error_code, r.last_error,
            r.last_reconciled_at, r.resolved_at, r.version, r.created_at, r.updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public RefundRecordJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record InsertOutcome(boolean inserted, RefundRecord refund) {}

    public record RefundBacklogStats(
            long requestedCount,
            long submittedPendingCount,
            long ambiguousCount,
            long exceptionCount,
            long oldestUnresolvedAgeSeconds) {}

    public InsertOutcome insertIfAbsent(RefundRecord refund) {
        Objects.requireNonNull(refund, "refund must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(refund.tenantId());
        Optional<RefundRecord> inserted = jdbcClient
                .sql("""
                        INSERT INTO public.refunds (
                            id, tenant_id, order_id, payment_transaction_id, cod_collection_id,
                            return_request_id, cancellation_request_id, connection_id,
                            provider_payment_id, mode, expected_external_account_id, refund_channel,
                            refund_source_type, operation_key, request_hash, provider_receipt,
                            provider_refund_id, offline_payout_ref, offline_settled_at,
                            amount_paise, currency, status, execution_stage, outcome_uncertainty,
                            provider_refund_status, exception_required, reason_code, reason,
                            initiated_by, attempts, max_attempts, next_retry_at, lease_owner,
                            lease_generation, lease_until, last_error_code, last_error,
                            last_reconciled_at, resolved_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :orderId, :paymentTransactionId, :codCollectionId,
                            :returnRequestId, :cancellationRequestId, :connectionId,
                            :providerPaymentId, :mode, :expectedExternalAccountId, :refundChannel,
                            :refundSourceType, :operationKey, :requestHash, :providerReceipt,
                            :providerRefundId, :offlinePayoutRef, :offlineSettledAt,
                            :amountPaise, :currency, :status, :executionStage, :outcomeUncertainty,
                            :providerRefundStatus, :exceptionRequired, :reasonCode, :reason,
                            :initiatedBy, :attempts, :maxAttempts, :nextRetryAt, :leaseOwner,
                            :leaseGen, :leaseUntil, :lastErrorCode, :lastError,
                            :lastReconciledAt, :resolvedAt, :version, :createdAt, :updatedAt
                        )
                        ON CONFLICT (tenant_id, operation_key) DO NOTHING
                        RETURNING
                        """ + COLUMNS)
                .param("id", refund.id())
                .param("tenantId", refund.tenantId())
                .param("orderId", refund.orderId())
                .param("paymentTransactionId", refund.paymentTransactionId())
                .param("codCollectionId", refund.codCollectionId())
                .param("returnRequestId", refund.returnRequestId())
                .param("cancellationRequestId", refund.cancellationRequestId())
                .param("connectionId", refund.connectionId())
                .param("providerPaymentId", refund.providerPaymentId())
                .param("mode", refund.mode() != null ? refund.mode().name() : null)
                .param("expectedExternalAccountId", refund.expectedExternalAccountId())
                .param("refundChannel", refund.refundChannel().name())
                .param("refundSourceType", refund.refundSourceType().name())
                .param("operationKey", refund.operationKey())
                .param("requestHash", refund.requestHash())
                .param("providerReceipt", refund.providerReceipt())
                .param("providerRefundId", refund.providerRefundId())
                .param("offlinePayoutRef", refund.offlinePayoutRef())
                .param("offlineSettledAt", toUtcOffset(refund.offlineSettledAt()))
                .param("amountPaise", refund.amountPaise())
                .param("currency", refund.currency())
                .param("status", refund.status().name())
                .param("executionStage", refund.executionStage().name())
                .param("outcomeUncertainty", refund.outcomeUncertainty().name())
                .param("providerRefundStatus", refund.providerRefundStatus())
                .param("exceptionRequired", refund.exceptionRequired())
                .param("reasonCode", refund.reasonCode())
                .param("reason", refund.reason())
                .param("initiatedBy", refund.initiatedBy())
                .param("attempts", refund.attempts())
                .param("maxAttempts", refund.maxAttempts())
                .param("nextRetryAt", toUtcOffset(refund.nextRetryAt()))
                .param("leaseOwner", refund.leaseOwner())
                .param("leaseGen", refund.leaseGeneration())
                .param("leaseUntil", toUtcOffset(refund.leaseUntil()))
                .param("lastErrorCode", refund.lastErrorCode())
                .param("lastError", refund.lastError())
                .param("lastReconciledAt", toUtcOffset(refund.lastReconciledAt()))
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

    public Optional<RefundRecord> findById(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.refunds WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", id)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<RefundRecord> lockByIdForUpdate(UUID tenantId, UUID id) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.refunds WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", id)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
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

    public Optional<RefundRecord> findByProviderRefundId(UUID tenantId, UUID connectionId, String providerRefundId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND connection_id = :connectionId
                          AND provider_refund_id = :providerRefundId
                        """)
                .param("tenantId", tenantId)
                .param("connectionId", connectionId)
                .param("providerRefundId", providerRefundId)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<RefundRecord> findByProviderReceipt(UUID tenantId, UUID connectionId, String providerReceipt) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND connection_id = :connectionId
                          AND provider_receipt = :providerReceipt
                        """)
                .param("tenantId", tenantId)
                .param("connectionId", connectionId)
                .param("providerReceipt", providerReceipt)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<RefundRecord> findSystemExceptionByTransactionId(UUID tenantId, UUID paymentTransactionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND payment_transaction_id = :txId
                          AND initiated_by = 'SYSTEM_CAPTURE_PROCESSOR'
                        """)
                .param("tenantId", tenantId)
                .param("txId", paymentTransactionId)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public List<RefundRecord> findByPaymentTransactionId(UUID tenantId, UUID paymentTransactionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND payment_transaction_id = :txId
                        ORDER BY created_at DESC, id DESC
                        """)
                .param("tenantId", tenantId)
                .param("txId", paymentTransactionId)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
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

    public List<RefundRecord> findExceptionRefunds(UUID tenantId, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND (exception_required = true
                               OR outcome_uncertainty <> 'NONE'
                               OR status IN ('REQUESTED', 'SUBMITTED'))
                        ORDER BY exception_required DESC, created_at DESC, id DESC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("limit", Math.max(1, limit))
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public long sumCommittedAmountForTransaction(UUID tenantId, UUID paymentTransactionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long total = jdbcClient
                .sql("""
                        SELECT COALESCE(SUM(amount_paise), 0)
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND payment_transaction_id = :txId
                          AND (status IN ('REQUESTED', 'SUBMITTED', 'SUCCEEDED')
                               OR outcome_uncertainty <> 'NONE')
                        """)
                .param("tenantId", tenantId)
                .param("txId", paymentTransactionId)
                .query(Long.class)
                .single();
        return total == null ? 0L : total;
    }

    public long sumCommittedAmountExcludingRefund(UUID tenantId, UUID paymentTransactionId, UUID excludeRefundId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long total = jdbcClient
                .sql("""
                        SELECT COALESCE(SUM(amount_paise), 0)
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND payment_transaction_id = :txId
                          AND id <> :excludeId
                          AND (status IN ('REQUESTED', 'SUBMITTED', 'SUCCEEDED')
                               OR outcome_uncertainty <> 'NONE')
                        """)
                .param("tenantId", tenantId)
                .param("txId", paymentTransactionId)
                .param("excludeId", excludeRefundId)
                .query(Long.class)
                .single();
        return total == null ? 0L : total;
    }

    public long sumCommittedAmountForCodCollection(UUID tenantId, UUID codCollectionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long total = jdbcClient
                .sql("""
                        SELECT COALESCE(SUM(amount_paise), 0)
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND cod_collection_id = :codCollectionId
                          AND (status IN ('REQUESTED', 'SUBMITTED', 'SUCCEEDED')
                               OR outcome_uncertainty <> 'NONE')
                        """)
                .param("tenantId", tenantId)
                .param("codCollectionId", codCollectionId)
                .query(Long.class)
                .single();
        return total == null ? 0L : total;
    }

    public long sumCommittedAmountForOrder(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long total = jdbcClient
                .sql("""
                        SELECT COALESCE(SUM(amount_paise), 0)
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND order_id = :orderId
                          AND (status IN ('REQUESTED', 'SUBMITTED', 'SUCCEEDED')
                               OR outcome_uncertainty <> 'NONE')
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query(Long.class)
                .single();
        return total == null ? 0L : total;
    }

    public Optional<RefundRecord> findActiveByCancellationRequestId(UUID tenantId, UUID cancellationRequestId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                          AND cancellation_request_id = :cancellationRequestId
                          AND (status <> 'FAILED' OR outcome_uncertainty <> 'NONE')
                        LIMIT 1
                        """)
                .param("tenantId", tenantId)
                .param("cancellationRequestId", cancellationRequestId)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<RefundRecord> claimSingleGatewayRefundForExecution(
            UUID tenantId, UUID refundId, String leaseOwner, Instant leaseUntil, Instant dbNow) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.refunds r
                        SET execution_stage = 'IN_PROGRESS',
                            provider_receipt = COALESCE(r.provider_receipt, 'rf_' || replace(r.id::text, '-', '')),
                            lease_owner = :leaseOwner,
                            lease_generation = r.lease_generation + 1,
                            lease_until = :leaseUntil,
                            attempts = r.attempts + 1,
                            version = r.version + 1,
                            updated_at = :now
                        WHERE r.tenant_id = :tenantId
                          AND r.id = :refundId
                          AND r.refund_channel = 'GATEWAY'
                          AND r.status = 'REQUESTED'
                          AND r.execution_stage = 'PENDING_CLAIM'
                          AND r.outcome_uncertainty = 'NONE'
                          AND r.exception_required = false
                          AND r.attempts < r.max_attempts
                          AND r.lease_owner IS NULL
                        RETURNING
                        """ + TABLE_COLUMNS)
                .param("tenantId", tenantId)
                .param("refundId", refundId)
                .param("now", toUtcOffset(dbNow))
                .param("leaseOwner", leaseOwner)
                .param("leaseUntil", toUtcOffset(leaseUntil))
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public boolean hasUnresolvedRefundsForConnection(UUID tenantId, UUID connectionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM public.refunds
                            WHERE tenant_id = :tenantId
                              AND connection_id = :connectionId
                              AND (status IN ('REQUESTED', 'SUBMITTED')
                                   OR outcome_uncertainty <> 'NONE')
                        )
                        """)
                .param("tenantId", tenantId)
                .param("connectionId", connectionId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    /**
     * Claims fresh eligible system-generated exception refunds that have never entered an external
     * provider call ({@code execution_stage = 'PENDING_CLAIM'}). Once claimed ({@code IN_PROGRESS}),
     * an expired claim MUST be routed through safe read-first reconciliation before any new mutation.
     */
    public List<RefundRecord> claimEligibleSystemRefundsForExecution(
            UUID tenantId, String leaseOwner, Instant leaseUntil, Instant dbNow, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        WITH candidates AS (
                            SELECT id
                            FROM public.refunds
                            WHERE tenant_id = :tenantId
                              AND initiated_by = 'SYSTEM_CAPTURE_PROCESSOR'
                              AND refund_channel = 'GATEWAY'
                              AND status = 'REQUESTED'
                              AND execution_stage = 'PENDING_CLAIM'
                              AND outcome_uncertainty = 'NONE'
                              AND exception_required = false
                              AND attempts < max_attempts
                              AND (next_retry_at IS NULL OR next_retry_at <= :now)
                              AND lease_owner IS NULL
                            ORDER BY COALESCE(next_retry_at, created_at) ASC, id ASC
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE public.refunds r
                        SET execution_stage = 'IN_PROGRESS',
                            provider_receipt = COALESCE(r.provider_receipt, 'rf_' || replace(r.id::text, '-', '')),
                            lease_owner = :leaseOwner,
                            lease_generation = r.lease_generation + 1,
                            lease_until = :leaseUntil,
                            attempts = r.attempts + 1,
                            version = r.version + 1,
                            updated_at = :now
                        FROM candidates c
                        WHERE r.tenant_id = :tenantId
                          AND r.id = c.id
                        RETURNING
                        """ + TABLE_COLUMNS)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(dbNow))
                .param("limit", Math.max(1, limit))
                .param("leaseOwner", leaseOwner)
                .param("leaseUntil", toUtcOffset(leaseUntil))
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    /**
     * Claims refunds requiring safe read reconciliation: provider-pending {@code SUBMITTED} refunds,
     * timeout/local-persist/reconcile-ambiguous refunds, and stale crashed {@code REQUESTED}
     * {@code IN_PROGRESS} execution claims whose lease has expired.
     */
    public List<RefundRecord> claimRefundsForReconciliation(
            UUID tenantId, String leaseOwner, Instant leaseUntil, Instant dbNow, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        WITH candidates AS (
                            SELECT id
                            FROM public.refunds
                            WHERE tenant_id = :tenantId
                              AND refund_channel = 'GATEWAY'
                              AND exception_required = false
                              AND attempts < max_attempts
                              AND (
                                  (
                                      status = 'SUBMITTED'
                                      AND (next_retry_at IS NULL OR next_retry_at <= :now)
                                      AND (lease_owner IS NULL OR lease_until IS NULL OR lease_until <= :now)
                                  )
                                  OR (
                                      status = 'REQUESTED'
                                      AND execution_stage = 'IN_PROGRESS'
                                      AND lease_until IS NOT NULL
                                      AND lease_until <= :now
                                  )
                              )
                            ORDER BY COALESCE(next_retry_at, updated_at) ASC, id ASC
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE public.refunds r
                        SET lease_owner = :leaseOwner,
                            lease_generation = r.lease_generation + 1,
                            lease_until = :leaseUntil,
                            updated_at = :now
                        FROM candidates c
                        WHERE r.tenant_id = :tenantId
                          AND r.id = c.id
                        RETURNING
                        """ + TABLE_COLUMNS)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(dbNow))
                .param("limit", Math.max(1, limit))
                .param("leaseOwner", leaseOwner)
                .param("leaseUntil", toUtcOffset(leaseUntil))
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public int applyLeaseFencedOutcome(
            UUID tenantId,
            UUID refundId,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            RefundStatus nextStatus,
            RefundExecutionStage nextStage,
            RefundOutcomeUncertainty nextUncertainty,
            String providerRefundId,
            String providerRefundStatus,
            boolean exceptionRequired,
            int nextAttempts,
            Instant nextRetryAt,
            String lastErrorCode,
            String lastError,
            Instant lastReconciledAt,
            Instant resolvedAt,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.refunds
                        SET status = :status,
                            execution_stage = :stage,
                            outcome_uncertainty = :uncertainty,
                            provider_refund_id = COALESCE(:providerRefundId, provider_refund_id),
                            provider_refund_status = COALESCE(:providerRefundStatus, provider_refund_status),
                            exception_required = :exceptionRequired,
                            attempts = :attempts,
                            next_retry_at = :nextRetryAt,
                            lease_owner = NULL,
                            lease_until = NULL,
                            last_error_code = :lastErrorCode,
                            last_error = :lastError,
                            last_reconciled_at = COALESCE(:lastReconciledAt, last_reconciled_at),
                            resolved_at = COALESCE(:resolvedAt, resolved_at),
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND lease_owner = :expectedLeaseOwner
                          AND lease_generation = :expectedLeaseGen
                        """)
                .param("status", nextStatus.name())
                .param("stage", nextStage.name())
                .param("uncertainty", nextUncertainty.name())
                .param("providerRefundId", providerRefundId)
                .param("providerRefundStatus", providerRefundStatus)
                .param("exceptionRequired", exceptionRequired)
                .param("attempts", nextAttempts)
                .param("nextRetryAt", toUtcOffset(nextRetryAt))
                .param("lastErrorCode", lastErrorCode)
                .param("lastError", lastError)
                .param("lastReconciledAt", toUtcOffset(lastReconciledAt))
                .param("resolvedAt", toUtcOffset(resolvedAt))
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", refundId)
                .param("expectedLeaseOwner", expectedLeaseOwner)
                .param("expectedLeaseGen", expectedLeaseGeneration)
                .update();
    }

    public int applyLockedObservationOutcome(
            UUID tenantId,
            UUID refundId,
            long expectedVersion,
            RefundStatus nextStatus,
            RefundExecutionStage nextStage,
            RefundOutcomeUncertainty nextUncertainty,
            String providerRefundId,
            String providerRefundStatus,
            boolean exceptionRequired,
            Instant nextRetryAt,
            String lastErrorCode,
            String lastError,
            Instant lastReconciledAt,
            Instant resolvedAt,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.refunds
                        SET status = :status,
                            execution_stage = :stage,
                            outcome_uncertainty = :uncertainty,
                            provider_refund_id = COALESCE(:providerRefundId, provider_refund_id),
                            provider_refund_status = COALESCE(:providerRefundStatus, provider_refund_status),
                            exception_required = :exceptionRequired,
                            next_retry_at = :nextRetryAt,
                            lease_owner = NULL,
                            lease_until = NULL,
                            last_error_code = :lastErrorCode,
                            last_error = :lastError,
                            last_reconciled_at = COALESCE(:lastReconciledAt, last_reconciled_at),
                            resolved_at = COALESCE(:resolvedAt, resolved_at),
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("status", nextStatus.name())
                .param("stage", nextStage.name())
                .param("uncertainty", nextUncertainty.name())
                .param("providerRefundId", providerRefundId)
                .param("providerRefundStatus", providerRefundStatus)
                .param("exceptionRequired", exceptionRequired)
                .param("nextRetryAt", toUtcOffset(nextRetryAt))
                .param("lastErrorCode", lastErrorCode)
                .param("lastError", lastError)
                .param("lastReconciledAt", toUtcOffset(lastReconciledAt))
                .param("resolvedAt", toUtcOffset(resolvedAt))
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", refundId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public RefundBacklogStats backlogStats(UUID tenantId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                            COUNT(*) FILTER (WHERE status = 'REQUESTED') AS req_count,
                            COUNT(*) FILTER (WHERE status = 'SUBMITTED' AND outcome_uncertainty = 'NONE') AS sub_count,
                            COUNT(*) FILTER (WHERE outcome_uncertainty <> 'NONE') AS amb_count,
                            COUNT(*) FILTER (WHERE exception_required = true) AS exc_count,
                            COALESCE(
                                EXTRACT(EPOCH FROM (
                                    CAST(:now AS timestamptz)
                                    - MIN(created_at)
                                        FILTER (WHERE status IN ('REQUESTED', 'SUBMITTED') OR exception_required = true)
                                )),
                                0
                            )::bigint AS oldest_age_sec
                        FROM public.refunds
                        WHERE tenant_id = :tenantId
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .query((rs, rowNum) -> new RefundBacklogStats(
                        rs.getLong("req_count"),
                        rs.getLong("sub_count"),
                        rs.getLong("amb_count"),
                        rs.getLong("exc_count"),
                        Math.max(0L, rs.getLong("oldest_age_sec"))))
                .single();
    }

    private static RefundRecord mapRow(ResultSet rs) throws SQLException {
        String modeRaw = rs.getString("mode");
        return new RefundRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("payment_transaction_id", UUID.class),
                rs.getObject("cod_collection_id", UUID.class),
                rs.getObject("return_request_id", UUID.class),
                rs.getObject("cancellation_request_id", UUID.class),
                rs.getObject("connection_id", UUID.class),
                rs.getString("provider_payment_id"),
                modeRaw == null ? null : PaymentMode.valueOf(modeRaw),
                rs.getString("expected_external_account_id"),
                RefundChannel.valueOf(rs.getString("refund_channel")),
                RefundSourceType.valueOf(rs.getString("refund_source_type")),
                rs.getString("operation_key"),
                rs.getString("request_hash"),
                rs.getString("provider_receipt"),
                rs.getString("provider_refund_id"),
                rs.getString("offline_payout_ref"),
                toInstant(rs.getObject("offline_settled_at", OffsetDateTime.class)),
                rs.getLong("amount_paise"),
                rs.getString("currency"),
                RefundStatus.valueOf(rs.getString("status")),
                RefundExecutionStage.valueOf(rs.getString("execution_stage")),
                RefundOutcomeUncertainty.valueOf(rs.getString("outcome_uncertainty")),
                rs.getString("provider_refund_status"),
                rs.getBoolean("exception_required"),
                rs.getString("reason_code"),
                rs.getString("reason"),
                rs.getString("initiated_by"),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                toInstant(rs.getObject("next_retry_at", OffsetDateTime.class)),
                rs.getString("lease_owner"),
                rs.getLong("lease_generation"),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                rs.getString("last_error_code"),
                rs.getString("last_error"),
                toInstant(rs.getObject("last_reconciled_at", OffsetDateTime.class)),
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

    public List<RefundRecord> listSucceededForAnalyticsBackfill(
            UUID tenantId, Instant cursorCreatedAt, UUID cursorId, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.refunds"
                        + " WHERE tenant_id = :tenantId"
                        + " AND status = 'SUCCEEDED'"
                        + " AND (CAST(:cursorCreatedAt AS timestamptz) IS NULL"
                        + "   OR (created_at, id) > (:cursorCreatedAt, CAST(:cursorId AS uuid)))"
                        + " ORDER BY created_at ASC, id ASC"
                        + " LIMIT :limit")
                .param("tenantId", tenantId)
                .param("cursorCreatedAt", toUtcOffset(cursorCreatedAt))
                .param("cursorId", cursorId)
                .param("limit", limit)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }
}
