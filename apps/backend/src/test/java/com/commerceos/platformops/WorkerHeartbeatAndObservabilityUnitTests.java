package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.shared.observability.WorkerHeartbeatTracker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class WorkerHeartbeatAndObservabilityUnitTests {

    @Test
    void heartbeatTrackerEnforcesBoundedLoopsAndStalenessTransitions() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-28T05:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StaticListableBeanFactory bf = new StaticListableBeanFactory();
        bf.addBean("meterRegistry", registry);

        WorkerHeartbeatTracker tracker = new WorkerHeartbeatTracker(
                mutableClock, bf.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));

        // Within startup grace period before first poll.
        assertThat(tracker.isLoopHealthy("outbox", 90, 180)).isTrue();

        // Past startup grace without any successful cycle -> unhealthy.
        now.set(now.get().plus(Duration.ofSeconds(120)));
        assertThat(tracker.isLoopHealthy("outbox", 90, 180)).isFalse();

        // Success refreshes gauge and marks loop healthy.
        tracker.recordSuccess("outbox");
        tracker.recordFailure("shipping_reconciliation");
        assertThat(tracker.isLoopHealthy("outbox", 90, 180)).isTrue();
        assertThat(registry.get("commerceos.worker.cycles")
                        .tag("loop", "outbox")
                        .tag("outcome", "ok")
                        .counter()
                        .count())
                .isEqualTo(1.0);
        assertThat(registry.get("commerceos.worker.cycles")
                        .tag("loop", "shipping_reconciliation")
                        .tag("outcome", "error")
                        .counter()
                        .count())
                .isEqualTo(1.0);

        // Stale past threshold -> unhealthy again.
        now.set(now.get().plus(Duration.ofSeconds(181)));
        assertThat(tracker.isLoopHealthy("outbox", 90, 180)).isFalse();

        // Arbitrary/unbounded labels rejected.
        assertThatThrownBy(() -> tracker.recordSuccess("tenant-12345"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown worker loop");
    }
}
