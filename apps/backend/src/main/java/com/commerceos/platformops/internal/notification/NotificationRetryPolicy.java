package com.commerceos.platformops.internal.notification;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Bounded, overflow-safe exponential retry backoff policy honoring optional provider {@code Retry-After}
 * headers within configured bounds without tight loops or negative intervals.
 */
@Component
public class NotificationRetryPolicy {

    private final long baseRetrySeconds;
    private final long maxRetrySeconds;
    private final int maxAttempts;
    private final Duration leaseDuration;

    public NotificationRetryPolicy(NotificationProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        NotificationProperties.WorkerDeliveryProperties worker = properties.worker();
        this.baseRetrySeconds = worker.baseRetrySeconds();
        this.maxRetrySeconds = worker.maxRetrySeconds();
        this.maxAttempts = worker.maxAttempts();
        this.leaseDuration = Duration.ofSeconds(worker.leaseSeconds());
    }

    public int defaultMaxAttempts() {
        return maxAttempts;
    }

    public Duration leaseDuration() {
        return leaseDuration;
    }

    public Duration computeBackoff(int attemptCount, Duration providerRetryAfter) {
        int exponent = Math.max(0, attemptCount - 1);
        long computed;
        if (exponent >= 31) {
            computed = maxRetrySeconds;
        } else {
            long multiplier = 1L << exponent;
            computed = multiplier > Long.MAX_VALUE / baseRetrySeconds
                    ? maxRetrySeconds
                    : Math.min(maxRetrySeconds, baseRetrySeconds * multiplier);
        }
        if (providerRetryAfter != null && !providerRetryAfter.isNegative() && !providerRetryAfter.isZero()) {
            long requested = Math.max(baseRetrySeconds, providerRetryAfter.toSeconds());
            computed = Math.min(maxRetrySeconds, Math.max(computed, requested));
        }
        return Duration.ofSeconds(computed);
    }

    public Instant nextAttemptAt(Instant now, int attemptCount, Duration providerRetryAfter) {
        Objects.requireNonNull(now, "now must not be null");
        return now.plus(computeBackoff(attemptCount, providerRetryAfter));
    }
}
