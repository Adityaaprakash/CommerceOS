package com.commerceos.platformops.internal.entitlement;

import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Reconciles {@code public.usage_counters} rows against authoritative domain table counts for a tenant
 * using deterministic {@code (entitlement_key ASC, period ASC)} row locking.
 */
@Service
public class UsageCounterReconciliationService {

    private static final ZoneId DEFAULT_TENANT_ZONE = ZoneId.of("Asia/Kolkata");

    private final UsageCounterJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final Clock clock;

    public UsageCounterReconciliationService(
            UsageCounterJdbcRepository repository, TenantTransactionExecutor tenantTxExecutor, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public Map<QuotaResource, Long> reconcileAllForTenant(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant now = clock.instant();
            ZoneId zoneId = resolveZone(tenantId);
            String currentMonthPeriod = YearMonth.from(now.atZone(zoneId)).toString();

            QuotaResource[] ordered = QuotaResource.values().clone();
            Arrays.sort(ordered, Comparator.comparing(QuotaResource::counterKey));

            Map<QuotaResource, Long> reconciled = new EnumMap<>(QuotaResource.class);
            for (QuotaResource resource : ordered) {
                String period = resource.monthly() ? currentMonthPeriod : QuotaResource.PERIOD_LIFETIME;
                repository.ensureAndLockCounter(tenantId, resource.counterKey(), period, now);
                long actual = repository.computeAuthoritativeCount(tenantId, resource, period, now);
                repository.updateCounter(tenantId, resource.counterKey(), period, actual, now);
                reconciled.put(resource, actual);
            }
            return reconciled;
        });
    }

    private ZoneId resolveZone(UUID tenantId) {
        try {
            return ZoneId.of(repository.findTenantTimezone(tenantId).trim());
        } catch (DateTimeException ex) {
            return DEFAULT_TENANT_ZONE;
        }
    }
}
