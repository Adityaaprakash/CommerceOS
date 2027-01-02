package com.commerceos.platformops.internal.entitlement;

import com.commerceos.platformops.internal.entitlement.UsageCounterJdbcRepository.TenantPolicySnapshot;
import com.commerceos.shared.entitlement.EntitlementChecker;
import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.springframework.stereotype.Service;

@Service
public class AuthoritativeUsageQuotaService implements UsageQuotaPort {

    private static final ZoneId DEFAULT_TENANT_ZONE = ZoneId.of("Asia/Kolkata");
    private static final long SOFT_ALERT_PERCENT = 80L;

    private final EntitlementChecker entitlementChecker;
    private final UsageCounterJdbcRepository repository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final Clock clock;

    public AuthoritativeUsageQuotaService(
            EntitlementChecker entitlementChecker,
            UsageCounterJdbcRepository repository,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock) {
        this.entitlementChecker = Objects.requireNonNull(entitlementChecker, "entitlementChecker must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public QuotaReservationResult reserveUnits(UUID tenantId, QuotaResource resource, long delta) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(resource, "resource must not be null");
        if (resource == QuotaResource.STORAGE_BYTES) {
            throw new IllegalArgumentException("Use reserveStorageBytes for storage byte reservations.");
        }
        if (delta < 1) {
            throw new IllegalArgumentException("delta must be positive");
        }
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            entitlementChecker.requireActiveEntitlementAccess(tenantId);
            Instant now = clock.instant();
            String period = resolvePeriod(tenantId, resource, now);
            // Lock usage_counters (Level 3) deterministically before modifying domain rows (Level 4).
            long currentUsed = repository.ensureAndLockCounter(tenantId, resource.counterKey(), period, now);
            long candidateTotal = Math.addExact(currentUsed, delta);
            enforceWithinPlanLimit(tenantId, resource, candidateTotal);
            repository.updateCounter(tenantId, resource.counterKey(), period, candidateTotal, now);
            Long limitValue = resolveLimitValue(tenantId, resource);
            return new QuotaReservationResult(
                    resource, period, candidateTotal, limitValue, isWarningReached(candidateTotal, limitValue));
        });
    }

    @Override
    public QuotaReservationResult syncAndReserveUnits(
            UUID tenantId, QuotaResource resource, LongSupplier authoritativeBaselineSupplier, long delta) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(resource, "resource must not be null");
        Objects.requireNonNull(authoritativeBaselineSupplier, "authoritativeBaselineSupplier must not be null");
        if (resource == QuotaResource.STORAGE_BYTES) {
            throw new IllegalArgumentException("Use reserveStorageBytes for storage byte reservations.");
        }
        if (delta < 0) {
            throw new IllegalArgumentException("delta must not be negative");
        }
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            if (delta > 0) {
                entitlementChecker.requireActiveEntitlementAccess(tenantId);
            }
            Instant now = clock.instant();
            String period = resolvePeriod(tenantId, resource, now);
            repository.ensureAndLockCounter(tenantId, resource.counterKey(), period, now);
            long baseline = Math.max(0L, authoritativeBaselineSupplier.getAsLong());
            long candidateTotal = Math.addExact(baseline, delta);
            if (delta > 0) {
                enforceWithinPlanLimit(tenantId, resource, candidateTotal);
            }
            repository.updateCounter(tenantId, resource.counterKey(), period, candidateTotal, now);
            Long limitValue = resolveLimitValue(tenantId, resource);
            return new QuotaReservationResult(
                    resource, period, candidateTotal, limitValue, isWarningReached(candidateTotal, limitValue));
        });
    }

    @Override
    public long releaseUnits(UUID tenantId, QuotaResource resource, long delta) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(resource, "resource must not be null");
        if (resource == QuotaResource.STORAGE_BYTES) {
            throw new IllegalArgumentException("Use reconcileStorageBytes for storage byte updates.");
        }
        long releaseAmount = Math.max(0L, delta);
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant now = clock.instant();
            String period = resolvePeriod(tenantId, resource, now);
            long currentUsed = repository.ensureAndLockCounter(tenantId, resource.counterKey(), period, now);
            long nextUsed = Math.max(0L, currentUsed - releaseAmount);
            repository.updateCounter(tenantId, resource.counterKey(), period, nextUsed, now);
            return nextUsed;
        });
    }

    @Override
    public long syncUsageBaseline(UUID tenantId, QuotaResource resource, long authoritativeUsed) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(resource, "resource must not be null");
        long clamped = Math.max(0L, authoritativeUsed);
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant now = clock.instant();
            String period = resolvePeriod(tenantId, resource, now);
            repository.ensureAndLockCounter(tenantId, resource.counterKey(), period, now);
            repository.updateCounter(tenantId, resource.counterKey(), period, clamped, now);
            return clamped;
        });
    }

    @Override
    public QuotaReservationResult reserveStorageBytes(
            UUID tenantId, long expectedSizeBytes, LongSupplier expireAndSumActiveBytesSupplier) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(expireAndSumActiveBytesSupplier, "expireAndSumActiveBytesSupplier must not be null");
        if (expectedSizeBytes < 1) {
            throw new IllegalArgumentException("expectedSizeBytes must be positive");
        }
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            entitlementChecker.requireActiveEntitlementAccess(tenantId);
            Instant now = clock.instant();
            repository.ensureAndLockCounter(
                    tenantId, QuotaResource.STORAGE_BYTES.counterKey(), QuotaResource.PERIOD_LIFETIME, now);
            long occupiedBytes = Math.max(0L, expireAndSumActiveBytesSupplier.getAsLong());
            long candidateBytes = Math.addExact(occupiedBytes, expectedSizeBytes);
            long candidateMiB = toCeilingMiB(candidateBytes);
            entitlementChecker.requireWithinLimit(
                    tenantId, QuotaResource.STORAGE_BYTES.planFeatureCode(), candidateMiB);
            Long limitMb = resolveLimitValue(tenantId, QuotaResource.STORAGE_BYTES);
            Long limitBytes = limitMb == null ? null : Math.multiplyExact(limitMb, BYTES_PER_MIB);
            if (limitBytes != null && candidateBytes > limitBytes) {
                throw CommerceOsException.of(
                        ApiErrorCode.PLAN_LIMIT_REACHED,
                        "Media storage quota reached (" + limitMb + " MB plan limit).");
            }
            repository.updateCounter(
                    tenantId,
                    QuotaResource.STORAGE_BYTES.counterKey(),
                    QuotaResource.PERIOD_LIFETIME,
                    candidateBytes,
                    now);
            return new QuotaReservationResult(
                    QuotaResource.STORAGE_BYTES,
                    QuotaResource.PERIOD_LIFETIME,
                    candidateBytes,
                    limitBytes,
                    isWarningReached(candidateBytes, limitBytes));
        });
    }

    @Override
    public long reconcileStorageBytes(UUID tenantId, long signedDeltaBytes, boolean enforceLimitIfPositive) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant now = clock.instant();
            long currentBytes = repository.ensureAndLockCounter(
                    tenantId, QuotaResource.STORAGE_BYTES.counterKey(), QuotaResource.PERIOD_LIFETIME, now);
            long nextBytes = Math.max(0L, currentBytes + signedDeltaBytes);
            if (enforceLimitIfPositive && signedDeltaBytes > 0) {
                entitlementChecker.requireActiveEntitlementAccess(tenantId);
                long requiredMiB = toCeilingMiB(nextBytes);
                if (requiredMiB > 0) {
                    entitlementChecker.requireWithinLimit(
                            tenantId, QuotaResource.STORAGE_BYTES.planFeatureCode(), requiredMiB);
                }
            }
            repository.updateCounter(
                    tenantId, QuotaResource.STORAGE_BYTES.counterKey(), QuotaResource.PERIOD_LIFETIME, nextBytes, now);
            return nextBytes;
        });
    }

    @Override
    public long reapStorageBytes(UUID tenantId, LongSupplier expireAndSumActiveBytesSupplier) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(expireAndSumActiveBytesSupplier, "expireAndSumActiveBytesSupplier must not be null");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant now = clock.instant();
            repository.ensureAndLockCounter(
                    tenantId, QuotaResource.STORAGE_BYTES.counterKey(), QuotaResource.PERIOD_LIFETIME, now);
            long occupiedBytes = Math.max(0L, expireAndSumActiveBytesSupplier.getAsLong());
            repository.updateCounter(
                    tenantId,
                    QuotaResource.STORAGE_BYTES.counterKey(),
                    QuotaResource.PERIOD_LIFETIME,
                    occupiedBytes,
                    now);
            return occupiedBytes;
        });
    }

    @Override
    public void ensureDowngradeSafeAcceptSeat(
            UUID tenantId,
            int currentActiveMembers,
            int currentValidPendingInvites,
            LongSupplier authoritativeSeatTotalAfterAcceptSupplier) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(
                authoritativeSeatTotalAfterAcceptSupplier,
                "authoritativeSeatTotalAfterAcceptSupplier must not be null");
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            entitlementChecker.requireActiveEntitlementAccess(tenantId);
            Instant now = clock.instant();
            repository.ensureAndLockCounter(
                    tenantId, QuotaResource.STAFF_SEATS.counterKey(), QuotaResource.PERIOD_LIFETIME, now);
            // Accepting a pre-existing invitation increases ACTIVE memberships by +1 while consuming its pending slot.
            // If the workspace downgraded below its current ACTIVE membership count, block activating another member.
            long projectedActiveMembers = (long) Math.max(0, currentActiveMembers) + 1L;
            enforceWithinPlanLimit(tenantId, QuotaResource.STAFF_SEATS, projectedActiveMembers);
            long syncedTotalAfterAccept = Math.max(0L, authoritativeSeatTotalAfterAcceptSupplier.getAsLong());
            repository.updateCounter(
                    tenantId,
                    QuotaResource.STAFF_SEATS.counterKey(),
                    QuotaResource.PERIOD_LIFETIME,
                    syncedTotalAfterAccept,
                    now);
            return null;
        });
    }

    @Override
    public void enforceAnalyticsRetentionWindow(UUID tenantId, LocalDate fromDate, LocalDate toDate) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantPolicySnapshot snapshot =
                    requireReadablePolicySnapshot(tenantId, "analytics_retention_days", "Historical analytics");
            if (!Boolean.TRUE.equals(snapshot.featureEnabled()) || snapshot.limitValue() == null) {
                throw CommerceOsException.of(
                        ApiErrorCode.FORBIDDEN, "Analytics reporting is not enabled on the current subscription plan.");
            }
            long retentionDays = Math.max(1L, snapshot.limitValue());
            ZoneId zoneId = safeZone(snapshot.timezone());
            LocalDate today = LocalDate.now(clock.withZone(zoneId));
            LocalDate earliestAllowed = today.minusDays(retentionDays);
            if (fromDate != null && fromDate.isBefore(earliestAllowed)) {
                throw CommerceOsException.of(
                        ApiErrorCode.PLAN_LIMIT_REACHED,
                        "Your "
                                + snapshot.planCode()
                                + " plan retains analytics history for "
                                + retentionDays
                                + " days (earliest permitted start date: "
                                + earliestAllowed
                                + "). Upgrade to access older data.");
            }
            return null;
        });
    }

    @Override
    public void enforceCsvExportAllowed(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            TenantPolicySnapshot snapshot =
                    requireReadablePolicySnapshot(tenantId, "feature_csv_exports", "CSV export");
            if (!Boolean.TRUE.equals(snapshot.featureEnabled())) {
                throw CommerceOsException.of(
                        ApiErrorCode.FORBIDDEN, "CSV export is not enabled on the current subscription plan.");
            }
            return null;
        });
    }

    @Override
    public boolean canRemovePlatformBadge(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Optional<TenantPolicySnapshot> opt = repository.findTenantPolicySnapshot(tenantId, "remove_platform_badge");
            if (opt.isEmpty()) {
                return false;
            }
            TenantPolicySnapshot snapshot = opt.get();
            if (snapshot.tenantStatus() == TenantStatus.SUSPENDED
                    || snapshot.tenantStatus() == TenantStatus.ARCHIVED
                    || snapshot.planCode() == null) {
                return false;
            }
            return Boolean.TRUE.equals(snapshot.featureEnabled());
        });
    }

    private void enforceWithinPlanLimit(UUID tenantId, QuotaResource resource, long candidateTotal) {
        if (!entitlementChecker.hasFeatureEnabled(tenantId, resource.planFeatureCode())) {
            entitlementChecker.requireFeatureEnabled(tenantId, resource.planFeatureCode());
        }
        entitlementChecker.requireWithinLimit(tenantId, resource.planFeatureCode(), candidateTotal);
    }

    private TenantPolicySnapshot requireReadablePolicySnapshot(
            UUID tenantId, String featureCode, String operationName) {
        TenantPolicySnapshot snapshot = repository
                .findTenantPolicySnapshot(tenantId, featureCode)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant workspace was not found."));
        if (snapshot.tenantStatus() == TenantStatus.SUSPENDED || snapshot.tenantStatus() == TenantStatus.ARCHIVED) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANT_SUSPENDED,
                    operationName + " is unavailable while workspace status is " + snapshot.tenantStatus() + ".");
        }
        if (snapshot.planCode() == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.FORBIDDEN, operationName + " requires an initialized subscription plan.");
        }
        return snapshot;
    }

    private String resolvePeriod(UUID tenantId, QuotaResource resource, Instant now) {
        if (!resource.monthly()) {
            return QuotaResource.PERIOD_LIFETIME;
        }
        String rawZone = repository.findTenantTimezone(tenantId);
        return YearMonth.from(now.atZone(safeZone(rawZone))).toString();
    }

    private Long resolveLimitValue(UUID tenantId, QuotaResource resource) {
        return repository
                .findTenantPolicySnapshot(tenantId, resource.planFeatureCode())
                .map(TenantPolicySnapshot::limitValue)
                .orElse(null);
    }

    private static ZoneId safeZone(String rawZone) {
        if (rawZone == null || rawZone.isBlank()) {
            return DEFAULT_TENANT_ZONE;
        }
        try {
            return ZoneId.of(rawZone.trim());
        } catch (DateTimeException ex) {
            return DEFAULT_TENANT_ZONE;
        }
    }

    private static long toCeilingMiB(long bytes) {
        if (bytes <= 0L) {
            return 0L;
        }
        return (bytes - 1L) / BYTES_PER_MIB + 1L;
    }

    private static boolean isWarningReached(long used, Long limit) {
        if (limit == null || limit <= 0L) {
            return false;
        }
        try {
            return Math.multiplyExact(used, 100L) >= Math.multiplyExact(limit, SOFT_ALERT_PERCENT);
        } catch (ArithmeticException overflow) {
            return true;
        }
    }
}
