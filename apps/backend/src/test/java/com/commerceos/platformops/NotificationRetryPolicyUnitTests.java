package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.platformops.internal.notification.NotificationProperties;
import com.commerceos.platformops.internal.notification.NotificationProperties.SenderProperties;
import com.commerceos.platformops.internal.notification.NotificationProperties.WorkerDeliveryProperties;
import com.commerceos.platformops.internal.notification.NotificationRetryPolicy;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class NotificationRetryPolicyUnitTests {

    @Test
    void computesBoundedExponentialBackoffRespectsRetryAfterAndPreventsOverflow() {
        NotificationProperties props = new NotificationProperties(
                null,
                new SenderProperties("noreply@commerceos.example", "CommerceOS", false),
                new WorkerDeliveryProperties(true, 5L, 300L, 5, 30L));
        NotificationRetryPolicy policy = new NotificationRetryPolicy(props);
        Instant base = Instant.parse("2026-12-15T10:00:00Z");

        assertThat(policy.computeBackoff(1, null)).isEqualTo(Duration.ofSeconds(5));
        assertThat(policy.computeBackoff(2, null)).isEqualTo(Duration.ofSeconds(10));
        assertThat(policy.computeBackoff(3, null)).isEqualTo(Duration.ofSeconds(20));
        assertThat(policy.computeBackoff(4, null)).isEqualTo(Duration.ofSeconds(40));
        assertThat(policy.computeBackoff(20, null)).isEqualTo(Duration.ofSeconds(300));
        assertThat(policy.computeBackoff(100, null)).isEqualTo(Duration.ofSeconds(300));

        // Provider Retry-After floor honored within [baseRetrySeconds, maxRetrySeconds].
        assertThat(policy.computeBackoff(1, Duration.ofSeconds(45))).isEqualTo(Duration.ofSeconds(45));
        assertThat(policy.computeBackoff(1, Duration.ofSeconds(999))).isEqualTo(Duration.ofSeconds(300));
        assertThat(policy.computeBackoff(1, Duration.ofSeconds(1))).isEqualTo(Duration.ofSeconds(5));
        assertThat(policy.nextAttemptAt(base, 2, null)).isEqualTo(Instant.parse("2026-12-15T10:00:10Z"));
    }
}
