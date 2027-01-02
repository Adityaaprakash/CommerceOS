package com.commerceos.platformops.internal.entitlement;

import com.commerceos.platformops.application.PlanModels.PlanEntitlement;
import com.commerceos.platformops.application.SubscriptionLifecyclePolicy;
import com.commerceos.platformops.application.SubscriptionState;
import com.commerceos.platformops.internal.entitlement.EntitlementCacheService.PlanMatrixCacheKey;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Authoritative PostgreSQL-backed implementation of {@link EntitlementChecker}.
 * Always fails closed on missing tenant/subscription/plan rows, mismatched tenant context,
 * suspended/restricted tenant status, expired trial/period/grace windows, unverified
 * {@code PENDING_AUTHORIZATION} or {@code PAUSED} states, unknown feature keys, or disabled features.
 */
@Service
public class AuthoritativeEntitlementChecker implements EntitlementChecker {

    public static final String GATE_ENFORCED = "ENFORCED";
    public static final String GATE_TENANT_RESTRICTED = "TENANT_RESTRICTED";
    public static final String GATE_TENANT_SUSPENDED = "TENANT_SUSPENDED";
    public static final String GATE_SUBSCRIPTION_EXPIRED = "SUBSCRIPTION_EXPIRED";
    public static final String GATE_SUBSCRIPTION_INACTIVE = "SUBSCRIPTION_INACTIVE";

    private static final String HEADER_QUERY = """
            SELECT s.id AS subscription_id,
                   s.plan_id AS plan_id,
                   s.state AS subscription_state,
                   s.period_start AS period_start,
                   s.period_end AS period_end,
                   s.trial_end AS trial_end,
                   s.grace_end AS grace_end,
                   s.version AS subscription_version,
                   p.code AS plan_code,
                   p.version AS plan_version,
                   p.status AS plan_status,
                   p.updated_at AS plan_updated_at,
                   (SELECT count(*) FROM public.entitlements e WHERE e.plan_id = p.id) AS entitlement_count,
                   (SELECT max(e.updated_at) FROM public.entitlements e WHERE e.plan_id = p.id)
                       AS entitlement_max_updated_at
            FROM public.subscriptions s
            LEFT JOIN public.plans p ON p.id = s.plan_id
            WHERE s.tenant_id = :tenantId
            ORDER BY CASE
                        WHEN s.state IN ('TRIALING', 'PENDING_AUTHORIZATION', 'ACTIVE', 'PAST_DUE', 'PAUSED') THEN 0
                        ELSE 1
                     END,
                     s.updated_at DESC,
                     s.id DESC
            LIMIT 1
            """;

    private static final String PLAN_ENTITLEMENTS_QUERY = """
            SELECT feature_code, limit_value, enabled
            FROM public.entitlements
            WHERE plan_id = :planId
            ORDER BY feature_code ASC
            """;

    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final JdbcClient jdbcClient;
    private final EntitlementCacheService cacheService;
    private final Clock clock;

    public AuthoritativeEntitlementChecker(
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            JdbcClient jdbcClient,
            EntitlementCacheService cacheService,
            Clock clock) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.cacheService = Objects.requireNonNull(cacheService, "cacheService must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public void requireFeatureEnabled(UUID tenantId, String featureCode) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        String cleanCode = requireNonBlankKey(featureCode, "featureCode");
        PlanEntitlement entitlement = resolveRequiredEntitlement(tenantId, cleanCode);
        if (!entitlement.enabled()) {
            throw CommerceOsException.forbidden(
                    "Feature '" + cleanCode + "' is not enabled on the active subscription plan.");
        }
    }

    @Override
    public void requireWithinLimit(UUID tenantId, String entitlementKey, long requestedUnits) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        String cleanKey = requireNonBlankKey(entitlementKey, "entitlementKey");
        if (requestedUnits < 0L) {
            throw new IllegalArgumentException("requestedUnits must be >= 0");
        }
        PlanEntitlement entitlement = resolveRequiredEntitlement(tenantId, cleanKey);
        if (!entitlement.enabled()) {
            throw CommerceOsException.forbidden(
                    "Feature '" + cleanKey + "' is not enabled on the active subscription plan.");
        }
        Long limitValue = entitlement.limitValue();
        if (limitValue != null && requestedUnits > limitValue) {
            throw CommerceOsException.of(
                    ApiErrorCode.PLAN_LIMIT_REACHED,
                    "Plan quota limit reached for '"
                            + cleanKey
                            + "' (requested "
                            + requestedUnits
                            + ", plan limit "
                            + limitValue
                            + ").");
        }
    }

    @Override
    public void requireActiveEntitlementAccess(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        ResolutionOutcome outcome = resolveSnapshot(tenantId);
        if (!outcome.entitled()) {
            throw outcome.failureException();
        }
    }

    @Override
    public boolean hasFeatureEnabled(UUID tenantId, String featureCode) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        String cleanCode = requireNonBlankKey(featureCode, "featureCode");
        ResolutionOutcome outcome = resolveSnapshot(tenantId);
        if (!outcome.entitled()) {
            return false;
        }
        PlanEntitlement entitlement = outcome.entitlementsByCode().get(cleanCode);
        return entitlement != null && entitlement.enabled();
    }

    @Override
    public String resolveEnforcementGateStatus(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return resolveSnapshot(tenantId).gateStatus();
    }

    private PlanEntitlement resolveRequiredEntitlement(UUID tenantId, String key) {
        ResolutionOutcome outcome = resolveSnapshot(tenantId);
        if (!outcome.entitled()) {
            throw outcome.failureException();
        }
        PlanEntitlement entitlement = outcome.entitlementsByCode().get(key);
        if (entitlement == null) {
            throw CommerceOsException.forbidden(
                    "Entitlement verification failed: feature '" + key + "' is not configured on active plan.");
        }
        return entitlement;
    }

    private ResolutionOutcome resolveSnapshot(UUID tenantId) {
        assertTenantContextCompatible(tenantId);
        Instant now = clock.instant();
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Optional<TenantRecord> tenantOpt = tenantDirectory.findTenantById(tenantId);
            if (tenantOpt.isEmpty()) {
                return ResolutionOutcome.denied(
                        GATE_TENANT_SUSPENDED,
                        CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Workspace tenant was not found."));
            }
            TenantStatus tenantStatus = tenantOpt.get().status();
            if (tenantStatus == TenantStatus.RESTRICTED) {
                return ResolutionOutcome.denied(
                        GATE_TENANT_RESTRICTED,
                        CommerceOsException.of(
                                ApiErrorCode.TENANT_RESTRICTED,
                                "Workspace subscription grace has expired and the store is in restricted mode."));
            }
            if (tenantStatus != TenantStatus.ACTIVE) {
                ApiErrorCode code =
                        tenantStatus == TenantStatus.SUSPENDED ? ApiErrorCode.TENANT_SUSPENDED : ApiErrorCode.FORBIDDEN;
                return ResolutionOutcome.denied(
                        GATE_TENANT_SUSPENDED,
                        CommerceOsException.of(
                                code, "Workspace status '" + tenantStatus.name() + "' cannot access entitlements."));
            }

            List<SubscriptionHeaderRow> rows = jdbcClient
                    .sql(HEADER_QUERY)
                    .param("tenantId", tenantId)
                    .query((rs, rowNum) -> mapHeaderRow(rs))
                    .list();
            if (rows.isEmpty()) {
                return ResolutionOutcome.denied(
                        GATE_SUBSCRIPTION_INACTIVE,
                        CommerceOsException.forbidden(
                                "Entitlement verification failed: no workspace subscription found."));
            }

            SubscriptionHeaderRow sub = rows.getFirst();
            ResolutionOutcome stateFailure = evaluateSubscriptionState(sub, now);
            if (stateFailure != null) {
                return stateFailure;
            }

            if (sub.planId() == null || sub.planStatus() == null || !"ACTIVE".equalsIgnoreCase(sub.planStatus())) {
                return ResolutionOutcome.denied(
                        GATE_SUBSCRIPTION_INACTIVE,
                        CommerceOsException.forbidden(
                                "Entitlement verification failed: referenced subscription plan is missing or inactive."));
            }

            PlanMatrixCacheKey cacheKey = new PlanMatrixCacheKey(
                    sub.planId(),
                    sub.planStatus(),
                    sub.planUpdatedAt(),
                    sub.entitlementCount(),
                    sub.entitlementMaxUpdatedAt());
            Map<String, PlanEntitlement> entitlements =
                    cacheService.getOrLoadPlanMatrix(cacheKey, () -> loadPlanEntitlements(sub.planId()));
            if (entitlements.isEmpty()) {
                return ResolutionOutcome.denied(
                        GATE_SUBSCRIPTION_INACTIVE,
                        CommerceOsException.forbidden(
                                "Entitlement verification failed: active plan defines zero entitlements."));
            }

            return new ResolutionOutcome(true, GATE_ENFORCED, entitlements, null);
        });
    }

    private ResolutionOutcome evaluateSubscriptionState(SubscriptionHeaderRow sub, Instant now) {
        SubscriptionState state;
        try {
            state = SubscriptionState.parse(sub.rawState());
        } catch (IllegalArgumentException ex) {
            return inactiveOutcome("Entitlement verification failed: invalid subscription state.");
        }

        return switch (state) {
            case TRIALING -> evaluateTrialState(state, sub.trialEnd(), now);
            case ACTIVE -> evaluateActiveState(sub.periodEnd(), now);
            case PAST_DUE -> evaluateGraceState(state, sub.graceEnd(), now);
            case PENDING_AUTHORIZATION ->
                inactiveOutcome(
                        "Subscription payment authorization is pending verification and does not grant entitlements.");
            case EXPIRED -> expiredOutcome("Workspace subscription is 'EXPIRED' and cannot access features.");
            case PAUSED, CANCELLED ->
                inactiveOutcome("Workspace subscription is '" + state.name() + "' and cannot access features.");
        };
    }

    private static ResolutionOutcome evaluateTrialState(SubscriptionState state, Instant trialEnd, Instant now) {
        if (trialEnd == null || SubscriptionLifecyclePolicy.isTrialExpired(state, trialEnd, now)) {
            return expiredOutcome("Workspace free trial has ended. Subscribe to continue.");
        }
        return null;
    }

    private static ResolutionOutcome evaluateActiveState(Instant periodEnd, Instant now) {
        if (periodEnd == null || !now.isBefore(periodEnd)) {
            return expiredOutcome("Workspace subscription billing period has ended pending renewal.");
        }
        return null;
    }

    private static ResolutionOutcome evaluateGraceState(SubscriptionState state, Instant graceEnd, Instant now) {
        if (graceEnd == null || SubscriptionLifecyclePolicy.isGraceExpired(state, graceEnd, now)) {
            return expiredOutcome("Workspace billing grace period has expired. Update billing to restore access.");
        }
        return null;
    }

    private static ResolutionOutcome expiredOutcome(String detail) {
        return ResolutionOutcome.denied(GATE_SUBSCRIPTION_EXPIRED, CommerceOsException.forbidden(detail));
    }

    private static ResolutionOutcome inactiveOutcome(String detail) {
        return ResolutionOutcome.denied(GATE_SUBSCRIPTION_INACTIVE, CommerceOsException.forbidden(detail));
    }

    private Map<String, PlanEntitlement> loadPlanEntitlements(UUID planId) {
        Map<String, PlanEntitlement> map = new LinkedHashMap<>();
        jdbcClient
                .sql(PLAN_ENTITLEMENTS_QUERY)
                .param("planId", planId)
                .query((rs, rowNum) -> {
                    Object rawLimit = rs.getObject("limit_value");
                    Long limitValue = rawLimit == null ? null : ((Number) rawLimit).longValue();
                    return new PlanEntitlement(rs.getString("feature_code"), limitValue, rs.getBoolean("enabled"));
                })
                .list()
                .forEach(item -> map.put(item.featureCode(), item));
        return map;
    }

    private static SubscriptionHeaderRow mapHeaderRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new SubscriptionHeaderRow(
                rs.getObject("subscription_id", UUID.class),
                rs.getObject("plan_id", UUID.class),
                rs.getString("subscription_state"),
                toInstant(rs.getObject("period_start", OffsetDateTime.class)),
                toInstant(rs.getObject("period_end", OffsetDateTime.class)),
                toInstant(rs.getObject("trial_end", OffsetDateTime.class)),
                toInstant(rs.getObject("grace_end", OffsetDateTime.class)),
                rs.getLong("subscription_version"),
                rs.getString("plan_code"),
                (Integer) rs.getObject("plan_version"),
                rs.getString("plan_status"),
                toInstant(rs.getObject("plan_updated_at", OffsetDateTime.class)),
                rs.getLong("entitlement_count"),
                toInstant(rs.getObject("entitlement_max_updated_at", OffsetDateTime.class)));
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private static String requireNonBlankKey(String value, String paramName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(paramName + " must not be blank");
        }
        return value.trim();
    }

    private static void assertTenantContextCompatible(UUID tenantId) {
        TenantContextHolder.currentTenantId().ifPresent(bound -> {
            if (!bound.equals(tenantId)) {
                throw CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED,
                        "Requested tenant conflicts with bound request TenantContext.");
            }
        });
        TenantContextHolder.activeTransactionTenantId().ifPresent(txTenant -> {
            if (!txTenant.equals(tenantId)) {
                throw CommerceOsException.of(
                        ApiErrorCode.TENANCY_NOT_RESOLVED, "Requested tenant conflicts with bound transaction tenant.");
            }
        });
    }

    private record SubscriptionHeaderRow(
            UUID subscriptionId,
            UUID planId,
            String rawState,
            Instant periodStart,
            Instant periodEnd,
            Instant trialEnd,
            Instant graceEnd,
            long subscriptionVersion,
            String planCode,
            Integer planVersion,
            String planStatus,
            Instant planUpdatedAt,
            long entitlementCount,
            Instant entitlementMaxUpdatedAt) {}

    private record ResolutionOutcome(
            boolean entitled,
            String gateStatus,
            Map<String, PlanEntitlement> entitlementsByCode,
            CommerceOsException failureException) {

        static ResolutionOutcome denied(String gateStatus, CommerceOsException ex) {
            return new ResolutionOutcome(false, gateStatus, Map.of(), ex);
        }
    }
}
