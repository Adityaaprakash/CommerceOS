package com.commerceos.platformops.internal.entitlement;

import com.commerceos.platformops.application.MerchantSubscriptionDtos.QuotaUsageMetricView;
import com.commerceos.platformops.application.PlanCatalogService;
import com.commerceos.platformops.application.PlanModels.PlanDefinition;
import com.commerceos.platformops.application.PlanModels.PlanEntitlement;
import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import java.math.BigInteger;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Read-only quota telemetry builder combining authoritative {@code public.plans}/{@code entitlements}
 * definitions with live {@code public.usage_counters} and authoritative count fallbacks inside an active
 * tenant-bound transaction.
 */
@Service
public class MerchantQuotaTelemetryService {

    private static final long SOFT_ALERT_PERCENT = 80L;
    private static final int MAX_REPORTED_PERCENT = 999;

    private final TenantDirectory tenantDirectory;
    private final PlanCatalogService planCatalogService;
    private final UsageCounterJdbcRepository usageCounterRepository;
    private final Clock clock;

    public MerchantQuotaTelemetryService(
            TenantDirectory tenantDirectory,
            PlanCatalogService planCatalogService,
            UsageCounterJdbcRepository usageCounterRepository,
            Clock clock) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.planCatalogService = Objects.requireNonNull(planCatalogService, "planCatalogService must not be null");
        this.usageCounterRepository =
                Objects.requireNonNull(usageCounterRepository, "usageCounterRepository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public String readWorkspaceStatus(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantDirectory
                .findTenantById(tenantId)
                .map(TenantRecord::status)
                .map(Enum::name)
                .orElse("UNKNOWN");
    }

    public List<QuotaUsageMetricView> readQuotaMetrics(UUID tenantId, UUID planId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (planId == null) {
            return List.of();
        }
        Optional<PlanDefinition> planOpt = planCatalogService.findPlanById(planId);
        if (planOpt.isEmpty()) {
            return List.of();
        }
        PlanDefinition plan = planOpt.get();
        Instant now = clock.instant();
        String monthPeriod =
                YearMonth.from(now.atZone(resolveTenantZone(tenantId))).toString();

        List<QuotaUsageMetricView> metrics = new ArrayList<>();
        for (QuotaResource resource : QuotaResource.values()) {
            plan.entitlement(resource.planFeatureCode())
                    .ifPresent(entitlement ->
                            metrics.add(buildMeteredMetric(tenantId, resource, entitlement, monthPeriod, now)));
        }

        appendCapabilityMetric(plan, "analytics_retention_days", "Analytics retention", "DAYS", metrics);
        appendCapabilityMetric(plan, "feature_csv_exports", "CSV compliance exports", "BOOLEAN", metrics);
        appendCapabilityMetric(plan, "remove_platform_badge", "White-label storefront", "BOOLEAN", metrics);
        return List.copyOf(metrics);
    }

    private QuotaUsageMetricView buildMeteredMetric(
            UUID tenantId, QuotaResource resource, PlanEntitlement entitlement, String monthPeriod, Instant now) {
        String period = resource.monthly() ? monthPeriod : QuotaResource.PERIOD_LIFETIME;
        long usedValue = resolveUsedValue(tenantId, resource, period, now);
        Long normalizedLimit = normalizeLimit(resource, entitlement.limitValue());
        String unit = resource == QuotaResource.STORAGE_BYTES ? "BYTES" : "COUNT";
        boolean enabled = entitlement.enabled();

        return new QuotaUsageMetricView(
                resource.planFeatureCode(),
                resource.displayName(),
                period,
                usedValue,
                normalizedLimit,
                unit,
                computePercentUsed(usedValue, normalizedLimit, enabled),
                enabled,
                isWarningReached(usedValue, normalizedLimit, enabled),
                isLimitReached(usedValue, normalizedLimit, enabled),
                isExceededAfterDowngrade(usedValue, normalizedLimit, enabled));
    }

    private long resolveUsedValue(UUID tenantId, QuotaResource resource, String period, Instant now) {
        OptionalLong currentOpt = usageCounterRepository.findCurrentUsed(tenantId, resource.counterKey(), period);
        return currentOpt.isPresent()
                ? currentOpt.getAsLong()
                : usageCounterRepository.computeAuthoritativeCount(tenantId, resource, period, now);
    }

    private static Long normalizeLimit(QuotaResource resource, Long rawLimit) {
        if (rawLimit == null) {
            return null;
        }
        return resource == QuotaResource.STORAGE_BYTES ? rawLimit * UsageQuotaPort.BYTES_PER_MIB : rawLimit;
    }

    private static boolean isExceededAfterDowngrade(long usedValue, Long limitValue, boolean enabled) {
        return (!enabled && usedValue > 0L) || (limitValue != null && usedValue > limitValue);
    }

    private static boolean isLimitReached(long usedValue, Long limitValue, boolean enabled) {
        if (!enabled) {
            return usedValue > 0L;
        }
        return limitValue != null && usedValue >= limitValue;
    }

    private static boolean isWarningReached(long usedValue, Long limitValue, boolean enabled) {
        if (!enabled || limitValue == null || limitValue <= 0L) {
            return false;
        }
        return reachesSoftAlert(usedValue, limitValue);
    }

    private static void appendCapabilityMetric(
            PlanDefinition plan, String featureCode, String label, String unit, List<QuotaUsageMetricView> sink) {
        plan.entitlement(featureCode)
                .ifPresent(ent -> sink.add(new QuotaUsageMetricView(
                        featureCode,
                        label,
                        "PLAN",
                        0L,
                        ent.limitValue(),
                        unit,
                        null,
                        ent.enabled(),
                        false,
                        false,
                        false)));
    }

    private ZoneId resolveTenantZone(UUID tenantId) {
        String rawZone = usageCounterRepository.findTenantTimezone(tenantId);
        if (rawZone == null || rawZone.isBlank()) {
            return ZoneOffset.UTC;
        }
        try {
            return ZoneId.of(rawZone.trim());
        } catch (DateTimeException ex) {
            return ZoneOffset.UTC;
        }
    }

    private static Integer computePercentUsed(long usedValue, Long limitValue, boolean enabled) {
        if (limitValue == null) {
            return null;
        }
        if (limitValue <= 0L) {
            return (!enabled || usedValue <= 0L) ? 0 : 100;
        }
        if (usedValue <= 0L) {
            return 0;
        }
        long pct = BigInteger.valueOf(usedValue)
                .multiply(BigInteger.valueOf(100L))
                .divide(BigInteger.valueOf(limitValue))
                .longValue();
        return (int) Math.min(MAX_REPORTED_PERCENT, pct);
    }

    private static boolean reachesSoftAlert(long usedValue, long limitValue) {
        return BigInteger.valueOf(usedValue)
                        .multiply(BigInteger.valueOf(100L))
                        .compareTo(BigInteger.valueOf(limitValue).multiply(BigInteger.valueOf(SOFT_ALERT_PERCENT)))
                >= 0;
    }
}
