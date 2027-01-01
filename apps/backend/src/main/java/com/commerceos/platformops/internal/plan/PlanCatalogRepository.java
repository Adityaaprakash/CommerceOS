package com.commerceos.platformops.internal.plan;

import com.commerceos.platformops.application.BillingInterval;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.application.PlanModels.PlanEntitlement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Read-only JDBC repository querying versioned {@code plans} and {@code entitlements}.
 */
@Repository
public class PlanCatalogRepository {

    private final JdbcClient jdbcClient;

    public PlanCatalogRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
    }

    public List<PlanDefinition> findAllActiveWithEntitlements() {
        List<PlanRow> plans =
                jdbcClient.sql("""
                        SELECT id, code, version, name, monthly_price_paise, currency, status,
                               billing_interval, trial_eligible, pricing_provisional,
                               available_for_new_subscriptions, effective_from, effective_until
                        FROM public.plans
                        WHERE status = 'ACTIVE'
                        ORDER BY monthly_price_paise ASC, code ASC, version DESC
                        """).query(PlanCatalogRepository::mapPlanRow).list();
        return attachEntitlements(plans);
    }

    public Optional<PlanDefinition> findActiveByCode(String code) {
        return findAllActiveWithEntitlements().stream()
                .filter(p -> p.code().equalsIgnoreCase(code))
                .findFirst();
    }

    public Optional<PlanDefinition> findByCodeAndVersion(String code, int version) {
        List<PlanRow> plans = jdbcClient
                .sql("""
                        SELECT id, code, version, name, monthly_price_paise, currency, status,
                               billing_interval, trial_eligible, pricing_provisional,
                               available_for_new_subscriptions, effective_from, effective_until
                        FROM public.plans
                        WHERE upper(code) = upper(:code) AND version = :version
                        """)
                .param("code", code)
                .param("version", version)
                .query(PlanCatalogRepository::mapPlanRow)
                .list();
        return attachEntitlements(plans).stream().findFirst();
    }

    public Optional<PlanDefinition> findById(UUID planId) {
        Objects.requireNonNull(planId, "planId must not be null");
        List<PlanRow> plans = jdbcClient
                .sql("""
                        SELECT id, code, version, name, monthly_price_paise, currency, status,
                               billing_interval, trial_eligible, pricing_provisional,
                               available_for_new_subscriptions, effective_from, effective_until
                        FROM public.plans
                        WHERE id = :id
                        """)
                .param("id", planId)
                .query(PlanCatalogRepository::mapPlanRow)
                .list();
        return attachEntitlements(plans).stream().findFirst();
    }

    private List<PlanDefinition> attachEntitlements(List<PlanRow> plans) {
        if (plans.isEmpty()) {
            return List.of();
        }
        List<UUID> planIds = plans.stream().map(PlanRow::id).toList();
        List<EntitlementRow> entitlements = jdbcClient
                .sql("""
                        SELECT e.plan_id, e.feature_code, e.limit_value, e.enabled
                        FROM public.entitlements e
                        WHERE e.plan_id IN (:planIds)
                        ORDER BY e.feature_code ASC
                        """)
                .param("planIds", planIds)
                .query((rs, rowNum) -> {
                    Object rawLimit = rs.getObject("limit_value");
                    Long limit = rawLimit == null ? null : ((Number) rawLimit).longValue();
                    return new EntitlementRow(
                            rs.getObject("plan_id", UUID.class),
                            rs.getString("feature_code"),
                            limit,
                            rs.getBoolean("enabled"));
                })
                .list();

        Map<UUID, List<PlanEntitlement>> byPlan = new LinkedHashMap<>();
        for (EntitlementRow row : entitlements) {
            byPlan.computeIfAbsent(row.planId(), id -> new ArrayList<>())
                    .add(new PlanEntitlement(row.featureCode(), row.limitValue(), row.enabled()));
        }

        return plans.stream()
                .map(p -> new PlanDefinition(
                        p.id(),
                        p.code(),
                        p.version(),
                        p.name(),
                        p.monthlyPricePaise(),
                        p.currency(),
                        p.status(),
                        List.copyOf(byPlan.getOrDefault(p.id(), List.of())),
                        p.billingInterval(),
                        p.trialEligible(),
                        p.pricingProvisional(),
                        p.availableForNewSubscriptions(),
                        p.effectiveFrom(),
                        p.effectiveUntil()))
                .toList();
    }

    private static PlanRow mapPlanRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        OffsetDateTime effFrom = rs.getObject("effective_from", OffsetDateTime.class);
        OffsetDateTime effUntil = rs.getObject("effective_until", OffsetDateTime.class);
        return new PlanRow(
                rs.getObject("id", UUID.class),
                rs.getString("code"),
                rs.getInt("version"),
                rs.getString("name"),
                rs.getLong("monthly_price_paise"),
                rs.getString("currency"),
                rs.getString("status"),
                BillingInterval.parse(rs.getString("billing_interval")),
                rs.getBoolean("trial_eligible"),
                rs.getBoolean("pricing_provisional"),
                rs.getBoolean("available_for_new_subscriptions"),
                effFrom == null ? null : effFrom.toInstant(),
                effUntil == null ? null : effUntil.toInstant());
    }

    private record PlanRow(
            UUID id,
            String code,
            int version,
            String name,
            long monthlyPricePaise,
            String currency,
            String status,
            BillingInterval billingInterval,
            boolean trialEligible,
            boolean pricingProvisional,
            boolean availableForNewSubscriptions,
            Instant effectiveFrom,
            Instant effectiveUntil) {}

    private record EntitlementRow(UUID planId, String featureCode, Long limitValue, boolean enabled) {}
}
