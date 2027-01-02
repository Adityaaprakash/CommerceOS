package com.commerceos.platformops.internal.retention;

import com.commerceos.catalog.application.MediaService;
import com.commerceos.fulfilment.application.ShippingWebhookRetentionService;
import com.commerceos.identity.application.IdentitySessionRetentionService;
import com.commerceos.identity.application.IdentitySessionRetentionService.GlobalSessionCleanupOutcome;
import com.commerceos.identity.application.IdentitySessionRetentionService.ShopperSessionCleanupOutcome;
import com.commerceos.orders.application.IdempotencyRetentionService;
import com.commerceos.payments.application.PaymentWebhookRetentionService;
import com.commerceos.platformops.internal.exports.ExportArtifactRetentionService;
import com.commerceos.tenancy.application.PlatformIdempotencyRetentionService;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

/**
 * Bounded orchestrator executing global and cursor-paginated per-tenant retention across expired
 * sessions/tokens, expired idempotency records, >30d webhook payload redaction, and historical
 * notification/outbox PII redaction while isolating per-tenant failures and enforcing strict
 * {@code TenantTransactionExecutor} boundaries.
 */
@Service
@EnableConfigurationProperties(RetentionProperties.class)
public class RetentionCoordinator {

    private static final Logger log = LoggerFactory.getLogger(RetentionCoordinator.class);

    private final RetentionProperties properties;
    private final TenantDirectory tenantDirectory;
    private final IdentitySessionRetentionService sessionRetentionService;
    private final IdempotencyRetentionService idempotencyRetentionService;
    private final PlatformIdempotencyRetentionService platformIdempotencyRetentionService;
    private final PaymentWebhookRetentionService paymentWebhookRetentionService;
    private final ShippingWebhookRetentionService shippingWebhookRetentionService;
    private final NotificationAndOutboxRetentionService notificationAndOutboxRetentionService;
    private final ExportArtifactRetentionService exportArtifactRetentionService;
    private final MediaService mediaService;
    private final RetentionMetrics metrics;
    private final Clock clock;
    private final AtomicReference<UUID> lastTenantCursor = new AtomicReference<>();
    private final AtomicBoolean cycleInProgress = new AtomicBoolean(false);

    public RetentionCoordinator(
            RetentionProperties properties,
            TenantDirectory tenantDirectory,
            IdentitySessionRetentionService sessionRetentionService,
            IdempotencyRetentionService idempotencyRetentionService,
            PlatformIdempotencyRetentionService platformIdempotencyRetentionService,
            PaymentWebhookRetentionService paymentWebhookRetentionService,
            ShippingWebhookRetentionService shippingWebhookRetentionService,
            NotificationAndOutboxRetentionService notificationAndOutboxRetentionService,
            ExportArtifactRetentionService exportArtifactRetentionService,
            RetentionMetrics metrics,
            Clock clock) {
        this(
                properties,
                tenantDirectory,
                sessionRetentionService,
                idempotencyRetentionService,
                platformIdempotencyRetentionService,
                paymentWebhookRetentionService,
                shippingWebhookRetentionService,
                notificationAndOutboxRetentionService,
                exportArtifactRetentionService,
                metrics,
                clock,
                null);
    }

    @Autowired
    public RetentionCoordinator(
            RetentionProperties properties,
            TenantDirectory tenantDirectory,
            IdentitySessionRetentionService sessionRetentionService,
            IdempotencyRetentionService idempotencyRetentionService,
            PlatformIdempotencyRetentionService platformIdempotencyRetentionService,
            PaymentWebhookRetentionService paymentWebhookRetentionService,
            ShippingWebhookRetentionService shippingWebhookRetentionService,
            NotificationAndOutboxRetentionService notificationAndOutboxRetentionService,
            ExportArtifactRetentionService exportArtifactRetentionService,
            RetentionMetrics metrics,
            Clock clock,
            MediaService mediaService) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.sessionRetentionService =
                Objects.requireNonNull(sessionRetentionService, "sessionRetentionService must not be null");
        this.idempotencyRetentionService =
                Objects.requireNonNull(idempotencyRetentionService, "idempotencyRetentionService must not be null");
        this.platformIdempotencyRetentionService = Objects.requireNonNull(
                platformIdempotencyRetentionService, "platformIdempotencyRetentionService must not be null");
        this.paymentWebhookRetentionService = Objects.requireNonNull(
                paymentWebhookRetentionService, "paymentWebhookRetentionService must not be null");
        this.shippingWebhookRetentionService = Objects.requireNonNull(
                shippingWebhookRetentionService, "shippingWebhookRetentionService must not be null");
        this.notificationAndOutboxRetentionService = Objects.requireNonNull(
                notificationAndOutboxRetentionService, "notificationAndOutboxRetentionService must not be null");
        this.exportArtifactRetentionService = Objects.requireNonNull(
                exportArtifactRetentionService, "exportArtifactRetentionService must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.mediaService = mediaService;
    }

    public record RetentionCycleOutcome(
            boolean executed,
            int tenantsVisited,
            int sessionsPurged,
            int tokensPurged,
            int idempotencyPurged,
            int paymentWebhooksRedacted,
            int shippingWebhooksRedacted,
            int notificationsRedacted,
            int outboxEventsRedacted,
            int exportArtifactsCleaned,
            int tenantFailures) {

        public static RetentionCycleOutcome skipped() {
            return new RetentionCycleOutcome(false, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    public RetentionCycleOutcome runBoundedCycle() {
        if (!properties.enabled() || !cycleInProgress.compareAndSet(false, true)) {
            return RetentionCycleOutcome.skipped();
        }
        Instant cycleStart = clock.instant();
        try {
            GlobalResult global = runGlobalRetention(cycleStart);
            TenantAggregate tenantAgg = runCursorBoundedTenantBatch(cycleStart);
            metrics.recordExecution("cycle", Duration.between(cycleStart, clock.instant()));
            metrics.recordSuccessTimestamp(clock.instant());
            return new RetentionCycleOutcome(
                    true,
                    tenantAgg.tenantsVisited(),
                    global.sessionsPurged() + tenantAgg.shopperSessionsPurged(),
                    global.tokensPurged() + tenantAgg.shopperTokensPurged(),
                    global.platformIdempotencyPurged() + tenantAgg.idempotencyPurged(),
                    tenantAgg.paymentWebhooksRedacted(),
                    tenantAgg.shippingWebhooksRedacted(),
                    tenantAgg.notificationsRedacted(),
                    tenantAgg.outboxEventsRedacted(),
                    tenantAgg.exportArtifactsCleaned(),
                    tenantAgg.failures());
        } finally {
            cycleInProgress.set(false);
        }
    }

    public RetentionCycleOutcome runForTenant(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (!properties.enabled()) {
            return RetentionCycleOutcome.skipped();
        }
        Instant now = clock.instant();
        TenantStepOutcome step = runSingleTenantStep(tenantId, now);
        metrics.recordSuccessTimestamp(clock.instant());
        return new RetentionCycleOutcome(
                true,
                1,
                step.shopperSessionsPurged(),
                step.shopperTokensPurged(),
                step.idempotencyPurged(),
                step.paymentWebhooksRedacted(),
                step.shippingWebhooksRedacted(),
                step.notificationsRedacted(),
                step.outboxEventsRedacted(),
                step.exportArtifactsCleaned(),
                0);
    }

    private GlobalResult runGlobalRetention(Instant now) {
        int sessions = 0;
        int tokens = 0;
        int platformIdemp = 0;
        try {
            GlobalSessionCleanupOutcome s = sessionRetentionService.purgeGlobalSessionsAndTokens(
                    now, properties.sessionRetention(), properties.batchSize());
            sessions = s.totalSessionsPurged();
            tokens = s.merchantTokensPurged();
            metrics.recordSessionsPurged("merchant", s.merchantSessionsPurged());
            metrics.recordSessionsPurged("platform", s.platformSessionsPurged());
            metrics.recordTokensPurged("merchant", s.merchantTokensPurged());

            platformIdemp = platformIdempotencyRetentionService.purgeExpired(
                    now, properties.idempotencyRetention(), properties.batchSize());
            metrics.recordIdempotencyPurged("platform", platformIdemp);
            metrics.recordExecution("global", Duration.between(now, clock.instant()));
        } catch (RuntimeException ex) {
            metrics.recordFailure("global", ex.getClass().getSimpleName());
            log.warn("Global retention step failed: {}", ex.getClass().getSimpleName());
        }
        return new GlobalResult(sessions, tokens, platformIdemp);
    }

    private TenantAggregate runCursorBoundedTenantBatch(Instant now) {
        UUID cursor = lastTenantCursor.get();
        List<UUID> batch = tenantDirectory.findContinuityTenantIds(properties.maxTenantsPerCycle(), cursor);
        if (batch.isEmpty() && cursor != null) {
            lastTenantCursor.set(null);
            batch = tenantDirectory.findContinuityTenantIds(properties.maxTenantsPerCycle(), null);
        }
        if (batch.isEmpty()) {
            return new TenantAggregate(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }

        int sessions = 0;
        int tokens = 0;
        int idemp = 0;
        int payWebhooks = 0;
        int shipWebhooks = 0;
        int notifs = 0;
        int outboxEvents = 0;
        int exportArtifacts = 0;
        int failures = 0;
        for (UUID tenantId : batch) {
            try {
                TenantStepOutcome out = runSingleTenantStep(tenantId, now);
                sessions += out.shopperSessionsPurged();
                tokens += out.shopperTokensPurged();
                idemp += out.idempotencyPurged();
                payWebhooks += out.paymentWebhooksRedacted();
                shipWebhooks += out.shippingWebhooksRedacted();
                notifs += out.notificationsRedacted();
                outboxEvents += out.outboxEventsRedacted();
                exportArtifacts += out.exportArtifactsCleaned();
            } catch (RuntimeException ex) {
                failures++;
                metrics.recordFailure("tenant", ex.getClass().getSimpleName());
                log.warn(
                        "Tenant retention step failed for tenant={}: {}",
                        tenantId,
                        ex.getClass().getSimpleName());
            }
        }
        lastTenantCursor.set(batch.size() < properties.maxTenantsPerCycle() ? null : batch.getLast());
        return new TenantAggregate(
                batch.size(),
                sessions,
                tokens,
                idemp,
                payWebhooks,
                shipWebhooks,
                notifs,
                outboxEvents,
                exportArtifacts,
                failures);
    }

    private TenantStepOutcome runSingleTenantStep(UUID tenantId, Instant now) {
        Instant stepStart = clock.instant();
        int batchSize = properties.batchSize();
        ShopperSessionCleanupOutcome shopper = sessionRetentionService.purgeTenantShopperSessionsAndTokens(
                tenantId, now, properties.sessionRetention(), batchSize);
        int idemp = idempotencyRetentionService.purgeExpiredForTenant(
                tenantId, now, properties.idempotencyRetention(), batchSize);
        int payWebhooks = paymentWebhookRetentionService.redactEligiblePayloadsForTenant(
                tenantId, now, properties.webhookRedactionRetention(), batchSize);
        int shipWebhooks = shippingWebhookRetentionService.redactEligiblePayloadsForTenant(
                tenantId, now, properties.webhookRedactionRetention(), batchSize);
        int notifs = notificationAndOutboxRetentionService.redactExpiredNotificationLogs(
                tenantId, now, properties.notificationPiiRetention(), batchSize);
        int outboxEvents = notificationAndOutboxRetentionService.redactExpiredOutboxEvents(
                tenantId, now, properties.outboxPiiRetention(), batchSize);
        int exportArtifacts = exportArtifactRetentionService.cleanupExpiredArtifactsForTenant(tenantId, now, batchSize);
        if (mediaService != null) {
            mediaService.reapExpiredUploadingMedia(tenantId, now);
        }

        metrics.recordSessionsPurged("shopper", shopper.shopperSessionsPurged());
        metrics.recordTokensPurged("shopper", shopper.shopperTokensPurged());
        metrics.recordIdempotencyPurged("tenant", idemp);
        metrics.recordWebhooksRedacted("payment", payWebhooks);
        metrics.recordWebhooksRedacted("shipping", shipWebhooks);
        metrics.recordNotificationsRedacted(notifs);
        metrics.recordOutboxEventsRedacted(outboxEvents);
        metrics.recordExportArtifactsCleaned(exportArtifacts);
        metrics.recordExecution("tenant", Duration.between(stepStart, clock.instant()));

        return new TenantStepOutcome(
                shopper.shopperSessionsPurged(),
                shopper.shopperTokensPurged(),
                idemp,
                payWebhooks,
                shipWebhooks,
                notifs,
                outboxEvents,
                exportArtifacts);
    }

    private record GlobalResult(int sessionsPurged, int tokensPurged, int platformIdempotencyPurged) {}

    private record TenantStepOutcome(
            int shopperSessionsPurged,
            int shopperTokensPurged,
            int idempotencyPurged,
            int paymentWebhooksRedacted,
            int shippingWebhooksRedacted,
            int notificationsRedacted,
            int outboxEventsRedacted,
            int exportArtifactsCleaned) {}

    private record TenantAggregate(
            int tenantsVisited,
            int shopperSessionsPurged,
            int shopperTokensPurged,
            int idempotencyPurged,
            int paymentWebhooksRedacted,
            int shippingWebhooksRedacted,
            int notificationsRedacted,
            int outboxEventsRedacted,
            int exportArtifactsCleaned,
            int failures) {}
}
