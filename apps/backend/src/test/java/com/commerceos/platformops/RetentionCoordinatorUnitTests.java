package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.commerceos.fulfilment.application.ShippingWebhookRetentionService;
import com.commerceos.identity.application.IdentitySessionRetentionService;
import com.commerceos.identity.application.IdentitySessionRetentionService.GlobalSessionCleanupOutcome;
import com.commerceos.identity.application.IdentitySessionRetentionService.ShopperSessionCleanupOutcome;
import com.commerceos.orders.application.IdempotencyRetentionService;
import com.commerceos.payments.application.PaymentWebhookRetentionService;
import com.commerceos.platformops.internal.exports.ExportArtifactRetentionService;
import com.commerceos.platformops.internal.retention.NotificationAndOutboxRetentionService;
import com.commerceos.platformops.internal.retention.RetentionCoordinator;
import com.commerceos.platformops.internal.retention.RetentionCoordinator.RetentionCycleOutcome;
import com.commerceos.platformops.internal.retention.RetentionMetrics;
import com.commerceos.platformops.internal.retention.RetentionProperties;
import com.commerceos.tenancy.application.PlatformIdempotencyRetentionService;
import com.commerceos.tenancy.application.TenantDirectory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RetentionCoordinatorUnitTests {

    private static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z");

    @Test
    void propertiesNormalizeInvalidValuesToDocumentedProductionDefaults() {
        RetentionProperties props =
                new RetentionProperties(true, -10L, null, Duration.ZERO, null, null, Duration.ZERO, 9999, 0);

        assertThat(props.pollDelayMs()).isEqualTo(3_600_000L);
        assertThat(props.sessionRetention()).isEqualTo(Duration.ofDays(30));
        assertThat(props.idempotencyRetention()).isEqualTo(Duration.ofDays(7));
        assertThat(props.webhookRedactionRetention()).isEqualTo(Duration.ofDays(30));
        assertThat(props.notificationPiiRetention()).isEqualTo(Duration.ofDays(30));
        assertThat(props.outboxPiiRetention()).isEqualTo(Duration.ofDays(30));
        assertThat(props.batchSize()).isEqualTo(100);
        assertThat(props.maxTenantsPerCycle()).isEqualTo(50);
    }

    @Test
    void disabledRetentionSkipsAllGlobalAndTenantWork() {
        TenantDirectory tenantDirectory = mock(TenantDirectory.class);
        IdentitySessionRetentionService sessionService = mock(IdentitySessionRetentionService.class);
        IdempotencyRetentionService idempService = mock(IdempotencyRetentionService.class);
        PlatformIdempotencyRetentionService platformIdempService = mock(PlatformIdempotencyRetentionService.class);
        PaymentWebhookRetentionService paymentService = mock(PaymentWebhookRetentionService.class);
        ShippingWebhookRetentionService shippingService = mock(ShippingWebhookRetentionService.class);
        NotificationAndOutboxRetentionService notifOutboxService = mock(NotificationAndOutboxRetentionService.class);
        ExportArtifactRetentionService exportRetentionService = mock(ExportArtifactRetentionService.class);

        RetentionCoordinator coordinator = new RetentionCoordinator(
                new RetentionProperties(
                        false,
                        60_000L,
                        Duration.ofDays(30),
                        Duration.ofDays(7),
                        Duration.ofDays(30),
                        Duration.ofDays(30),
                        Duration.ofDays(30),
                        50,
                        10),
                tenantDirectory,
                sessionService,
                idempService,
                platformIdempService,
                paymentService,
                shippingService,
                notifOutboxService,
                exportRetentionService,
                new RetentionMetrics(null),
                Clock.fixed(NOW, ZoneOffset.UTC));

        RetentionCycleOutcome outcome = coordinator.runBoundedCycle();
        assertThat(outcome.executed()).isFalse();
        assertThat(coordinator.runForTenant(UUID.randomUUID()).executed()).isFalse();
        verifyNoInteractions(
                tenantDirectory,
                sessionService,
                idempService,
                platformIdempService,
                paymentService,
                shippingService,
                notifOutboxService,
                exportRetentionService);
    }

    @Test
    void isolatesTenantFailuresGuardsConcurrentCyclesAndRecordsAggregateMetrics() throws Exception {
        UUID tenantFail = UUID.randomUUID();
        UUID tenantOk = UUID.randomUUID();
        TenantDirectory tenantDirectory = mock(TenantDirectory.class);
        IdentitySessionRetentionService sessionService = mock(IdentitySessionRetentionService.class);
        IdempotencyRetentionService idempService = mock(IdempotencyRetentionService.class);
        PlatformIdempotencyRetentionService platformIdempService = mock(PlatformIdempotencyRetentionService.class);
        PaymentWebhookRetentionService paymentService = mock(PaymentWebhookRetentionService.class);
        ShippingWebhookRetentionService shippingService = mock(ShippingWebhookRetentionService.class);
        NotificationAndOutboxRetentionService notifOutboxService = mock(NotificationAndOutboxRetentionService.class);
        ExportArtifactRetentionService exportRetentionService = mock(ExportArtifactRetentionService.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        when(sessionService.purgeGlobalSessionsAndTokens(eq(NOW), any(), anyInt()))
                .thenAnswer(inv -> {
                    entered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return new GlobalSessionCleanupOutcome(2, 1, 3);
                });
        when(platformIdempService.purgeExpired(eq(NOW), any(), anyInt())).thenReturn(4);
        when(tenantDirectory.findContinuityTenantIds(10, null)).thenReturn(List.of(tenantFail, tenantOk));
        when(sessionService.purgeTenantShopperSessionsAndTokens(eq(tenantFail), eq(NOW), any(), anyInt()))
                .thenThrow(new IllegalStateException("Simulated transient DB fault"));
        when(sessionService.purgeTenantShopperSessionsAndTokens(eq(tenantOk), eq(NOW), any(), anyInt()))
                .thenReturn(new ShopperSessionCleanupOutcome(5, 6));
        when(idempService.purgeExpiredForTenant(eq(tenantOk), eq(NOW), any(), anyInt()))
                .thenReturn(7);
        when(paymentService.redactEligiblePayloadsForTenant(eq(tenantOk), eq(NOW), any(), anyInt()))
                .thenReturn(8);
        when(shippingService.redactEligiblePayloadsForTenant(eq(tenantOk), eq(NOW), any(), anyInt()))
                .thenReturn(9);
        when(notifOutboxService.redactExpiredNotificationLogs(eq(tenantOk), eq(NOW), any(), anyInt()))
                .thenReturn(10);
        when(notifOutboxService.redactExpiredOutboxEvents(eq(tenantOk), eq(NOW), any(), anyInt()))
                .thenReturn(11);
        when(exportRetentionService.cleanupExpiredArtifactsForTenant(eq(tenantOk), eq(NOW), anyInt()))
                .thenReturn(3);

        RetentionCoordinator coordinator = new RetentionCoordinator(
                new RetentionProperties(
                        true,
                        60_000L,
                        Duration.ofDays(30),
                        Duration.ofDays(7),
                        Duration.ofDays(30),
                        Duration.ofDays(30),
                        Duration.ofDays(30),
                        25,
                        10),
                tenantDirectory,
                sessionService,
                idempService,
                platformIdempService,
                paymentService,
                shippingService,
                notifOutboxService,
                exportRetentionService,
                new RetentionMetrics(new SimpleProvider<>(meterRegistry)),
                Clock.fixed(NOW, ZoneOffset.UTC));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RetentionCycleOutcome> first = pool.submit(coordinator::runBoundedCycle);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            RetentionCycleOutcome skippedOverlap = coordinator.runBoundedCycle();
            assertThat(skippedOverlap.executed()).isFalse();
            release.countDown();

            RetentionCycleOutcome out = first.get(5, TimeUnit.SECONDS);
            assertThat(out.executed()).isTrue();
            assertThat(out.tenantsVisited()).isEqualTo(2);
            assertThat(out.tenantFailures()).isEqualTo(1);
            assertThat(out.sessionsPurged()).isEqualTo(8);
            assertThat(out.tokensPurged()).isEqualTo(9);
            assertThat(out.idempotencyPurged()).isEqualTo(11);
            assertThat(out.paymentWebhooksRedacted()).isEqualTo(8);
            assertThat(out.shippingWebhooksRedacted()).isEqualTo(9);
            assertThat(out.notificationsRedacted()).isEqualTo(10);
            assertThat(out.outboxEventsRedacted()).isEqualTo(11);
            assertThat(out.exportArtifactsCleaned()).isEqualTo(3);
            assertThat(meterRegistry
                            .get("commerceos.retention.failures")
                            .counter()
                            .count())
                    .isEqualTo(1.0);
        } finally {
            pool.shutdownNow();
        }
    }

    private static final class SimpleProvider<T> implements org.springframework.beans.factory.ObjectProvider<T> {
        private final T instance;

        SimpleProvider(T instance) {
            this.instance = instance;
        }

        @Override
        public T getIfAvailable() {
            return instance;
        }
    }
}
