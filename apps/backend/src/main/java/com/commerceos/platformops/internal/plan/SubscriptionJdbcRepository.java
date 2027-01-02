package com.commerceos.platformops.internal.plan;

import com.commerceos.platformops.application.BillingInterval;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.platformops.internal.entitlement.EntitlementCacheService;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Tenant-scoped JDBC repository for {@code public.subscriptions} and append-only
 * {@code public.subscription_terms_history} ({@code FORCE RLS}). Never grants or uses
 * {@code DELETE}; partial unique index guarantees at most one non-terminal subscription per tenant.
 */
@Repository
public class SubscriptionJdbcRepository {

    private static final String DETAIL_COLUMNS = """
            id, tenant_id, plan_id, plan_code_snapshot, plan_version_snapshot, billing_interval,
            currency, unit_price_paise, tax_rate_bps, pricing_provisional, state,
            provider, provider_plan_id, provider_environment, external_subscription_id, provider_status,
            pending_operation_id, pending_plan_id, period_start, period_end, trial_end, grace_end,
            last_paid_period_start, last_paid_period_end, last_provider_payment_id,
            cancel_at_period_end, cancelled_at, expired_at, last_transition_at, last_transition_reason,
            mandate_status, mandate_authorized_at, mandate_failed_at, mandate_revoked_at,
            mandate_last_error, mandate_max_amount_paise, next_charge_at,
            pre_debit_status, pre_debit_notified_at, pre_debit_scheduled_for, pre_debit_reference,
            renewal_failure_count, last_renewal_failure_at, next_retry_at, grace_started_at,
            version, created_at, updated_at
            """;

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ObjectProvider<EntitlementCacheService> entitlementCacheProvider;

    public SubscriptionJdbcRepository(
            JdbcClient jdbcClient,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<EntitlementCacheService> entitlementCacheProvider) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.entitlementCacheProvider =
                Objects.requireNonNull(entitlementCacheProvider, "entitlementCacheProvider must not be null");
    }

    public record SubscriptionRecord(
            UUID id,
            UUID tenantId,
            UUID planId,
            String state,
            Instant periodStart,
            Instant periodEnd,
            Instant trialEnd,
            Instant graceEnd,
            long version) {}

    public record SubscriptionDetailRecord(
            UUID id,
            UUID tenantId,
            UUID planId,
            String planCodeSnapshot,
            Integer planVersionSnapshot,
            BillingInterval billingInterval,
            String currency,
            Long unitPricePaise,
            Integer taxRateBps,
            boolean pricingProvisional,
            SubscriptionState state,
            String provider,
            String providerPlanId,
            String providerEnvironment,
            String externalSubscriptionId,
            String providerStatus,
            UUID pendingOperationId,
            UUID pendingPlanId,
            Instant periodStart,
            Instant periodEnd,
            Instant trialEnd,
            Instant graceEnd,
            Instant lastPaidPeriodStart,
            Instant lastPaidPeriodEnd,
            String lastProviderPaymentId,
            boolean cancelAtPeriodEnd,
            Instant cancelledAt,
            Instant expiredAt,
            Instant lastTransitionAt,
            String lastTransitionReason,
            String mandateStatus,
            Instant mandateAuthorizedAt,
            Instant mandateFailedAt,
            Instant mandateRevokedAt,
            String mandateLastError,
            Long mandateMaxAmountPaise,
            Instant nextChargeAt,
            String preDebitStatus,
            Instant preDebitNotifiedAt,
            Instant preDebitScheduledFor,
            String preDebitReference,
            int renewalFailureCount,
            Instant lastRenewalFailureAt,
            Instant nextRetryAt,
            Instant graceStartedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    public record TermsHistoryRecord(
            UUID id,
            UUID tenantId,
            UUID subscriptionId,
            String eventKind,
            UUID planId,
            String planCode,
            int planVersion,
            BillingInterval billingInterval,
            String currency,
            long baseAmountPaise,
            boolean pricingProvisional,
            Instant periodStart,
            Instant periodEnd,
            String previousState,
            String newState,
            String providerEventRef,
            String actorType,
            String actorId,
            String reason,
            Instant createdAt) {}

    public record TransitionUpdateCommand(
            UUID tenantId,
            UUID subscriptionId,
            long expectedVersion,
            SubscriptionState newState,
            Instant periodStart,
            Instant periodEnd,
            Instant trialEnd,
            Instant graceEnd,
            Instant lastPaidPeriodStart,
            Instant lastPaidPeriodEnd,
            String lastProviderPaymentId,
            String providerStatus,
            boolean cancelAtPeriodEnd,
            Instant cancelledAt,
            Instant expiredAt,
            String reason,
            Instant now) {}

    /**
     * Backward-compatible initial trial creation inside caller's active tenant transaction.
     */
    public boolean ensureInitialTrialSubscription(
            UUID tenantId, UUID planId, Instant periodStart, Instant trialEnd, Instant now) {
        return ensureInitialTrialSubscription(tenantId, planId, null, null, null, true, periodStart, trialEnd, now)
                .isPresent();
    }

    /**
     * Inserts the initial server-controlled {@code TRIALING} subscription with immutable pricing
     * snapshot fields inside caller's active tenant transaction. Returns the created subscription
     * ID only when newly inserted.
     */
    public Optional<UUID> ensureInitialTrialSubscription(
            UUID tenantId,
            UUID planId,
            String planCodeSnapshot,
            Integer planVersionSnapshot,
            Long unitPricePaise,
            boolean pricingProvisional,
            Instant periodStart,
            Instant trialEnd,
            Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(planId, "planId must not be null");
        Objects.requireNonNull(periodStart, "periodStart must not be null");
        Objects.requireNonNull(trialEnd, "trialEnd must not be null");
        Objects.requireNonNull(now, "now must not be null");

        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        UUID newId = UUID.randomUUID();
        int rows = jdbcClient
                .sql("""
                        INSERT INTO public.subscriptions (
                            id, tenant_id, plan_id, plan_code_snapshot, plan_version_snapshot,
                            billing_interval, currency, unit_price_paise, pricing_provisional,
                            state, external_subscription_id,
                            period_start, period_end, trial_end, grace_end,
                            last_transition_at, last_transition_reason, version,
                            created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :planId, :planCode, :planVersion,
                            'MONTHLY', 'INR', :unitPrice, :provisional,
                            'TRIALING', NULL,
                            :periodStart, :periodEnd, :trialEnd, NULL,
                            :now, 'INITIAL_TRIAL', 1,
                            :now, :now
                        )
                        ON CONFLICT (tenant_id)
                            WHERE state IN ('TRIALING', 'PENDING_AUTHORIZATION', 'ACTIVE', 'PAST_DUE', 'PAUSED')
                        DO NOTHING
                        """)
                .param("id", newId)
                .param("tenantId", tenantId)
                .param("planId", planId)
                .param("planCode", planCodeSnapshot)
                .param("planVersion", planVersionSnapshot)
                .param("unitPrice", unitPricePaise)
                .param("provisional", pricingProvisional)
                .param("periodStart", OffsetDateTime.ofInstant(periodStart, ZoneOffset.UTC))
                .param("periodEnd", OffsetDateTime.ofInstant(trialEnd, ZoneOffset.UTC))
                .param("trialEnd", OffsetDateTime.ofInstant(trialEnd, ZoneOffset.UTC))
                .param("now", utcNow)
                .update();
        if (rows == 1) {
            invalidateTenantAfterCommit(tenantId);
            return Optional.of(newId);
        }
        return Optional.empty();
    }

    public Optional<SubscriptionRecord> findEffectiveSubscription(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> jdbcClient
                        .sql("""
                                SELECT id, tenant_id, plan_id, state, period_start, period_end,
                                       trial_end, grace_end, version
                                FROM public.subscriptions
                                WHERE tenant_id = :tenantId
                                  AND state IN ('TRIALING', 'PENDING_AUTHORIZATION', 'ACTIVE', 'PAST_DUE', 'PAUSED')
                                """)
                        .param("tenantId", tenantId)
                        .query((rs, rowNum) -> {
                            OffsetDateTime trialEnd = rs.getObject("trial_end", OffsetDateTime.class);
                            OffsetDateTime graceEnd = rs.getObject("grace_end", OffsetDateTime.class);
                            return new SubscriptionRecord(
                                    rs.getObject("id", UUID.class),
                                    rs.getObject("tenant_id", UUID.class),
                                    rs.getObject("plan_id", UUID.class),
                                    rs.getString("state"),
                                    rs.getObject("period_start", OffsetDateTime.class)
                                            .toInstant(),
                                    rs.getObject("period_end", OffsetDateTime.class)
                                            .toInstant(),
                                    trialEnd == null ? null : trialEnd.toInstant(),
                                    graceEnd == null ? null : graceEnd.toInstant(),
                                    rs.getLong("version"));
                        })
                        .optional());
    }

    public Optional<SubscriptionDetailRecord> findEffectiveOrLatestDetail(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return jdbcClient
                .sql("SELECT " + DETAIL_COLUMNS
                        + " FROM public.subscriptions WHERE tenant_id = :tenantId"
                        + " ORDER BY CASE WHEN state IN ('TRIALING','PENDING_AUTHORIZATION','ACTIVE','PAST_DUE','PAUSED') THEN 0 ELSE 1 END ASC,"
                        + " updated_at DESC, id DESC LIMIT 1")
                .param("tenantId", tenantId)
                .query(SubscriptionJdbcRepository::mapDetailRow)
                .optional();
    }

    public Optional<SubscriptionDetailRecord> lockEffectiveSubscriptionInTx(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + DETAIL_COLUMNS
                        + " FROM public.subscriptions WHERE tenant_id = :tenantId"
                        + " AND state IN ('TRIALING','PENDING_AUTHORIZATION','ACTIVE','PAST_DUE','PAUSED')"
                        + " FOR UPDATE")
                .param("tenantId", tenantId)
                .query(SubscriptionJdbcRepository::mapDetailRow)
                .optional();
    }

    public Optional<SubscriptionDetailRecord> lockByIdInTx(UUID tenantId, UUID subscriptionId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(subscriptionId, "subscriptionId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("SELECT " + DETAIL_COLUMNS
                        + " FROM public.subscriptions WHERE tenant_id = :tenantId AND id = :id FOR UPDATE")
                .param("tenantId", tenantId)
                .param("id", subscriptionId)
                .query(SubscriptionJdbcRepository::mapDetailRow)
                .optional();
    }

    /**
     * Attaches a newly created, unconfirmed provider subscription to an existing effective row (leaving
     * its lifecycle state unchanged) or inserts a {@code PENDING_AUTHORIZATION} row when the tenant has
     * no effective subscription. Never activates a subscription from initiation alone.
     */
    public UUID attachPendingInitiationInTx(
            UUID tenantId,
            UUID existingSubscriptionId,
            UUID operationId,
            PlanDefinition targetPlan,
            String provider,
            String providerPlanId,
            String providerEnvironment,
            String externalSubscriptionId,
            String providerStatus,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = toUtc(now);
        if (existingSubscriptionId != null) {
            jdbcClient
                    .sql("""
                            UPDATE public.subscriptions
                            SET pending_operation_id = :opId,
                                pending_plan_id = :planId,
                                provider = COALESCE(provider, :provider),
                                provider_plan_id = COALESCE(provider_plan_id, :providerPlanId),
                                provider_environment = COALESCE(provider_environment, :env),
                                external_subscription_id = COALESCE(external_subscription_id, :extSubId),
                                provider_status = :providerStatus,
                                version = version + 1,
                                updated_at = :now
                            WHERE tenant_id = :tenantId AND id = :subId
                            """)
                    .param("opId", operationId)
                    .param("planId", targetPlan.id())
                    .param("provider", provider)
                    .param("providerPlanId", providerPlanId)
                    .param("env", providerEnvironment)
                    .param("extSubId", externalSubscriptionId)
                    .param("providerStatus", providerStatus)
                    .param("now", utcNow)
                    .param("tenantId", tenantId)
                    .param("subId", existingSubscriptionId)
                    .update();
            return existingSubscriptionId;
        }
        UUID newId = UUID.randomUUID();
        jdbcClient
                .sql("""
                        INSERT INTO public.subscriptions (
                            id, tenant_id, plan_id, plan_code_snapshot, plan_version_snapshot,
                            billing_interval, currency, unit_price_paise, pricing_provisional,
                            state, provider, provider_plan_id, provider_environment,
                            external_subscription_id, provider_status,
                            pending_operation_id, pending_plan_id,
                            period_start, period_end, trial_end, grace_end,
                            last_transition_at, last_transition_reason, version,
                            created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :planId, :planCode, :planVer,
                            :interval, :currency, :unitPrice, :provisional,
                            'PENDING_AUTHORIZATION', :provider, :providerPlanId, :env,
                            :extSubId, :providerStatus,
                            :opId, :planId,
                            :now, :periodEnd, NULL, NULL,
                            :now, 'SUBSCRIPTION_INITIATED', 1,
                            :now, :now
                        )
                        """)
                .param("id", newId)
                .param("tenantId", tenantId)
                .param("planId", targetPlan.id())
                .param("planCode", targetPlan.code())
                .param("planVer", targetPlan.version())
                .param("interval", targetPlan.billingInterval().name())
                .param("currency", targetPlan.currency())
                .param("unitPrice", targetPlan.monthlyPricePaise())
                .param("provisional", targetPlan.pricingProvisional())
                .param("provider", provider)
                .param("providerPlanId", providerPlanId)
                .param("env", providerEnvironment)
                .param("extSubId", externalSubscriptionId)
                .param("providerStatus", providerStatus)
                .param("opId", operationId)
                .param("now", utcNow)
                .param("periodEnd", toUtc(now.plusSeconds(86_400L)))
                .update();
        return newId;
    }

    /**
     * Atomically applies a verified paid activation or renewal switching the subscription's
     * active plan snapshot to {@code targetPlan} and clearing pending initiation pointers.
     */
    public Optional<SubscriptionDetailRecord> applyConfirmedActivationWithPlanInTx(
            UUID tenantId,
            UUID subscriptionId,
            long expectedVersion,
            PlanDefinition targetPlan,
            String providerPlanId,
            String providerStatus,
            Instant periodStart,
            Instant periodEnd,
            Instant nextChargeAt,
            String lastProviderPaymentId,
            String reason,
            Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(targetPlan, "targetPlan must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = toUtc(now);
        Optional<SubscriptionDetailRecord> updated = jdbcClient
                .sql("""
                        UPDATE public.subscriptions
                        SET plan_id = :planId,
                            plan_code_snapshot = :planCode,
                            plan_version_snapshot = :planVersion,
                            billing_interval = :interval,
                            currency = :currency,
                            unit_price_paise = :unitPrice,
                            pricing_provisional = :provisional,
                            provider_plan_id = COALESCE(:providerPlanId, provider_plan_id),
                            state = 'ACTIVE',
                            pending_operation_id = NULL,
                            pending_plan_id = NULL,
                            period_start = :periodStart,
                            period_end = :periodEnd,
                            grace_end = NULL,
                            grace_started_at = NULL,
                            renewal_failure_count = 0,
                            next_retry_at = NULL,
                            mandate_status = 'AUTHORIZED',
                            mandate_authorized_at = COALESCE(mandate_authorized_at, :now),
                            mandate_last_error = NULL,
                            next_charge_at = COALESCE(:nextChargeAt, :periodEnd),
                            pre_debit_status = 'NOT_SCHEDULED',
                            pre_debit_scheduled_for = NULL,
                            pre_debit_reference = NULL,
                            last_paid_period_start = :periodStart,
                            last_paid_period_end = :periodEnd,
                            last_provider_payment_id = COALESCE(:lastPaymentId, last_provider_payment_id),
                            provider_status = :providerStatus,
                            last_transition_at = :now,
                            last_transition_reason = :reason,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        RETURNING
                        """ + DETAIL_COLUMNS)
                .param("planId", targetPlan.id())
                .param("planCode", targetPlan.code())
                .param("planVersion", targetPlan.version())
                .param("interval", targetPlan.billingInterval().name())
                .param("currency", targetPlan.currency())
                .param("unitPrice", targetPlan.monthlyPricePaise())
                .param("provisional", targetPlan.pricingProvisional())
                .param("providerPlanId", providerPlanId)
                .param("periodStart", toUtc(periodStart))
                .param("periodEnd", toUtc(periodEnd))
                .param("nextChargeAt", toUtc(nextChargeAt))
                .param("lastPaymentId", lastProviderPaymentId)
                .param("providerStatus", trimTo(providerStatus, 32))
                .param("now", utcNow)
                .param("reason", trimTo(reason, 120))
                .param("tenantId", tenantId)
                .param("id", subscriptionId)
                .param("expectedVersion", expectedVersion)
                .query(SubscriptionJdbcRepository::mapDetailRow)
                .optional();
        if (updated.isPresent()) {
            invalidateTenantAfterCommit(tenantId);
        }
        return updated;
    }

    public int updateMandateStatusInTx(
            UUID tenantId,
            UUID subscriptionId,
            String mandateStatus,
            Instant eventTime,
            String lastError,
            String providerStatus,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.subscriptions
                        SET mandate_status = :mandateStatus,
                            mandate_authorized_at = CASE WHEN :mandateStatus = 'AUTHORIZED'
                                THEN COALESCE(mandate_authorized_at, :eventTime) ELSE mandate_authorized_at END,
                            mandate_failed_at = CASE WHEN :mandateStatus = 'FAILED'
                                THEN :eventTime ELSE mandate_failed_at END,
                            mandate_revoked_at = CASE WHEN :mandateStatus IN ('REVOKED', 'CANCELLED')
                                THEN :eventTime ELSE mandate_revoked_at END,
                            mandate_last_error = :lastError,
                            provider_status = COALESCE(:providerStatus, provider_status),
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("mandateStatus", mandateStatus)
                .param("eventTime", toUtc(eventTime))
                .param("lastError", trimTo(lastError, 160))
                .param("providerStatus", trimTo(providerStatus, 32))
                .param("now", toUtc(now))
                .param("tenantId", tenantId)
                .param("id", subscriptionId)
                .update();
    }

    public int recordRenewalFailureInTx(
            UUID tenantId,
            UUID subscriptionId,
            Instant graceStartedAt,
            Instant graceEnd,
            Instant nextRetryAt,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.subscriptions
                        SET renewal_failure_count = renewal_failure_count + 1,
                            last_renewal_failure_at = :now,
                            grace_started_at = COALESCE(grace_started_at, :graceStartedAt),
                            grace_end = COALESCE(grace_end, :graceEnd),
                            next_retry_at = :nextRetryAt,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId AND id = :id
                        """)
                .param("graceStartedAt", toUtc(graceStartedAt))
                .param("graceEnd", toUtc(graceEnd))
                .param("nextRetryAt", toUtc(nextRetryAt))
                .param("now", toUtc(now))
                .param("tenantId", tenantId)
                .param("id", subscriptionId)
                .update();
    }

    public int markPreDebitQueuedInTx(
            UUID tenantId, UUID subscriptionId, Instant scheduledFor, String reference, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.subscriptions
                        SET pre_debit_status = 'QUEUED',
                            pre_debit_scheduled_for = :scheduledFor,
                            pre_debit_reference = :ref,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND state = 'ACTIVE'
                          AND COALESCE(pre_debit_reference, '') <> :ref
                        """)
                .param("scheduledFor", toUtc(scheduledFor))
                .param("ref", trimTo(reference, 128))
                .param("now", toUtc(now))
                .param("tenantId", tenantId)
                .param("id", subscriptionId)
                .update();
    }

    public List<SubscriptionDetailRecord> findGraceExpiredInTenant(UUID tenantId, Instant now, int limit) {
        return jdbcClient
                .sql("SELECT " + DETAIL_COLUMNS
                        + " FROM public.subscriptions"
                        + " WHERE tenant_id = :tenantId AND state = 'PAST_DUE'"
                        + " AND grace_end IS NOT NULL AND grace_end <= :now"
                        + " ORDER BY grace_end ASC, id ASC LIMIT :limit")
                .param("tenantId", tenantId)
                .param("now", toUtc(now))
                .param("limit", Math.max(1, Math.min(limit, 50)))
                .query(SubscriptionJdbcRepository::mapDetailRow)
                .list();
    }

    public List<SubscriptionDetailRecord> findPreDebitEligibleInTenant(UUID tenantId, Instant windowEnd, int limit) {
        return jdbcClient
                .sql("SELECT " + DETAIL_COLUMNS
                        + " FROM public.subscriptions"
                        + " WHERE tenant_id = :tenantId AND state = 'ACTIVE'"
                        + " AND next_charge_at IS NOT NULL AND next_charge_at <= :windowEnd"
                        + " AND pre_debit_status IN ('NOT_SCHEDULED', 'ELIGIBLE')"
                        + " ORDER BY next_charge_at ASC, id ASC LIMIT :limit")
                .param("tenantId", tenantId)
                .param("windowEnd", toUtc(windowEnd))
                .param("limit", Math.max(1, Math.min(limit, 50)))
                .query(SubscriptionJdbcRepository::mapDetailRow)
                .list();
    }

    /**
     * Optimistically updates subscription lifecycle state inside caller's active tenant transaction.
     * Returns empty if {@code expectedVersion} does not match (stale concurrent writer).
     */
    public Optional<SubscriptionDetailRecord> applyTransitionInTx(TransitionUpdateCommand cmd) {
        Objects.requireNonNull(cmd, "cmd must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(cmd.tenantId());
        OffsetDateTime utcNow = toUtc(cmd.now());
        Optional<SubscriptionDetailRecord> result = jdbcClient
                .sql("""
                        UPDATE public.subscriptions
                        SET state = :newState,
                            period_start = :periodStart,
                            period_end = :periodEnd,
                            trial_end = :trialEnd,
                            grace_end = :graceEnd,
                            last_paid_period_start = :lastPaidStart,
                            last_paid_period_end = :lastPaidEnd,
                            last_provider_payment_id = :lastPaymentId,
                            provider_status = :providerStatus,
                            cancel_at_period_end = :cancelAtPeriodEnd,
                            cancelled_at = :cancelledAt,
                            expired_at = :expiredAt,
                            last_transition_at = :now,
                            last_transition_reason = :reason,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :id
                          AND version = :expectedVersion
                        RETURNING
                        """ + DETAIL_COLUMNS)
                .param("newState", cmd.newState().name())
                .param("periodStart", toUtc(cmd.periodStart()))
                .param("periodEnd", toUtc(cmd.periodEnd()))
                .param("trialEnd", toUtc(cmd.trialEnd()))
                .param("graceEnd", toUtc(cmd.graceEnd()))
                .param("lastPaidStart", toUtc(cmd.lastPaidPeriodStart()))
                .param("lastPaidEnd", toUtc(cmd.lastPaidPeriodEnd()))
                .param("lastPaymentId", cmd.lastProviderPaymentId())
                .param("providerStatus", cmd.providerStatus())
                .param("cancelAtPeriodEnd", cmd.cancelAtPeriodEnd())
                .param("cancelledAt", toUtc(cmd.cancelledAt()))
                .param("expiredAt", toUtc(cmd.expiredAt()))
                .param("now", utcNow)
                .param("reason", trimTo(cmd.reason(), 120))
                .param("tenantId", cmd.tenantId())
                .param("id", cmd.subscriptionId())
                .param("expectedVersion", cmd.expectedVersion())
                .query(SubscriptionJdbcRepository::mapDetailRow)
                .optional();
        if (result.isPresent()) {
            invalidateTenantAfterCommit(cmd.tenantId());
        }
        return result;
    }

    public void insertTermsHistoryInTx(
            UUID tenantId,
            UUID subscriptionId,
            String eventKind,
            PlanDefinition plan,
            Instant periodStart,
            Instant periodEnd,
            String previousState,
            String newState,
            String providerEventRef,
            String actorType,
            String actorId,
            String reason,
            Instant createdAt) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(subscriptionId, "subscriptionId must not be null");
        Objects.requireNonNull(plan, "plan must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        jdbcClient
                .sql("""
                        INSERT INTO public.subscription_terms_history (
                            id, tenant_id, subscription_id, event_kind,
                            plan_id, plan_code, plan_version, billing_interval, currency,
                            base_amount_paise, pricing_provisional,
                            period_start, period_end, previous_state, new_state,
                            provider_event_ref, actor_type, actor_id, reason, created_at
                        ) VALUES (
                            :id, :tenantId, :subId, :eventKind,
                            :planId, :planCode, :planVersion, :interval, :currency,
                            :baseAmount, :provisional,
                            :periodStart, :periodEnd, :prevState, :newState,
                            :providerEventRef, :actorType, :actorId, :reason, :createdAt
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("subId", subscriptionId)
                .param("eventKind", eventKind)
                .param("planId", plan.id())
                .param("planCode", plan.code())
                .param("planVersion", plan.version())
                .param("interval", plan.billingInterval().name())
                .param("currency", plan.currency())
                .param("baseAmount", plan.monthlyPricePaise())
                .param("provisional", plan.pricingProvisional())
                .param("periodStart", toUtc(periodStart))
                .param("periodEnd", toUtc(periodEnd))
                .param("prevState", previousState)
                .param("newState", newState)
                .param("providerEventRef", trimTo(providerEventRef, 128))
                .param("actorType", actorType)
                .param("actorId", actorId)
                .param("reason", trimTo(reason, 160))
                .param("createdAt", toUtc(createdAt))
                .update();
    }

    public List<TermsHistoryRecord> findTermsHistory(UUID tenantId, UUID subscriptionId, int limit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(subscriptionId, "subscriptionId must not be null");
        int capped = Math.max(1, Math.min(limit, 50));
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, subscription_id, event_kind,
                               plan_id, plan_code, plan_version, billing_interval, currency,
                               base_amount_paise, pricing_provisional,
                               period_start, period_end, previous_state, new_state,
                               provider_event_ref, actor_type, actor_id, reason, created_at
                        FROM public.subscription_terms_history
                        WHERE tenant_id = :tenantId AND subscription_id = :subId
                        ORDER BY created_at DESC, id DESC
                        LIMIT :limit
                        """)
                .param("tenantId", tenantId)
                .param("subId", subscriptionId)
                .param("limit", capped)
                .query(SubscriptionJdbcRepository::mapHistoryRow)
                .list();
    }

    private static SubscriptionDetailRecord mapDetailRow(ResultSet rs, int rowNum) throws SQLException {
        return new SubscriptionDetailRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("plan_id", UUID.class),
                rs.getString("plan_code_snapshot"),
                (Integer) rs.getObject("plan_version_snapshot"),
                BillingInterval.parse(rs.getString("billing_interval")),
                rs.getString("currency"),
                (Long) rs.getObject("unit_price_paise"),
                (Integer) rs.getObject("tax_rate_bps"),
                rs.getBoolean("pricing_provisional"),
                SubscriptionState.parse(rs.getString("state")),
                rs.getString("provider"),
                rs.getString("provider_plan_id"),
                rs.getString("provider_environment"),
                rs.getString("external_subscription_id"),
                rs.getString("provider_status"),
                rs.getObject("pending_operation_id", UUID.class),
                rs.getObject("pending_plan_id", UUID.class),
                toInstant(rs.getObject("period_start", OffsetDateTime.class)),
                toInstant(rs.getObject("period_end", OffsetDateTime.class)),
                toInstant(rs.getObject("trial_end", OffsetDateTime.class)),
                toInstant(rs.getObject("grace_end", OffsetDateTime.class)),
                toInstant(rs.getObject("last_paid_period_start", OffsetDateTime.class)),
                toInstant(rs.getObject("last_paid_period_end", OffsetDateTime.class)),
                rs.getString("last_provider_payment_id"),
                rs.getBoolean("cancel_at_period_end"),
                toInstant(rs.getObject("cancelled_at", OffsetDateTime.class)),
                toInstant(rs.getObject("expired_at", OffsetDateTime.class)),
                toInstant(rs.getObject("last_transition_at", OffsetDateTime.class)),
                rs.getString("last_transition_reason"),
                rs.getString("mandate_status"),
                toInstant(rs.getObject("mandate_authorized_at", OffsetDateTime.class)),
                toInstant(rs.getObject("mandate_failed_at", OffsetDateTime.class)),
                toInstant(rs.getObject("mandate_revoked_at", OffsetDateTime.class)),
                rs.getString("mandate_last_error"),
                (Long) rs.getObject("mandate_max_amount_paise"),
                toInstant(rs.getObject("next_charge_at", OffsetDateTime.class)),
                rs.getString("pre_debit_status"),
                toInstant(rs.getObject("pre_debit_notified_at", OffsetDateTime.class)),
                toInstant(rs.getObject("pre_debit_scheduled_for", OffsetDateTime.class)),
                rs.getString("pre_debit_reference"),
                rs.getInt("renewal_failure_count"),
                toInstant(rs.getObject("last_renewal_failure_at", OffsetDateTime.class)),
                toInstant(rs.getObject("next_retry_at", OffsetDateTime.class)),
                toInstant(rs.getObject("grace_started_at", OffsetDateTime.class)),
                rs.getLong("version"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                toInstant(rs.getObject("updated_at", OffsetDateTime.class)));
    }

    private static TermsHistoryRecord mapHistoryRow(ResultSet rs, int rowNum) throws SQLException {
        return new TermsHistoryRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("subscription_id", UUID.class),
                rs.getString("event_kind"),
                rs.getObject("plan_id", UUID.class),
                rs.getString("plan_code"),
                rs.getInt("plan_version"),
                BillingInterval.parse(rs.getString("billing_interval")),
                rs.getString("currency"),
                rs.getLong("base_amount_paise"),
                rs.getBoolean("pricing_provisional"),
                toInstant(rs.getObject("period_start", OffsetDateTime.class)),
                toInstant(rs.getObject("period_end", OffsetDateTime.class)),
                rs.getString("previous_state"),
                rs.getString("new_state"),
                rs.getString("provider_event_ref"),
                rs.getString("actor_type"),
                rs.getString("actor_id"),
                rs.getString("reason"),
                toInstant(rs.getObject("created_at", OffsetDateTime.class)));
    }

    private static OffsetDateTime toUtc(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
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

    private void invalidateTenantAfterCommit(UUID tenantId) {
        EntitlementCacheService cache = entitlementCacheProvider.getIfAvailable();
        if (cache == null || tenantId == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cache.invalidateTenant(tenantId);
                }
            });
        } else {
            cache.invalidateTenant(tenantId);
        }
    }
}
