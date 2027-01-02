package com.commerceos.platformops.internal.billing;

import com.commerceos.platformops.application.BillingInterval;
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
 * Tenant-scoped JDBC repository for {@code public.subscription_billing_operations} ({@code FORCE RLS}).
 * Enforces durable idempotency, fenced initiation leases, and zero {@code DELETE}/{@code TRUNCATE}.
 */
@Repository
public class SubscriptionBillingOperationJdbcRepository {

    private static final String COLUMNS = """
            id, tenant_id, subscription_id, operation_key, request_hash, operation_kind,
            target_plan_id, target_plan_code, target_plan_version, billing_interval,
            currency, unit_price_paise, pricing_provisional, provider, provider_environment,
            provider_plan_id, external_subscription_id, provider_status, authorization_url,
            status, uncertainty_reason, failure_code, failure_detail,
            lease_owner, lease_until, lease_generation, initiated_by_user_id,
            expires_at, completed_at, version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public SubscriptionBillingOperationJdbcRepository(
            JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public record BillingOperationRecord(
            UUID id,
            UUID tenantId,
            UUID subscriptionId,
            String operationKey,
            String requestHash,
            String operationKind,
            UUID targetPlanId,
            String targetPlanCode,
            int targetPlanVersion,
            BillingInterval billingInterval,
            String currency,
            long unitPricePaise,
            boolean pricingProvisional,
            String provider,
            String providerEnvironment,
            String providerPlanId,
            String externalSubscriptionId,
            String providerStatus,
            String authorizationUrl,
            String status,
            String uncertaintyReason,
            String failureCode,
            String failureDetail,
            String leaseOwner,
            Instant leaseUntil,
            long leaseGeneration,
            UUID initiatedByUserId,
            Instant expiresAt,
            Instant completedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    public Optional<BillingOperationRecord> findByOperationKey(UUID tenantId, String operationKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.subscription_billing_operations"
                        + " WHERE tenant_id = :tenantId AND operation_key = :opKey")
                .param("tenantId", tenantId)
                .param("opKey", operationKey)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public Optional<BillingOperationRecord> findActiveOperation(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.subscription_billing_operations"
                        + " WHERE tenant_id = :tenantId"
                        + " AND status IN ('INITIATING','AWAITING_AUTHORIZATION','OUTCOME_UNKNOWN','RECONCILIATION_REQUIRED')"
                        + " LIMIT 1")
                .param("tenantId", tenantId)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public Optional<BillingOperationRecord> findByExternalSubscriptionId(
            UUID tenantId, String provider, String externalSubscriptionId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.subscription_billing_operations"
                        + " WHERE tenant_id = :tenantId AND provider = :provider"
                        + " AND external_subscription_id = :extId")
                .param("tenantId", tenantId)
                .param("provider", provider)
                .param("extId", externalSubscriptionId)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public BillingOperationRecord insertInitiatingInTx(BillingOperationRecord op) {
        Objects.requireNonNull(op, "op must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(op.tenantId());
        return jdbcClient
                .sql("""
                        INSERT INTO public.subscription_billing_operations (
                            id, tenant_id, subscription_id, operation_key, request_hash, operation_kind,
                            target_plan_id, target_plan_code, target_plan_version, billing_interval,
                            currency, unit_price_paise, pricing_provisional, provider, provider_environment,
                            provider_plan_id, external_subscription_id, provider_status, authorization_url,
                            status, uncertainty_reason, failure_code, failure_detail,
                            lease_owner, lease_until, lease_generation, initiated_by_user_id,
                            expires_at, completed_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :subId, :opKey, :reqHash, :opKind,
                            :planId, :planCode, :planVer, :interval,
                            :currency, :unitPrice, :provisional, :provider, :env,
                            :providerPlanId, NULL, NULL, NULL,
                            'INITIATING', NULL, NULL, NULL,
                            :leaseOwner, :leaseUntil, 1, :userId,
                            :expiresAt, NULL, 1, :now, :now
                        )
                        RETURNING
                        """ + COLUMNS)
                .param("id", op.id())
                .param("tenantId", op.tenantId())
                .param("subId", op.subscriptionId())
                .param("opKey", op.operationKey())
                .param("reqHash", op.requestHash())
                .param("opKind", op.operationKind())
                .param("planId", op.targetPlanId())
                .param("planCode", op.targetPlanCode())
                .param("planVer", op.targetPlanVersion())
                .param("interval", op.billingInterval().name())
                .param("currency", op.currency())
                .param("unitPrice", op.unitPricePaise())
                .param("provisional", op.pricingProvisional())
                .param("provider", op.provider())
                .param("env", op.providerEnvironment())
                .param("providerPlanId", op.providerPlanId())
                .param("leaseOwner", op.leaseOwner())
                .param("leaseUntil", toUtc(op.leaseUntil()))
                .param("userId", op.initiatedByUserId())
                .param("expiresAt", toUtc(op.expiresAt()))
                .param("now", toUtc(op.createdAt()))
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .single();
    }

    public Optional<BillingOperationRecord> finalizeAwaitingAuthInTx(
            UUID tenantId,
            UUID operationId,
            long expectedLeaseGen,
            String leaseOwner,
            UUID subscriptionId,
            String externalSubscriptionId,
            String providerStatus,
            String authorizationUrl,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.subscription_billing_operations
                        SET status = 'AWAITING_AUTHORIZATION',
                            subscription_id = :subId,
                            external_subscription_id = :extSubId,
                            provider_status = :providerStatus,
                            authorization_url = :authUrl,
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = GREATEST(:now, created_at)
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'INITIATING'
                          AND lease_owner = :leaseOwner
                          AND lease_generation = :leaseGen
                        RETURNING
                        """ + COLUMNS)
                .param("subId", subscriptionId)
                .param("extSubId", externalSubscriptionId)
                .param("providerStatus", providerStatus)
                .param("authUrl", authorizationUrl)
                .param("now", toUtc(now))
                .param("tenantId", tenantId)
                .param("id", operationId)
                .param("leaseOwner", leaseOwner)
                .param("leaseGen", expectedLeaseGen)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public Optional<BillingOperationRecord> finalizeRejectedInTx(
            UUID tenantId,
            UUID operationId,
            long expectedLeaseGen,
            String leaseOwner,
            String failureCode,
            String failureDetail,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.subscription_billing_operations
                        SET status = 'REJECTED',
                            failure_code = :code,
                            failure_detail = :detail,
                            lease_owner = NULL,
                            lease_until = NULL,
                            completed_at = GREATEST(:now, created_at),
                            version = version + 1,
                            updated_at = GREATEST(:now, created_at)
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'INITIATING'
                          AND lease_owner = :leaseOwner
                          AND lease_generation = :leaseGen
                        RETURNING
                        """ + COLUMNS)
                .param("code", trimTo(failureCode, 64))
                .param("detail", trimTo(failureDetail, 240))
                .param("now", toUtc(now))
                .param("tenantId", tenantId)
                .param("id", operationId)
                .param("leaseOwner", leaseOwner)
                .param("leaseGen", expectedLeaseGen)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public Optional<BillingOperationRecord> finalizeOutcomeUnknownInTx(
            UUID tenantId,
            UUID operationId,
            long expectedLeaseGen,
            String leaseOwner,
            String uncertaintyReason,
            String failureCode,
            String failureDetail,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.subscription_billing_operations
                        SET status = 'OUTCOME_UNKNOWN',
                            uncertainty_reason = :reason,
                            failure_code = :code,
                            failure_detail = :detail,
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = GREATEST(:now, created_at)
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status = 'INITIATING'
                          AND lease_owner = :leaseOwner
                          AND lease_generation = :leaseGen
                        RETURNING
                        """ + COLUMNS)
                .param("reason", trimTo(uncertaintyReason, 64))
                .param("code", trimTo(failureCode, 64))
                .param("detail", trimTo(failureDetail, 240))
                .param("now", toUtc(now))
                .param("tenantId", tenantId)
                .param("id", operationId)
                .param("leaseOwner", leaseOwner)
                .param("leaseGen", expectedLeaseGen)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public Optional<BillingOperationRecord> markConfirmedInTx(
            UUID tenantId, UUID operationId, String providerStatus, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.subscription_billing_operations
                        SET status = 'CONFIRMED',
                            provider_status = :providerStatus,
                            completed_at = GREATEST(:now, created_at),
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = GREATEST(:now, created_at)
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status IN (
                              'INITIATING','AWAITING_AUTHORIZATION','OUTCOME_UNKNOWN','RECONCILIATION_REQUIRED'
                          )
                        RETURNING
                        """ + COLUMNS)
                .param("providerStatus", trimTo(providerStatus, 32))
                .param("now", toUtc(now))
                .param("tenantId", tenantId)
                .param("id", operationId)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public Optional<BillingOperationRecord> findById(UUID tenantId, UUID operationId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(operationId, "operationId must not be null");
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.subscription_billing_operations"
                        + " WHERE tenant_id = :tenantId AND id = :id")
                .param("tenantId", tenantId)
                .param("id", operationId)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public Optional<BillingOperationRecord> markReconciliationRequiredInTx(
            UUID tenantId, UUID operationId, String uncertaintyReason, String detail, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.subscription_billing_operations
                        SET status = 'RECONCILIATION_REQUIRED',
                            uncertainty_reason = :reason,
                            failure_detail = :detail,
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = GREATEST(:now, created_at)
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status IN ('INITIATING', 'AWAITING_AUTHORIZATION', 'OUTCOME_UNKNOWN')
                        RETURNING
                        """ + COLUMNS)
                .param("reason", trimTo(uncertaintyReason, 64))
                .param("detail", trimTo(detail, 240))
                .param("now", toUtc(now))
                .param("tenantId", tenantId)
                .param("id", operationId)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public Optional<BillingOperationRecord> markRejectedByReconciliationInTx(
            UUID tenantId, UUID operationId, String providerStatus, String failureCode, String detail, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.subscription_billing_operations
                        SET status = 'REJECTED',
                            provider_status = :providerStatus,
                            failure_code = :failureCode,
                            failure_detail = :detail,
                            completed_at = GREATEST(:now, created_at),
                            lease_owner = NULL,
                            lease_until = NULL,
                            version = version + 1,
                            updated_at = GREATEST(:now, created_at)
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND status IN ('AWAITING_AUTHORIZATION', 'OUTCOME_UNKNOWN', 'RECONCILIATION_REQUIRED')
                        RETURNING
                        """ + COLUMNS)
                .param("providerStatus", trimTo(providerStatus, 32))
                .param("failureCode", trimTo(failureCode, 64))
                .param("detail", trimTo(detail, 240))
                .param("now", toUtc(now))
                .param("tenantId", tenantId)
                .param("id", operationId)
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .optional();
    }

    public List<BillingOperationRecord> findOperationsNeedingReconciliation(UUID tenantId, int limit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return jdbcClient
                .sql("SELECT " + COLUMNS
                        + " FROM public.subscription_billing_operations"
                        + " WHERE tenant_id = :tenantId"
                        + " AND status IN ('AWAITING_AUTHORIZATION','OUTCOME_UNKNOWN','RECONCILIATION_REQUIRED')"
                        + " ORDER BY updated_at ASC, id ASC LIMIT :limit")
                .param("tenantId", tenantId)
                .param("limit", Math.max(1, Math.min(limit, 50)))
                .query(SubscriptionBillingOperationJdbcRepository::mapRow)
                .list();
    }

    private static BillingOperationRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new BillingOperationRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("subscription_id", UUID.class),
                rs.getString("operation_key"),
                rs.getString("request_hash"),
                rs.getString("operation_kind"),
                rs.getObject("target_plan_id", UUID.class),
                rs.getString("target_plan_code"),
                rs.getInt("target_plan_version"),
                BillingInterval.parse(rs.getString("billing_interval")),
                rs.getString("currency"),
                rs.getLong("unit_price_paise"),
                rs.getBoolean("pricing_provisional"),
                rs.getString("provider"),
                rs.getString("provider_environment"),
                rs.getString("provider_plan_id"),
                rs.getString("external_subscription_id"),
                rs.getString("provider_status"),
                rs.getString("authorization_url"),
                rs.getString("status"),
                rs.getString("uncertainty_reason"),
                rs.getString("failure_code"),
                rs.getString("failure_detail"),
                rs.getString("lease_owner"),
                toInstant(rs.getObject("lease_until", OffsetDateTime.class)),
                rs.getLong("lease_generation"),
                rs.getObject("initiated_by_user_id", UUID.class),
                toInstant(rs.getObject("expires_at", OffsetDateTime.class)),
                toInstant(rs.getObject("completed_at", OffsetDateTime.class)),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toUtc(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private static String trimTo(String raw, int max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
