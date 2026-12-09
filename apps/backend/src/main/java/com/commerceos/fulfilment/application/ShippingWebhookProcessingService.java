package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.application.ShippingProviderPort.ShippingConnectionContext;
import com.commerceos.fulfilment.application.ShippingProviderPort.TrackingLookupRequest;
import com.commerceos.fulfilment.application.ShippingProviderPort.TrackingSnapshotResult;
import com.commerceos.fulfilment.application.ShippingTrackingStateApplier.TrackingObservation;
import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.domain.ShippingConnection;
import com.commerceos.fulfilment.domain.ShippingTrackingEvent.TrackingEventSource;
import com.commerceos.fulfilment.domain.ShippingWebhookEvent;
import com.commerceos.fulfilment.domain.ShippingWebhookEvent.SanitizedShippingPayload;
import com.commerceos.fulfilment.domain.ShippingWebhookEventStatus;
import com.commerceos.fulfilment.domain.ShiprocketStatusPolicy;
import com.commerceos.fulfilment.domain.ShiprocketStatusPolicy.MappedStatus;
import com.commerceos.fulfilment.internal.config.ShippingProperties;
import com.commerceos.fulfilment.internal.persistence.ShipmentJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingConnectionJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingWebhookEventJdbcRepository;
import com.commerceos.fulfilment.internal.security.ShippingEnvelopeCryptoService;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Durable asynchronous shipping webhook processor claiming leased {@code shipping_webhook_events},
 * performing live Shiprocket API confirmation outside DB transactions for critical terminal/RTO
 * transitions, and applying monotonic shipment state transitions under lease fences.
 */
@Service
public class ShippingWebhookProcessingService {

    private static final String SYSTEM_ACTOR = "shiprocket-webhook";

    private final TenantTransactionExecutor tenantTxExecutor;
    private final ShippingWebhookEventJdbcRepository webhookRepository;
    private final ShippingConnectionJdbcRepository connectionRepository;
    private final ShipmentJdbcRepository shipmentRepository;
    private final ShippingEnvelopeCryptoService cryptoService;
    private final ShippingTrackingStateApplier stateApplier;
    private final ShippingProperties properties;
    private final ObjectMapper objectMapper;

    public ShippingWebhookProcessingService(
            TenantTransactionExecutor tenantTxExecutor,
            ShippingWebhookEventJdbcRepository webhookRepository,
            ShippingConnectionJdbcRepository connectionRepository,
            ShipmentJdbcRepository shipmentRepository,
            ShippingEnvelopeCryptoService cryptoService,
            ShippingTrackingStateApplier stateApplier,
            ShippingProperties properties,
            ObjectMapper objectMapper) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor);
        this.webhookRepository = Objects.requireNonNull(webhookRepository);
        this.connectionRepository = Objects.requireNonNull(connectionRepository);
        this.shipmentRepository = Objects.requireNonNull(shipmentRepository);
        this.cryptoService = Objects.requireNonNull(cryptoService);
        this.stateApplier = Objects.requireNonNull(stateApplier);
        this.properties = Objects.requireNonNull(properties);
        this.objectMapper = Objects.requireNonNull(objectMapper);
    }

    public record BatchOutcome(int claimed, int processed, int ignored, int retried, int failed) {}

    public BatchOutcome processDueEventsForTenant(UUID tenantId, String leaseOwner, int batchLimit) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(leaseOwner, "leaseOwner must not be null");
        int effectiveLimit = Math.max(1, batchLimit);

        List<ShippingWebhookEvent> claimed = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            return webhookRepository.claimDueEvents(
                    tenantId, leaseOwner, dbNow.plus(properties.webhook().staleLeaseDuration()), dbNow, effectiveLimit);
        });

        int processed = 0;
        int ignored = 0;
        int retried = 0;
        int failed = 0;
        for (ShippingWebhookEvent event : claimed) {
            SingleResult res = processSingleEvent(event, leaseOwner);
            switch (res) {
                case PROCESSED -> processed++;
                case IGNORED -> ignored++;
                case RETRIED -> retried++;
                case FAILED -> failed++;
            }
        }
        return new BatchOutcome(claimed.size(), processed, ignored, retried, failed);
    }

    private SingleResult processSingleEvent(ShippingWebhookEvent event, String leaseOwner) {
        UUID tenantId = event.tenantId();
        try {
            SanitizedShippingPayload payload = deserializeSanitized(event);
            MappedStatus webhookMapped =
                    ShiprocketStatusPolicy.resolveStatus(payload.statusCode(), payload.rawStatus());

            PreCheckPlan pre = loadPreCheckPlan(event, payload);
            if (pre.shipment() == null) {
                return scheduleRetry(event, leaseOwner, "Matching local shipment not found yet");
            }
            if (pre.shipment().manualFallback()) {
                return completeEvent(
                        event, leaseOwner, ShippingWebhookEventStatus.IGNORED, "Shipment switched to manual fallback");
            }

            assertOutsideTransaction();
            ConfirmedObservation confirmed = confirmWithProviderIfRequired(event, pre, payload, webhookMapped);
            if (confirmed.retryReason() != null) {
                return scheduleRetry(event, leaseOwner, confirmed.retryReason());
            }

            return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                Instant dbNow = connectionRepository.dbClockNow(tenantId);
                stateApplier.applyObservationInTx(
                        tenantId,
                        pre.shipment().id(),
                        new TrackingObservation(
                                TrackingEventSource.WEBHOOK,
                                confirmed.statusCode(),
                                confirmed.rawStatus(),
                                confirmed.targetState(),
                                confirmed.summary(),
                                confirmed.trackingUrl(),
                                confirmed.deliveredAt(),
                                dbNow,
                                event.dedupKey(),
                                SYSTEM_ACTOR),
                        dbNow);
                webhookRepository.markCompletedWithLease(
                        tenantId,
                        event.id(),
                        leaseOwner,
                        event.leaseGeneration(),
                        ShippingWebhookEventStatus.PROCESSED,
                        null,
                        dbNow);
                return SingleResult.PROCESSED;
            });
        } catch (RuntimeException ex) {
            return scheduleRetry(
                    event,
                    leaseOwner,
                    SafeMetadataSanitizer.sanitizeSummary("Webhook processing failed: " + ex.getMessage(), 255));
        }
    }

    private PreCheckPlan loadPreCheckPlan(ShippingWebhookEvent event, SanitizedShippingPayload payload) {
        UUID tenantId = event.tenantId();
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Shipment shipment = shipmentRepository
                    .findByProviderReference(
                            tenantId, event.connectionId(), payload.providerShipmentId(), payload.awbCode())
                    .orElse(null);
            ShippingConnection conn = connectionRepository
                    .findById(tenantId, event.connectionId())
                    .orElse(null);
            ShippingConnectionContext ctx = conn == null ? null : stateApplier.toConnectionContext(conn);
            return new PreCheckPlan(shipment, ctx);
        });
    }

    private ConfirmedObservation confirmWithProviderIfRequired(
            ShippingWebhookEvent event,
            PreCheckPlan pre,
            SanitizedShippingPayload payload,
            MappedStatus webhookMapped) {
        Shipment s = pre.shipment();
        boolean needsApiCheck = webhookMapped.criticalApiConfirmationRequired()
                && ShiprocketStatusPolicy.shouldApplyTransition(s.state(), webhookMapped.targetState());
        if (!needsApiCheck) {
            return new ConfirmedObservation(
                    payload.statusCode(),
                    payload.rawStatus(),
                    webhookMapped.targetState(),
                    payload.activitySummary(),
                    null,
                    null,
                    null);
        }
        if (pre.connCtx() == null) {
            return ConfirmedObservation.retry("Shipping connection unavailable for tracking verification");
        }
        TrackingSnapshotResult track = stateApplier
                .resolveShiprocketPort()
                .fetchTracking(
                        pre.connCtx(),
                        new TrackingLookupRequest(s.providerOrderId(), s.providerShipmentId(), s.trackingNumber()));
        if (!track.found()) {
            return ConfirmedObservation.retry(
                    track.safeSummary() != null ? track.safeSummary() : "Shiprocket tracking API did not confirm yet");
        }
        MappedStatus apiMapped = ShiprocketStatusPolicy.resolveStatus(track.providerStatusCode(), track.rawStatus());
        if (apiMapped.targetState() != webhookMapped.targetState()) {
            return ConfirmedObservation.retry("Shiprocket live tracking does not match critical webhook status yet");
        }
        return new ConfirmedObservation(
                track.providerStatusCode() != null ? track.providerStatusCode() : payload.statusCode(),
                track.rawStatus() != null ? track.rawStatus() : payload.rawStatus(),
                apiMapped.targetState(),
                payload.activitySummary(),
                track.trackingUrl(),
                track.eventTimestamp(),
                null);
    }

    private SingleResult completeEvent(
            ShippingWebhookEvent event, String leaseOwner, ShippingWebhookEventStatus targetStatus, String note) {
        return tenantTxExecutor.executeInTenantTransaction(event.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(event.tenantId());
            webhookRepository.markCompletedWithLease(
                    event.tenantId(),
                    event.id(),
                    leaseOwner,
                    event.leaseGeneration(),
                    targetStatus,
                    SafeMetadataSanitizer.sanitizeSummary(note, 255),
                    dbNow);
            return targetStatus == ShippingWebhookEventStatus.IGNORED ? SingleResult.IGNORED : SingleResult.PROCESSED;
        });
    }

    private SingleResult scheduleRetry(ShippingWebhookEvent event, String leaseOwner, String summary) {
        return tenantTxExecutor.executeInTenantTransaction(event.tenantId(), () -> {
            Instant dbNow = connectionRepository.dbClockNow(event.tenantId());
            int nextAttempt = event.attempts() + 1;
            boolean terminal = nextAttempt >= event.maxAttempts();
            long backoffSec = Math.min(1800L, 15L << Math.min(nextAttempt, 7));
            Instant nextRetry = terminal ? null : dbNow.plus(Duration.ofSeconds(backoffSec));
            webhookRepository.scheduleRetryOrTerminalFailureWithLease(
                    event.tenantId(),
                    event.id(),
                    leaseOwner,
                    event.leaseGeneration(),
                    terminal,
                    nextRetry,
                    SafeMetadataSanitizer.sanitizeSummary(summary, 255),
                    dbNow);
            return terminal ? SingleResult.FAILED : SingleResult.RETRIED;
        });
    }

    private SanitizedShippingPayload deserializeSanitized(ShippingWebhookEvent event) {
        try {
            String plain = cryptoService.decryptWebhookPayload(
                    event.tenantId(), event.id(), event.mode(), event.encryptedPayload());
            return objectMapper.readValue(plain, SanitizedShippingPayload.class);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to decrypt shipping webhook payload", ex);
        }
    }

    private static void assertOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Shiprocket tracking verification must execute outside DB transactions.");
        }
    }

    private record PreCheckPlan(Shipment shipment, ShippingConnectionContext connCtx) {}

    private record ConfirmedObservation(
            Integer statusCode,
            String rawStatus,
            ShipmentState targetState,
            String summary,
            String trackingUrl,
            Instant deliveredAt,
            String retryReason) {
        static ConfirmedObservation retry(String reason) {
            return new ConfirmedObservation(null, null, null, null, null, null, reason);
        }
    }

    private enum SingleResult {
        PROCESSED,
        IGNORED,
        RETRIED,
        FAILED
    }
}
