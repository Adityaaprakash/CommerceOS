package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.commerceos.platformops.internal.analytics.AnalyticsAggregationCoordinator;
import com.commerceos.platformops.internal.analytics.AnalyticsAggregationCoordinator.AnalyticsCycleOutcome;
import com.commerceos.platformops.internal.analytics.AnalyticsMetrics;
import com.commerceos.platformops.internal.analytics.AnalyticsProperties;
import com.commerceos.platformops.internal.analytics.AnalyticsTimezone;
import com.commerceos.platformops.internal.analytics.CommerceEventRecord;
import com.commerceos.platformops.internal.analytics.CommerceEventType;
import com.commerceos.platformops.internal.analytics.DailyMetricAggregationPolicy;
import com.commerceos.platformops.internal.analytics.DailyMetricAggregationPolicy.BucketSummary;
import com.commerceos.platformops.internal.analytics.DailyMetricsJdbcRepository;
import com.commerceos.platformops.internal.analytics.DailyMetricsJdbcRepository.DirtyBucketBatchOutcome;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.TenantDirectory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class DailyMetricsAggregationUnitTests {

    private static final UUID TENANT_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");

    @Test
    void enforcesHalfOpenUtcAndIstBoundariesExcludesTestAndSupportsNegativeNetSales() {
        Instant beforeIstBoundary = Instant.parse("2026-12-16T18:29:59Z"); // Dec 16 UTC & Dec 16 IST
        Instant exactIstBoundary = Instant.parse("2026-12-16T18:30:00Z"); // Dec 16 UTC, Dec 17 IST
        Instant yearRolloverBoundary = Instant.parse("2026-12-31T18:30:00Z"); // Dec 31 UTC, Jan 01 2027 IST
        Instant nextDayRefund = Instant.parse("2026-12-18T10:00:00Z");

        CommerceEventRecord dec16Early = confirmedOrder(beforeIstBoundary, "PREPAID", 10_000, 1_000, 9_000, 1_620, 1);
        CommerceEventRecord dec16IstBoundary =
                confirmedOrder(exactIstBoundary, "COD", 100_000, 20_000, 67_797, 12_203, 2);
        CommerceEventRecord testOrder = nonOrderEvent(CommerceEventType.ORDER_CONFIRMED, true, exactIstBoundary);
        CommerceEventRecord replacement =
                nonOrderEvent(CommerceEventType.REPLACEMENT_ORDER_CONFIRMED, false, exactIstBoundary);
        CommerceEventRecord yearBoundaryOrder =
                confirmedOrder(yearRolloverBoundary, "PREPAID", 20_000, 0, 16_949, 3_051, 1);
        CommerceEventRecord priorDayRefundOnly = refundEvent(nextDayRefund, 11_800L, 10_000L, 1);

        List<CommerceEventRecord> all =
                List.of(dec16Early, dec16IstBoundary, testOrder, replacement, yearBoundaryOrder, priorDayRefundOnly);

        BucketSummary dec16Utc = DailyMetricAggregationPolicy.aggregateInMemory(
                all, LocalDate.of(2026, 12, 16), AnalyticsTimezone.UTC, "INR");
        assertThat(dec16Utc.eligibleOrderCount()).isEqualTo(2);
        assertThat(dec16Utc.prepaidOrderCount()).isEqualTo(1);
        assertThat(dec16Utc.codOrderCount()).isEqualTo(1);
        assertThat(dec16Utc.replacementOrderCount()).isEqualTo(1);
        assertThat(dec16Utc.unitsSold()).isEqualTo(3);
        assertThat(dec16Utc.discountsPaise()).isEqualTo(21_000L);
        assertThat(dec16Utc.merchandiseTaxablePaise()).isEqualTo(76_797L);
        assertThat(dec16Utc.netSalesPaise()).isEqualTo(76_797L);

        BucketSummary dec17Ist = DailyMetricAggregationPolicy.aggregateInMemory(
                all, LocalDate.of(2026, 12, 17), AnalyticsTimezone.ASIA_KOLKATA, "INR");
        assertThat(dec17Ist.eligibleOrderCount()).isEqualTo(1);
        assertThat(dec17Ist.codOrderCount()).isEqualTo(1);
        assertThat(dec17Ist.replacementOrderCount()).isEqualTo(1);
        assertThat(dec17Ist.merchandiseTaxablePaise()).isEqualTo(67_797L);

        BucketSummary jan01Ist = DailyMetricAggregationPolicy.aggregateInMemory(
                all, LocalDate.of(2027, 1, 1), AnalyticsTimezone.ASIA_KOLKATA, "INR");
        assertThat(jan01Ist.eligibleOrderCount()).isEqualTo(1);
        assertThat(jan01Ist.merchandiseTaxablePaise()).isEqualTo(16_949L);

        BucketSummary dec18Utc = DailyMetricAggregationPolicy.aggregateInMemory(
                all, LocalDate.of(2026, 12, 18), AnalyticsTimezone.UTC, "INR");
        assertThat(dec18Utc.eligibleOrderCount()).isZero();
        assertThat(dec18Utc.refundCount()).isEqualTo(1);
        assertThat(dec18Utc.recognizedProductRefundPaise()).isEqualTo(10_000L);
        assertThat(dec18Utc.netSalesPaise()).isEqualTo(-10_000L);
    }

    private static CommerceEventRecord nonOrderEvent(CommerceEventType type, boolean testOrder, Instant occurredAt) {
        return new CommerceEventRecord(
                UUID.randomUUID(),
                TENANT_ID,
                UUID.randomUUID(),
                null,
                type.name() + ":" + UUID.randomUUID(),
                type,
                "orders.event.v1",
                1,
                "OUTBOX",
                "Order",
                UUID.randomUUID().toString(),
                UUID.randomUUID(),
                UUID.randomUUID().toString(),
                "PREPAID",
                testOrder,
                !testOrder,
                testOrder ? "TEST_ORDER" : null,
                "INR",
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0,
                false,
                occurredAt,
                occurredAt,
                "{}");
    }

    private static CommerceEventRecord refundEvent(
            Instant occurredAt, long refundAmountPaise, long productRefundPaise, int units) {
        return new CommerceEventRecord(
                UUID.randomUUID(),
                TENANT_ID,
                UUID.randomUUID(),
                null,
                "REFUND:" + UUID.randomUUID(),
                CommerceEventType.REFUND_SUCCEEDED,
                "payments.refund_succeeded.v1",
                1,
                "OUTBOX",
                "Refund",
                UUID.randomUUID().toString(),
                UUID.randomUUID(),
                UUID.randomUUID().toString(),
                "PREPAID",
                false,
                true,
                null,
                "INR",
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                refundAmountPaise,
                productRefundPaise,
                0L,
                units,
                false,
                occurredAt,
                occurredAt,
                "{}");
    }

    @Test
    void enforcesTimezoneValidationBoundsAndOverflowChecks() {
        assertThat(AnalyticsTimezone.fromZoneName(null)).isEqualTo(AnalyticsTimezone.UTC);
        assertThat(AnalyticsTimezone.fromZoneName("Asia/Kolkata")).isEqualTo(AnalyticsTimezone.ASIA_KOLKATA);
        assertThatThrownBy(() -> AnalyticsTimezone.fromZoneName("IST")).isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> AnalyticsTimezone.fromZoneName("America/New_York"))
                .isInstanceOf(CommerceOsException.class);

        AnalyticsProperties props = new AnalyticsProperties(true, -1L, 0, 999, 0, 0);
        assertThat(props.pollDelayMs()).isEqualTo(5_000L);
        assertThat(props.maxTenantsPerCycle()).isEqualTo(50);
        assertThat(props.bucketBatchSize()).isEqualTo(100);
        assertThat(props.defaultDefinitionVersion()).isEqualTo(1);
        assertThat(props.maxQueryDays()).isEqualTo(93);

        Instant ts = Instant.parse("2026-12-16T10:00:00Z");
        CommerceEventRecord hugeA = confirmedOrder(ts, "PREPAID", 100L, 0L, Long.MAX_VALUE - 5, 0L, 1);
        CommerceEventRecord hugeB = confirmedOrder(ts, "PREPAID", 100L, 0L, 100L, 0L, 1);
        assertThatThrownBy(() -> DailyMetricAggregationPolicy.aggregateInMemory(
                        List.of(hugeA, hugeB), LocalDate.of(2026, 12, 16), AnalyticsTimezone.UTC, "INR"))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void coordinatorIsolatesFailuresPaginatesAndSkipsWhenDisabled() {
        TenantDirectory directory = mock(TenantDirectory.class);
        DailyMetricsJdbcRepository repo = mock(DailyMetricsJdbcRepository.class);
        ObjectProvider<io.micrometer.core.instrument.MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(new SimpleMeterRegistry());
        AnalyticsMetrics metrics = new AnalyticsMetrics(provider);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-16T12:00:00Z"), ZoneOffset.UTC);

        AnalyticsAggregationCoordinator disabled = new AnalyticsAggregationCoordinator(
                new AnalyticsProperties(false, 5000, 10, 50, 1, 93), directory, repo, metrics, fixedClock);
        assertThat(disabled.runBoundedCycle()).isEqualTo(AnalyticsCycleOutcome.skipped());

        UUID t1 = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID t2 = UUID.fromString("22222222-2222-2222-2222-222222222222");
        when(directory.findContinuityTenantIds(2, null)).thenReturn(List.of(t1, t2));
        when(repo.aggregateDirtyBucketsForTenant(eq(t1), anyInt(), eq(1), eq("INR"), any()))
                .thenThrow(new IllegalStateException("simulated tenant failure"));
        when(repo.aggregateDirtyBucketsForTenant(eq(t2), anyInt(), eq(1), eq("INR"), any()))
                .thenReturn(new DirtyBucketBatchOutcome(2, 3));

        AnalyticsAggregationCoordinator coordinator = new AnalyticsAggregationCoordinator(
                new AnalyticsProperties(true, 5000, 2, 50, 1, 93), directory, repo, metrics, fixedClock);
        AnalyticsCycleOutcome outcome = coordinator.runBoundedCycle();

        assertThat(outcome.executed()).isTrue();
        assertThat(outcome.tenantsVisited()).isEqualTo(2);
        assertThat(outcome.utcBucketsAggregated()).isEqualTo(2);
        assertThat(outcome.istBucketsAggregated()).isEqualTo(3);
        assertThat(outcome.tenantFailures()).isEqualTo(1);

        when(directory.findContinuityTenantIds(2, t2)).thenReturn(List.of());
        when(repo.aggregateDirtyBucketsForTenant(eq(t1), anyInt(), eq(1), eq("INR"), any()))
                .thenReturn(new DirtyBucketBatchOutcome(1, 0));
        AnalyticsCycleOutcome wrapped = coordinator.runBoundedCycle();
        assertThat(wrapped.utcBucketsAggregated()).isEqualTo(3);
        verify(directory, times(1)).findContinuityTenantIds(2, t2);
        verify(directory, times(2)).findContinuityTenantIds(2, null);
    }

    private static CommerceEventRecord confirmedOrder(
            Instant occurredAt,
            String paymentMethod,
            long subtotalPaise,
            long discountPaise,
            long merchandiseTaxablePaise,
            long taxPaise,
            int unitsQty) {
        return new CommerceEventRecord(
                UUID.randomUUID(),
                TENANT_ID,
                UUID.randomUUID(),
                null,
                "ORDER_CONFIRMED:" + UUID.randomUUID(),
                CommerceEventType.ORDER_CONFIRMED,
                "orders.confirmed.v1",
                1,
                "OUTBOX",
                "Order",
                UUID.randomUUID().toString(),
                UUID.randomUUID(),
                UUID.randomUUID().toString(),
                paymentMethod,
                false,
                true,
                null,
                "INR",
                subtotalPaise,
                discountPaise,
                0L,
                0L,
                taxPaise,
                merchandiseTaxablePaise,
                merchandiseTaxablePaise + taxPaise,
                0L,
                0L,
                0L,
                0L,
                0L,
                unitsQty,
                false,
                occurredAt,
                occurredAt,
                "{}");
    }
}
