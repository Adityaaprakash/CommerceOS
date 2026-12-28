package com.commerceos.shared.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Tracks bounded, low-cardinality worker scheduler heartbeats and cycle outcomes without exposing
 * tenant IDs, order IDs, customer data, or credentials in metric labels.
 */
@Component
public class WorkerHeartbeatTracker {

    public static final Set<String> KNOWN_LOOPS = Set.of(
            "outbox",
            "payment_reconciliation",
            "shipping_reconciliation",
            "analytics_aggregation",
            "retention",
            "exports");

    private final Clock clock;
    private final MeterRegistry registry;
    private final long startedAtEpochSeconds;
    private final Map<String, AtomicLong> lastSuccessEpochs = new ConcurrentHashMap<>();

    public WorkerHeartbeatTracker(Clock clock, ObjectProvider<MeterRegistry> registryProvider) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.registry = registryProvider == null ? null : registryProvider.getIfAvailable();
        this.startedAtEpochSeconds = this.clock.instant().getEpochSecond();
        for (String loop : KNOWN_LOOPS) {
            AtomicLong epoch = new AtomicLong(0L);
            lastSuccessEpochs.put(loop, epoch);
            if (this.registry != null) {
                Gauge.builder("commerceos.worker.last_success_epoch_seconds", epoch, AtomicLong::get)
                        .tag("loop", loop)
                        .register(this.registry);
            }
        }
    }

    public void recordSuccess(String loop) {
        String safeLoop = validateLoop(loop);
        lastSuccessEpochs.get(safeLoop).set(clock.instant().getEpochSecond());
        incrementCycle(safeLoop, "ok");
    }

    public void recordFailure(String loop) {
        String safeLoop = validateLoop(loop);
        incrementCycle(safeLoop, "error");
    }

    public long uptimeSeconds() {
        return Math.max(0L, clock.instant().getEpochSecond() - startedAtEpochSeconds);
    }

    public Map<String, Long> snapshot() {
        Map<String, Long> copy = new LinkedHashMap<>();
        lastSuccessEpochs.keySet().stream()
                .sorted()
                .forEach(k -> copy.put(k, lastSuccessEpochs.get(k).get()));
        return Collections.unmodifiableMap(copy);
    }

    public boolean isLoopHealthy(String primaryLoop, long startupGraceSeconds, long staleThresholdSeconds) {
        String safeLoop = validateLoop(primaryLoop);
        long now = clock.instant().getEpochSecond();
        long lastSuccess = lastSuccessEpochs.get(safeLoop).get();
        if (lastSuccess <= 0L) {
            return (now - startedAtEpochSeconds) <= Math.max(0L, startupGraceSeconds);
        }
        return (now - lastSuccess) <= Math.max(1L, staleThresholdSeconds);
    }

    private void incrementCycle(String loop, String outcome) {
        if (registry != null) {
            Counter.builder("commerceos.worker.cycles")
                    .tag("loop", loop)
                    .tag("outcome", outcome)
                    .register(registry)
                    .increment();
        }
    }

    private static String validateLoop(String loop) {
        if (loop == null || !KNOWN_LOOPS.contains(loop)) {
            throw new IllegalArgumentException("Unknown worker loop name: " + loop);
        }
        return loop;
    }
}
