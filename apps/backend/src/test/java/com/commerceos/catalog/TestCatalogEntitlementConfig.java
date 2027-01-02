package com.commerceos.catalog;

import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Isolated test-only entitlement fixture used strictly by catalog integration suites
 * to test CRUD, variant/media flows, concurrency, and tenant isolation without replacing the
 * fail-closed production {@code FailClosedEntitlementChecker}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestCatalogEntitlementConfig {

    @Bean
    @Primary
    public TestEntitlementFixture testCatalogEntitlementChecker() {
        return new TestEntitlementFixture();
    }

    @Bean
    @Primary
    public UsageQuotaPort testCatalogUsageQuotaPort(
            TestEntitlementFixture fixture,
            TenantTransactionExecutor tenantTxExecutor,
            JdbcClient jdbcClient,
            Clock clock) {
        return new TestFixtureUsageQuotaPort(fixture, tenantTxExecutor, jdbcClient, clock);
    }

    public static final class TestFixtureUsageQuotaPort implements UsageQuotaPort {

        private final TestEntitlementFixture fixture;
        private final TenantTransactionExecutor tenantTxExecutor;
        private final JdbcClient jdbcClient;
        private final Clock clock;

        public TestFixtureUsageQuotaPort(
                TestEntitlementFixture fixture,
                TenantTransactionExecutor tenantTxExecutor,
                JdbcClient jdbcClient,
                Clock clock) {
            this.fixture = fixture;
            this.tenantTxExecutor = tenantTxExecutor;
            this.jdbcClient = jdbcClient;
            this.clock = clock;
        }

        @Override
        public QuotaReservationResult reserveUnits(UUID tenantId, QuotaResource resource, long delta) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                String period = resolvePeriod(resource, clock.instant());
                long current = ensureAndLock(tenantId, resource.counterKey(), period, clock.instant());
                long next = current + delta;
                checkResourceLimit(tenantId, resource, next);
                updateCounter(tenantId, resource.counterKey(), period, next, clock.instant());
                return new QuotaReservationResult(resource, period, next, null, false);
            });
        }

        @Override
        public QuotaReservationResult syncAndReserveUnits(
                UUID tenantId, QuotaResource resource, LongSupplier authoritativeBaselineSupplier, long delta) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                String period = resolvePeriod(resource, clock.instant());
                ensureAndLock(tenantId, resource.counterKey(), period, clock.instant());
                long baseline = Math.max(0L, authoritativeBaselineSupplier.getAsLong());
                long next = baseline + delta;
                if (delta > 0) {
                    checkResourceLimit(tenantId, resource, next);
                }
                updateCounter(tenantId, resource.counterKey(), period, next, clock.instant());
                return new QuotaReservationResult(resource, period, next, null, false);
            });
        }

        @Override
        public long releaseUnits(UUID tenantId, QuotaResource resource, long delta) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                String period = resolvePeriod(resource, clock.instant());
                long current = ensureAndLock(tenantId, resource.counterKey(), period, clock.instant());
                long next = Math.max(0L, current - Math.max(0L, delta));
                updateCounter(tenantId, resource.counterKey(), period, next, clock.instant());
                return next;
            });
        }

        @Override
        public long syncUsageBaseline(UUID tenantId, QuotaResource resource, long authoritativeUsed) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                String period = resolvePeriod(resource, clock.instant());
                ensureAndLock(tenantId, resource.counterKey(), period, clock.instant());
                long clamped = Math.max(0L, authoritativeUsed);
                updateCounter(tenantId, resource.counterKey(), period, clamped, clock.instant());
                return clamped;
            });
        }

        @Override
        public QuotaReservationResult reserveStorageBytes(
                UUID tenantId, long expectedSizeBytes, LongSupplier expireAndSumActiveBytesSupplier) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                ensureAndLock(
                        tenantId,
                        QuotaResource.STORAGE_BYTES.counterKey(),
                        QuotaResource.PERIOD_LIFETIME,
                        clock.instant());
                long occupied = Math.max(0L, expireAndSumActiveBytesSupplier.getAsLong());
                long candidateBytes = occupied + expectedSizeBytes;
                long candidateMiB = (candidateBytes - 1L) / BYTES_PER_MIB + 1L;
                fixture.requireWithinLimit(tenantId, QuotaResource.STORAGE_BYTES.planFeatureCode(), candidateMiB);
                updateCounter(
                        tenantId,
                        QuotaResource.STORAGE_BYTES.counterKey(),
                        QuotaResource.PERIOD_LIFETIME,
                        candidateBytes,
                        clock.instant());
                return new QuotaReservationResult(
                        QuotaResource.STORAGE_BYTES, QuotaResource.PERIOD_LIFETIME, candidateBytes, null, false);
            });
        }

        @Override
        public long reconcileStorageBytes(UUID tenantId, long signedDeltaBytes, boolean enforceLimitIfPositive) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                long current = ensureAndLock(
                        tenantId,
                        QuotaResource.STORAGE_BYTES.counterKey(),
                        QuotaResource.PERIOD_LIFETIME,
                        clock.instant());
                long next = Math.max(0L, current + signedDeltaBytes);
                if (enforceLimitIfPositive && signedDeltaBytes > 0) {
                    long candidateMiB = (next - 1L) / BYTES_PER_MIB + 1L;
                    fixture.requireWithinLimit(tenantId, QuotaResource.STORAGE_BYTES.planFeatureCode(), candidateMiB);
                }
                updateCounter(
                        tenantId,
                        QuotaResource.STORAGE_BYTES.counterKey(),
                        QuotaResource.PERIOD_LIFETIME,
                        next,
                        clock.instant());
                return next;
            });
        }

        @Override
        public long reapStorageBytes(UUID tenantId, LongSupplier expireAndSumActiveBytesSupplier) {
            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                ensureAndLock(
                        tenantId,
                        QuotaResource.STORAGE_BYTES.counterKey(),
                        QuotaResource.PERIOD_LIFETIME,
                        clock.instant());
                long occupied = Math.max(0L, expireAndSumActiveBytesSupplier.getAsLong());
                updateCounter(
                        tenantId,
                        QuotaResource.STORAGE_BYTES.counterKey(),
                        QuotaResource.PERIOD_LIFETIME,
                        occupied,
                        clock.instant());
                return occupied;
            });
        }

        @Override
        public void ensureDowngradeSafeAcceptSeat(
                UUID tenantId,
                int currentActiveMembers,
                int currentValidPendingInvites,
                LongSupplier authoritativeSeatTotalAfterAcceptSupplier) {
            authoritativeSeatTotalAfterAcceptSupplier.getAsLong();
        }

        @Override
        public void enforceAnalyticsRetentionWindow(UUID tenantId, LocalDate fromDate, LocalDate toDate) {}

        @Override
        public void enforceCsvExportAllowed(UUID tenantId) {}

        @Override
        public boolean canRemovePlatformBadge(UUID tenantId) {
            return false;
        }

        private void checkResourceLimit(UUID tenantId, QuotaResource resource, long candidateTotal) {
            switch (resource) {
                case ADDONS -> fixture.requireFeatureEnabled(tenantId, "feature_addons_enabled");
                case PRODUCTS, SKUS -> fixture.requireWithinLimit(tenantId, resource.planFeatureCode(), candidateTotal);
                default -> {
                    // Non-catalog quotas (e.g. staff invitations/coupons/orders inside catalog test suites)
                    // are not constrained by TestEntitlementFixture's catalog-only overrides.
                }
            }
        }

        private String resolvePeriod(QuotaResource resource, Instant now) {
            return resource.monthly()
                    ? YearMonth.from(now.atZone(ZoneOffset.UTC)).toString()
                    : QuotaResource.PERIOD_LIFETIME;
        }

        private long ensureAndLock(UUID tenantId, String key, String period, Instant now) {
            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            OffsetDateTime utcNow = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            jdbcClient
                    .sql("""
                            INSERT INTO public.usage_counters (
                                tenant_id, entitlement_key, period, used_value, updated_at
                            ) VALUES (
                                :tenantId, :key, :period, 0, :now
                            )
                            ON CONFLICT (tenant_id, entitlement_key, period) DO NOTHING
                            """)
                    .param("tenantId", tenantId)
                    .param("key", key)
                    .param("period", period)
                    .param("now", utcNow)
                    .update();
            return jdbcClient
                    .sql("""
                            SELECT used_value
                            FROM public.usage_counters
                            WHERE tenant_id = :tenantId AND entitlement_key = :key AND period = :period
                            FOR UPDATE
                            """)
                    .param("tenantId", tenantId)
                    .param("key", key)
                    .param("period", period)
                    .query(Long.class)
                    .single();
        }

        private void updateCounter(UUID tenantId, String key, String period, long usedValue, Instant now) {
            tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
            jdbcClient
                    .sql("""
                            UPDATE public.usage_counters
                            SET used_value = :usedValue, updated_at = :now
                            WHERE tenant_id = :tenantId AND entitlement_key = :key AND period = :period
                            """)
                    .param("tenantId", tenantId)
                    .param("key", key)
                    .param("period", period)
                    .param("usedValue", usedValue)
                    .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .update();
        }
    }

    public static final class TestEntitlementFixture implements EntitlementChecker {

        private final Map<UUID, Long> customMaxProducts = new ConcurrentHashMap<>();
        private final Map<UUID, Long> customMaxSkus = new ConcurrentHashMap<>();
        private final Map<UUID, Long> customMaxStorageMb = new ConcurrentHashMap<>();
        private final Map<UUID, Boolean> customAddonsEnabled = new ConcurrentHashMap<>();

        public void setProductLimitOverride(UUID tenantId, long maxUnits) {
            customMaxProducts.put(tenantId, maxUnits);
        }

        public void setSkuLimitOverride(UUID tenantId, long maxUnits) {
            customMaxSkus.put(tenantId, maxUnits);
        }

        public void setStorageMbLimitOverride(UUID tenantId, long maxUnits) {
            customMaxStorageMb.put(tenantId, maxUnits);
        }

        public void setAddonsEnabledOverride(UUID tenantId, boolean enabled) {
            customAddonsEnabled.put(tenantId, enabled);
        }

        public void clearOverrides() {
            customMaxProducts.clear();
            customMaxSkus.clear();
            customMaxStorageMb.clear();
            customAddonsEnabled.clear();
        }

        @Override
        public void requireFeatureEnabled(UUID tenantId, String featureCode) {
            if ("feature_addons_enabled".equals(featureCode)) {
                if (customAddonsEnabled.getOrDefault(tenantId, Boolean.TRUE)) {
                    return;
                }
                throw CommerceOsException.forbidden("Add-ons feature is disabled in catalog test fixture.");
            }
            throw CommerceOsException.forbidden("Feature access is not enabled in catalog test fixture.");
        }

        @Override
        public void requireWithinLimit(UUID tenantId, String entitlementKey, long requestedUnits) {
            long limit = switch (entitlementKey) {
                case "max_products" -> customMaxProducts.getOrDefault(tenantId, 100L);
                case "max_skus" -> customMaxSkus.getOrDefault(tenantId, 200L);
                case "max_storage_mb" -> customMaxStorageMb.getOrDefault(tenantId, 500L);
                default ->
                    throw CommerceOsException.forbidden(
                            "Unsupported entitlement key in catalog test fixture: " + entitlementKey);
            };
            if (requestedUnits > limit) {
                throw CommerceOsException.forbidden("Test entitlement limit exceeded for " + entitlementKey + ".");
            }
        }

        @Override
        public void requireActiveEntitlementAccess(UUID tenantId) {}

        @Override
        public boolean hasFeatureEnabled(UUID tenantId, String featureCode) {
            return "feature_addons_enabled".equals(featureCode)
                    && customAddonsEnabled.getOrDefault(tenantId, Boolean.TRUE);
        }

        @Override
        public String resolveEnforcementGateStatus(UUID tenantId) {
            return "ENFORCED";
        }
    }
}
