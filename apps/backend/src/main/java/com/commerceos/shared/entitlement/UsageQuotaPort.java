package com.commerceos.shared.entitlement;

import java.time.LocalDate;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Transactional quota reservation, release, storage byte accounting, and plan feature enforcement port.
 *
 * <p>Implementations acquire {@code public.usage_counters} row locks ({@code SELECT ... FOR UPDATE}) inside the
 * active tenant transaction prior to touching domain tables, preventing concurrent quota overshoot and deadlocks.
 */
public interface UsageQuotaPort {

    long BYTES_PER_MIB = 1_048_576L;

    QuotaReservationResult reserveUnits(UUID tenantId, QuotaResource resource, long delta);

    QuotaReservationResult syncAndReserveUnits(
            UUID tenantId, QuotaResource resource, LongSupplier authoritativeBaselineSupplier, long delta);

    long releaseUnits(UUID tenantId, QuotaResource resource, long delta);

    long syncUsageBaseline(UUID tenantId, QuotaResource resource, long authoritativeUsed);

    QuotaReservationResult reserveStorageBytes(
            UUID tenantId, long expectedSizeBytes, LongSupplier expireAndSumActiveBytesSupplier);

    long reconcileStorageBytes(UUID tenantId, long signedDeltaBytes, boolean enforceLimitIfPositive);

    long reapStorageBytes(UUID tenantId, LongSupplier expireAndSumActiveBytesSupplier);

    void ensureDowngradeSafeAcceptSeat(
            UUID tenantId,
            int currentActiveMembers,
            int currentValidPendingInvites,
            LongSupplier authoritativeSeatTotalAfterAcceptSupplier);

    void enforceAnalyticsRetentionWindow(UUID tenantId, LocalDate fromDate, LocalDate toDate);

    void enforceCsvExportAllowed(UUID tenantId);

    boolean canRemovePlatformBadge(UUID tenantId);

    record QuotaReservationResult(
            QuotaResource resource, String period, long usedValue, Long limitValue, boolean warningThresholdReached) {}
}
