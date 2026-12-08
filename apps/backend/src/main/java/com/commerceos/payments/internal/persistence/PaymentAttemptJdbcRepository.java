package com.commerceos.payments.internal.persistence;

import com.commerceos.payments.domain.PaymentAttempt;
import com.commerceos.payments.domain.PaymentAttemptState;
import com.commerceos.payments.domain.PaymentMode;
import com.commerceos.payments.domain.PaymentOutcomeUncertainty;
import com.commerceos.payments.domain.PaymentProvider;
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
 * Parameterized JDBC repository for {@code public.payment_attempts} managing leased provider
 * order initiation, ambiguity state persistence, verification observations, and CAS lease fencing.
 */
@Repository
public class PaymentAttemptJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, order_id, connection_id, connection_ref, credential_version,
            provider, mode, expected_external_account_id, attempt_number, local_operation_key,
            request_hash, provider_order_id, provider_payment_id, provider_payment_status,
            signature_verified, verified_at, state, outcome_uncertainty, expected_amount_paise,
            currency, lease_owner, lease_generation, lease_until, reconcile_attempts,
            provider_order_created, failure_code, failure_reason, expires_at, version,
            created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public PaymentAttemptJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public void insert(PaymentAttempt a) {
        Objects.requireNonNull(a, "attempt must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(a.tenantId());
        jdbcClient
                .sql("""
                        INSERT INTO public.payment_attempts (
                            id, tenant_id, order_id, connection_id, connection_ref, credential_version,
                            provider, mode, expected_external_account_id, attempt_number, local_operation_key,
                            request_hash, provider_order_id, provider_payment_id, provider_payment_status,
                            signature_verified, verified_at, state, outcome_uncertainty, expected_amount_paise,
                            currency, lease_owner, lease_generation, lease_until, reconcile_attempts,
                            provider_order_created, failure_code, failure_reason, expires_at, version,
                            created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :orderId, :connectionId, :connectionRef, :credentialVersion,
                            :provider, :mode, :expectedExternalAccountId, :attemptNumber, :localOperationKey,
                            :requestHash, :providerOrderId, :providerPaymentId, :providerPaymentStatus,
                            :signatureVerified, :verifiedAt, :state, :outcomeUncertainty, :expectedAmountPaise,
                            :currency, :leaseOwner, :leaseGeneration, :leaseUntil, :reconcileAttempts,
                            :providerOrderCreated, :failureCode, :failureReason, :expiresAt, :version,
                            :createdAt, :updatedAt
                        )
                        """)
                .param("id", a.id())
                .param("tenantId", a.tenantId())
                .param("orderId", a.orderId())
                .param("connectionId", a.connectionId())
                .param("connectionRef", a.connectionRef())
                .param("credentialVersion", a.credentialVersion())
                .param("provider", a.provider().name())
                .param("mode", a.mode().name())
                .param("expectedExternalAccountId", a.expectedExternalAccountId())
                .param("attemptNumber", a.attemptNumber())
                .param("localOperationKey", a.localOperationKey())
                .param("requestHash", a.requestHash())
                .param("providerOrderId", a.providerOrderId())
                .param("providerPaymentId", a.providerPaymentId())
                .param("providerPaymentStatus", a.providerPaymentStatus())
                .param("signatureVerified", a.signatureVerified())
                .param("verifiedAt", toUtcOffset(a.verifiedAt()))
                .param("state", a.state().name())
                .param("outcomeUncertainty", a.outcomeUncertainty().name())
                .param("expectedAmountPaise", a.expectedAmountPaise())
                .param("currency", a.currency())
                .param("leaseOwner", a.leaseOwner())
                .param("leaseGeneration", a.leaseGeneration())
                .param("leaseUntil", toUtcOffset(a.leaseUntil()))
                .param("reconcileAttempts", a.reconcileAttempts())
                .param("providerOrderCreated", a.providerOrderCreated())
                .param("failureCode", a.failureCode())
                .param("failureReason", a.failureReason())
                .param("expiresAt", toUtcOffset(a.expiresAt()))
                .param("version", a.version())
                .param("createdAt", toUtcOffset(a.createdAt()))
                .param("updatedAt", toUtcOffset(a.updatedAt()))
                .update();
    }

    public void acquireOrderLock(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("SELECT pg_advisory_xact_lock(hashtext(:tid), hashtext(:key))")
                .param("tid", tenantId.toString())
                .param("key", "pay-order:" + orderId)
                .query(Object.class)
                .optional();
    }

    public Optional<PaymentAttempt> findById(UUID tenantId, UUID attemptId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS + " FROM public.payment_attempts WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", attemptId)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<PaymentAttempt> lockByIdForUpdate(UUID tenantId, UUID attemptId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.payment_attempts WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", attemptId)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public List<PaymentAttempt> lockByOrderIdForUpdate(UUID tenantId, UUID orderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.payment_attempts WHERE tenant_id = :tenantId AND order_id = :orderId "
                        + "ORDER BY attempt_number DESC, id DESC FOR UPDATE")
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public Optional<PaymentAttempt> findByLocalOperationKey(UUID tenantId, String localOperationKey) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.payment_attempts WHERE tenant_id = :tenantId AND local_operation_key = :opKey")
                .param("tenantId", tenantId)
                .param("opKey", localOperationKey)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public Optional<PaymentAttempt> findByProviderOrderId(UUID tenantId, UUID connectionId, String providerOrderId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT
                        """ + COLUMNS + """
                        FROM public.payment_attempts
                        WHERE tenant_id = :tenantId
                          AND connection_id = :connectionId
                          AND provider_order_id = :providerOrderId
                        """)
                .param("tenantId", tenantId)
                .param("connectionId", connectionId)
                .param("providerOrderId", providerOrderId)
                .query((rs, rowNum) -> mapRow(rs))
                .optional();
    }

    public boolean hasOtherActiveAttemptForOrder(UUID tenantId, UUID orderId, UUID excludeAttemptId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM public.payment_attempts
                            WHERE tenant_id = :tenantId
                              AND order_id = :orderId
                              AND id <> :excludeId
                              AND state IN ('CREATED', 'INITIATING', 'PENDING', 'AUTHORIZED', 'CAPTURED')
                        )
                        """)
                .param("tenantId", tenantId)
                .param("orderId", orderId)
                .param("excludeId", excludeAttemptId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public boolean hasUnresolvedAttemptsForConnection(UUID tenantId, UUID connectionId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Boolean exists = jdbcClient
                .sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM public.payment_attempts
                            WHERE tenant_id = :tenantId
                              AND connection_id = :connectionId
                              AND state IN ('CREATED', 'INITIATING', 'PENDING', 'AUTHORIZED')
                        )
                        """)
                .param("tenantId", tenantId)
                .param("connectionId", connectionId)
                .query(Boolean.class)
                .single();
        return Boolean.TRUE.equals(exists);
    }

    public int acquireLease(
            UUID tenantId,
            UUID attemptId,
            long expectedVersion,
            String leaseOwner,
            long nextGeneration,
            Instant leaseUntil,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.payment_attempts
                        SET state = 'INITIATING',
                            lease_owner = :leaseOwner,
                            lease_generation = :nextGeneration,
                            lease_until = :leaseUntil,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("leaseOwner", leaseOwner)
                .param("nextGeneration", nextGeneration)
                .param("leaseUntil", toUtcOffset(leaseUntil))
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", attemptId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public int completeInitiationWithLeaseFence(
            UUID tenantId,
            UUID attemptId,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            PaymentAttemptState newState,
            PaymentOutcomeUncertainty uncertainty,
            String providerOrderId,
            boolean providerOrderCreated,
            int reconcileAttempts,
            String failureCode,
            String failureReason,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.payment_attempts
                        SET state = :newState,
                            outcome_uncertainty = :uncertainty,
                            provider_order_id = COALESCE(:providerOrderId, provider_order_id),
                            provider_order_created = :providerOrderCreated,
                            reconcile_attempts = :reconcileAttempts,
                            failure_code = :failureCode,
                            failure_reason = :failureReason,
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state = 'INITIATING'
                          AND lease_owner = :expectedLeaseOwner
                          AND lease_generation = :expectedLeaseGeneration
                        """)
                .param("newState", newState.name())
                .param("uncertainty", uncertainty.name())
                .param("providerOrderId", providerOrderId)
                .param("providerOrderCreated", providerOrderCreated)
                .param("reconcileAttempts", reconcileAttempts)
                .param("failureCode", failureCode)
                .param("failureReason", failureReason)
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", attemptId)
                .param("expectedLeaseOwner", expectedLeaseOwner)
                .param("expectedLeaseGeneration", expectedLeaseGeneration)
                .update();
    }

    public int recordVerificationObservation(
            UUID tenantId,
            UUID attemptId,
            long expectedVersion,
            PaymentAttemptState newState,
            String providerPaymentId,
            String providerPaymentStatus,
            boolean signatureVerified,
            Instant verifiedAt,
            String failureCode,
            String failureReason,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.payment_attempts
                        SET state = :newState,
                            provider_payment_id = COALESCE(:providerPaymentId, provider_payment_id),
                            provider_payment_status = COALESCE(:providerPaymentStatus, provider_payment_status),
                            signature_verified = signature_verified OR :signatureVerified,
                            verified_at = COALESCE(verified_at, :verifiedAt),
                            failure_code = :failureCode,
                            failure_reason = :failureReason,
                            outcome_uncertainty = 'NONE',
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("newState", newState.name())
                .param("providerPaymentId", providerPaymentId)
                .param("providerPaymentStatus", providerPaymentStatus)
                .param("signatureVerified", signatureVerified)
                .param("verifiedAt", toUtcOffset(verifiedAt))
                .param("failureCode", failureCode)
                .param("failureReason", failureReason)
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", attemptId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public int markExpired(UUID tenantId, UUID attemptId, long expectedVersion, String reason, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.payment_attempts
                        SET state = 'EXPIRED',
                            lease_owner = NULL,
                            lease_until = NULL,
                            failure_code = 'RESERVATION_OR_ATTEMPT_EXPIRED',
                            failure_reason = :reason,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        """)
                .param("reason", reason)
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", attemptId)
                .param("expectedVersion", expectedVersion)
                .update();
    }

    public List<PaymentAttempt> claimAttemptsForReconciliation(
            UUID tenantId, String leaseOwner, Instant leaseUntil, Instant dbNow, int maxRecoveryAttempts, int limit) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Instant createdCutoff = dbNow.minusSeconds(30);
        return jdbcClient
                .sql("""
                        WITH candidates AS (
                            SELECT a.id
                            FROM public.payment_attempts a
                            WHERE a.tenant_id = :tenantId
                              AND a.reconcile_attempts < :maxAttempts
                              AND (a.lease_owner IS NULL OR a.lease_until IS NULL OR a.lease_until <= :now)
                              AND (
                                  a.state IN ('INITIATING', 'PENDING', 'AUTHORIZED')
                                  OR (a.state = 'CREATED' AND a.updated_at <= :createdCutoff)
                                  OR (
                                      a.state = 'CAPTURED'
                                      AND (
                                          EXISTS (
                                              SELECT 1 FROM public.orders o
                                              WHERE o.tenant_id = a.tenant_id
                                                AND o.id = a.order_id
                                                AND o.status IN ('PENDING_PAYMENT', 'EXPIRED')
                                          )
                                          OR NOT EXISTS (
                                              SELECT 1 FROM public.payment_transactions pt
                                              WHERE pt.tenant_id = a.tenant_id
                                                AND pt.connection_id = a.connection_id
                                                AND pt.provider_payment_id = COALESCE(a.provider_payment_id, '')
                                                AND pt.type = 'CAPTURE'
                                          )
                                      )
                                  )
                              )
                            ORDER BY a.updated_at ASC, a.id ASC
                            LIMIT :limit
                            FOR UPDATE SKIP LOCKED
                        )
                        UPDATE public.payment_attempts pa
                        SET lease_owner = :leaseOwner,
                            lease_generation = pa.lease_generation + 1,
                            lease_until = :leaseUntil,
                            updated_at = :now
                        FROM candidates c
                        WHERE pa.tenant_id = :tenantId
                          AND pa.id = c.id
                        RETURNING pa.id, pa.tenant_id, pa.order_id, pa.connection_id, pa.connection_ref,
                                  pa.credential_version, pa.provider, pa.mode, pa.expected_external_account_id,
                                  pa.attempt_number, pa.local_operation_key, pa.request_hash,
                                  pa.provider_order_id, pa.provider_payment_id, pa.provider_payment_status,
                                  pa.signature_verified, pa.verified_at, pa.state, pa.outcome_uncertainty,
                                  pa.expected_amount_paise, pa.currency, pa.lease_owner, pa.lease_generation,
                                  pa.lease_until, pa.reconcile_attempts, pa.provider_order_created,
                                  pa.failure_code, pa.failure_reason, pa.expires_at, pa.version,
                                  pa.created_at, pa.updated_at
                        """)
                .param("tenantId", tenantId)
                .param("maxAttempts", maxRecoveryAttempts)
                .param("now", toUtcOffset(dbNow))
                .param("createdCutoff", toUtcOffset(createdCutoff))
                .param("limit", limit)
                .param("leaseOwner", leaseOwner)
                .param("leaseUntil", toUtcOffset(leaseUntil))
                .query((rs, rowNum) -> mapRow(rs))
                .list();
    }

    public int applyReconciliationOutcomeWithLeaseFence(
            UUID tenantId,
            UUID attemptId,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            PaymentAttemptState newState,
            PaymentOutcomeUncertainty uncertainty,
            String providerOrderId,
            boolean providerOrderCreated,
            int nextReconcileAttempts,
            Instant nextLeaseUntilIfInitiating,
            String failureCode,
            String failureReason,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        String nextLeaseOwner = nextLeaseUntilIfInitiating != null ? expectedLeaseOwner : null;
        Instant nextLeaseUntil = nextLeaseUntilIfInitiating;
        return jdbcClient
                .sql("""
                        UPDATE public.payment_attempts
                        SET state = :newState,
                            outcome_uncertainty = :uncertainty,
                            provider_order_id = COALESCE(:providerOrderId, provider_order_id),
                            provider_order_created = provider_order_created OR :providerOrderCreated,
                            reconcile_attempts = :nextReconcileAttempts,
                            failure_code = :failureCode,
                            failure_reason = :failureReason,
                            lease_owner = :nextLeaseOwner,
                            lease_until = :nextLeaseUntil,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND lease_owner = :expectedLeaseOwner
                          AND lease_generation = :expectedLeaseGeneration
                        """)
                .param("newState", newState.name())
                .param("uncertainty", uncertainty.name())
                .param("providerOrderId", providerOrderId)
                .param("providerOrderCreated", providerOrderCreated)
                .param("nextReconcileAttempts", nextReconcileAttempts)
                .param("failureCode", failureCode)
                .param("failureReason", failureReason)
                .param("nextLeaseOwner", nextLeaseOwner)
                .param("nextLeaseUntil", toUtcOffset(nextLeaseUntil))
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", attemptId)
                .param("expectedLeaseOwner", expectedLeaseOwner)
                .param("expectedLeaseGeneration", expectedLeaseGeneration)
                .update();
    }

    public int releaseReconciliationLeaseWithFence(
            UUID tenantId, UUID attemptId, String expectedLeaseOwner, long expectedLeaseGeneration, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.payment_attempts
                        SET lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state <> 'INITIATING'
                          AND lease_owner = :expectedLeaseOwner
                          AND lease_generation = :expectedLeaseGeneration
                        """)
                .param("now", toUtcOffset(now))
                .param("tenantId", tenantId)
                .param("id", attemptId)
                .param("expectedLeaseOwner", expectedLeaseOwner)
                .param("expectedLeaseGeneration", expectedLeaseGeneration)
                .update();
    }

    public long countUnresolvedAttempts(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Long count = jdbcClient
                .sql("""
                        SELECT count(*)
                        FROM public.payment_attempts
                        WHERE tenant_id = :tenantId
                          AND state IN ('CREATED', 'INITIATING', 'PENDING', 'AUTHORIZED')
                        """)
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();
        return count == null ? 0L : count;
    }

    private static PaymentAttempt mapRow(ResultSet rs) throws SQLException {
        return new PaymentAttempt(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("connection_id", UUID.class),
                rs.getString("connection_ref"),
                rs.getLong("credential_version"),
                PaymentProvider.valueOf(rs.getString("provider")),
                PaymentMode.valueOf(rs.getString("mode")),
                rs.getString("expected_external_account_id"),
                rs.getInt("attempt_number"),
                rs.getString("local_operation_key"),
                rs.getString("request_hash"),
                rs.getString("provider_order_id"),
                rs.getString("provider_payment_id"),
                rs.getString("provider_payment_status"),
                rs.getBoolean("signature_verified"),
                toInstant(rs.getObject("verified_at", OffsetDateTime.class)),
                PaymentAttemptState.valueOf(rs.getString("state")),
                PaymentOutcomeUncertainty.valueOf(rs.getString("outcome_uncertainty")),
                rs.getLong("expected_amount_paise"),
                rs.getString("currency"),
                rs.getString("lease_owner"),
                rs.getLong("lease_generation"),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                rs.getInt("reconcile_attempts"),
                rs.getBoolean("provider_order_created"),
                rs.getString("failure_code"),
                rs.getString("failure_reason"),
                toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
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
