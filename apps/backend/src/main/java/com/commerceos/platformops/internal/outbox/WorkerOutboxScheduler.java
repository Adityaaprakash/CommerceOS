package com.commerceos.platformops.internal.outbox;

import com.commerceos.shared.outbox.OutboxScope;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Scheduled outbox dispatcher active strictly in the {@code worker} execution profile.
 *
 * <p>Phase 1C architectural boundary: autonomous scheduled polling is scoped exclusively to
 * {@link OutboxScope#PLATFORM} ({@code platform_outbox_events}). Automated polling of tenant
 * outbox records ({@code outbox_events}) is deferred to Phase 2B when
 * {@code TenantTransactionContext} and PostgreSQL {@code FORCE ROW LEVEL SECURITY} execution
 * scopes are established.
 */
@Configuration
@Profile("worker")
@EnableScheduling
@ConditionalOnProperty(prefix = "commerceos.worker", name = "scheduling-enabled", havingValue = "true")
public class WorkerOutboxScheduler {

    private final OutboxCoordinator outboxCoordinator;
    private final String workerInstanceId;

    public WorkerOutboxScheduler(OutboxCoordinator outboxCoordinator) {
        this.outboxCoordinator = Objects.requireNonNull(outboxCoordinator, "outboxCoordinator must not be null");
        this.workerInstanceId = "worker-" + UUID.randomUUID();
    }

    @Scheduled(fixedDelayString = "${commerceos.worker.outbox-poll-delay-ms:5000}")
    public void pollPlatformOutbox() {
        outboxCoordinator.processOnce(OutboxScope.PLATFORM, workerInstanceId);
    }
}
