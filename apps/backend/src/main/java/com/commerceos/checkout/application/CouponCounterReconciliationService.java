package com.commerceos.checkout.application;

import com.commerceos.checkout.domain.Coupon;
import com.commerceos.checkout.domain.CouponCounter;
import com.commerceos.checkout.internal.persistence.CouponCounterJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponRedemptionJdbcRepository;
import com.commerceos.checkout.internal.persistence.CouponRedemptionJdbcRepository.RedemptionCountSummary;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Snapshot-consistent coupon counter vs. redemption reconciliation service running under
 * PostgreSQL {@code REPEATABLE READ} without mutating or concealing counter drift.
 */
@Service
public class CouponCounterReconciliationService {

    public record CouponDriftEntry(
            UUID couponId,
            String scope,
            String detail,
            int counterReserved,
            int ledgerReserved,
            int counterRedeemed,
            int ledgerRedeemed,
            int counterOverage,
            int ledgerOverage) {}

    public record CouponReconciliationReport(
            UUID tenantId, boolean healthy, int checkedCoupons, List<CouponDriftEntry> discrepancies) {}

    private final CouponJdbcRepository couponRepository;
    private final CouponCounterJdbcRepository counterRepository;
    private final CouponRedemptionJdbcRepository redemptionRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MeterRegistry meterRegistry;

    public CouponCounterReconciliationService(
            CouponJdbcRepository couponRepository,
            CouponCounterJdbcRepository counterRepository,
            CouponRedemptionJdbcRepository redemptionRepository,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.couponRepository = Objects.requireNonNull(couponRepository, "couponRepository must not be null");
        this.counterRepository = Objects.requireNonNull(counterRepository, "counterRepository must not be null");
        this.redemptionRepository =
                Objects.requireNonNull(redemptionRepository, "redemptionRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.meterRegistry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
    }

    public CouponReconciliationReport reconcileCoupon(UUID tenantId, UUID couponId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(couponId, "couponId must not be null");
        return tenantTxExecutor.executeInTenantRepeatableReadTransaction(tenantId, () -> {
            Coupon coupon = couponRepository
                    .findById(tenantId, couponId)
                    .orElseThrow(
                            () -> com.commerceos.shared.error.CommerceOsException.notFound("Coupon was not found."));
            List<CouponDriftEntry> drift = new ArrayList<>();
            reconcileSingleCoupon(tenantId, coupon, drift);
            recordMetric(drift.size());
            return new CouponReconciliationReport(tenantId, drift.isEmpty(), 1, List.copyOf(drift));
        });
    }

    private void reconcileSingleCoupon(UUID tenantId, Coupon coupon, List<CouponDriftEntry> drift) {
        CouponCounter global =
                counterRepository.findGlobalCounter(tenantId, coupon.id()).orElse(null);
        RedemptionCountSummary globalLedger = redemptionRepository.summarizeByCoupon(tenantId, coupon.id());
        if (global == null) {
            drift.add(new CouponDriftEntry(
                    coupon.id(),
                    "GLOBAL",
                    "MISSING_GLOBAL_COUNTER",
                    0,
                    globalLedger.reservedCount(),
                    0,
                    globalLedger.redeemedCount(),
                    0,
                    globalLedger.overageRedeemedCount()));
        } else {
            checkCounterAlignment(coupon.id(), "GLOBAL", global, globalLedger, coupon.usageCap(), drift);
        }

        List<CouponCounter> customerCounters = counterRepository.findCustomerCountersByCouponId(tenantId, coupon.id());
        java.util.Map<String, CouponCounter> countersByKey = new java.util.LinkedHashMap<>();
        for (CouponCounter cc : customerCounters) {
            countersByKey.put(cc.verifiedCustomerKey(), cc);
        }
        java.util.Map<String, RedemptionCountSummary> ledgerByKey =
                redemptionRepository.summarizeDistinctCustomerKeysByCoupon(tenantId, coupon.id());
        java.util.Set<String> allKeys = new java.util.TreeSet<>();
        allKeys.addAll(countersByKey.keySet());
        allKeys.addAll(ledgerByKey.keySet());

        RedemptionCountSummary emptyLedger = new RedemptionCountSummary(0, 0, 0, 0);
        for (String key : allKeys) {
            CouponCounter custCounter = countersByKey.get(key);
            RedemptionCountSummary custLedger = ledgerByKey.getOrDefault(key, emptyLedger);
            if (custCounter == null) {
                drift.add(new CouponDriftEntry(
                        coupon.id(),
                        "CUSTOMER:" + key,
                        "MISSING_CUSTOMER_COUNTER",
                        0,
                        custLedger.reservedCount(),
                        0,
                        custLedger.redeemedCount(),
                        0,
                        custLedger.overageRedeemedCount()));
            } else {
                checkCounterAlignment(
                        coupon.id(), "CUSTOMER:" + key, custCounter, custLedger, coupon.perCustomerCap(), drift);
            }
        }
    }

    private static void checkCounterAlignment(
            UUID couponId,
            String scope,
            CouponCounter counter,
            RedemptionCountSummary ledger,
            Integer cap,
            List<CouponDriftEntry> drift) {
        int cRes = counter == null ? 0 : counter.reservedCount();
        int cRed = counter == null ? 0 : counter.redeemedCount();
        int cOv = counter == null ? 0 : counter.overageRedeemedCount();
        boolean countMismatch = cRes != ledger.reservedCount()
                || cRed != ledger.redeemedCount()
                || cOv != ledger.overageRedeemedCount();
        boolean ordinaryCapExceeded = cap != null && (long) cRes + (long) cRed > cap.longValue();
        if (countMismatch || ordinaryCapExceeded) {
            String detail = countMismatch ? "COUNTER_LEDGER_MISMATCH" : "ORDINARY_CAP_EXCEEDED";
            drift.add(new CouponDriftEntry(
                    couponId,
                    scope,
                    detail,
                    cRes,
                    ledger.reservedCount(),
                    cRed,
                    ledger.redeemedCount(),
                    cOv,
                    ledger.overageRedeemedCount()));
        }
    }

    private void recordMetric(int discrepancyCount) {
        if (meterRegistry != null && discrepancyCount > 0) {
            meterRegistry
                    .counter("commerceos.checkout.coupon.reconciliation.drift")
                    .increment(discrepancyCount);
        }
    }
}
