package com.commerceos.platformops.internal.plan;

import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Tenant-scoped JDBC repository for {@code public.subscriptions} ({@code FORCE RLS}).
 * Never grants or uses {@code DELETE}; partial unique index guarantees at most one effective
 * ({@code TRIALING}/{@code ACTIVE}/{@code PAST_DUE}) subscription per tenant.
 */
@Repository
public class SubscriptionJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public SubscriptionJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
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

    /**
     * Inserts the initial server-controlled {@code TRIALING} subscription in the caller's active
     * tenant transaction. Returns {@code true} only when a new row was created.
     */
    public boolean ensureInitialTrialSubscription(
            UUID tenantId, UUID planId, Instant periodStart, Instant trialEnd, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(planId, "planId must not be null");
        Objects.requireNonNull(periodStart, "periodStart must not be null");
        Objects.requireNonNull(trialEnd, "trialEnd must not be null");
        Objects.requireNonNull(now, "now must not be null");

        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        int rows = jdbcClient
                .sql("""
                        INSERT INTO public.subscriptions (
                            id, tenant_id, plan_id, state, external_subscription_id,
                            period_start, period_end, trial_end, grace_end, version,
                            created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :planId, 'TRIALING', NULL,
                            :periodStart, :periodEnd, :trialEnd, NULL, 1,
                            :now, :now
                        )
                        ON CONFLICT (tenant_id) WHERE state IN ('TRIALING', 'ACTIVE', 'PAST_DUE')
                        DO NOTHING
                        """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("planId", planId)
                .param("periodStart", OffsetDateTime.ofInstant(periodStart, ZoneOffset.UTC))
                .param("periodEnd", OffsetDateTime.ofInstant(trialEnd, ZoneOffset.UTC))
                .param("trialEnd", OffsetDateTime.ofInstant(trialEnd, ZoneOffset.UTC))
                .param("now", utcNow)
                .update();
        return rows == 1;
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
                                  AND state IN ('TRIALING', 'ACTIVE', 'PAST_DUE')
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
}
