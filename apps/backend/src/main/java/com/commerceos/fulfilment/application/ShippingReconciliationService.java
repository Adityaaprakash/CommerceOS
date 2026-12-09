package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.application.ShippingProviderPort.ExternalOrderLookupOutcome;
import com.commerceos.fulfilment.application.ShippingProviderPort.ShippingConnectionContext;
import com.commerceos.fulfilment.application.ShippingProviderPort.TrackingLookupRequest;
import com.commerceos.fulfilment.application.ShippingProviderPort.TrackingSnapshotResult;
import com.commerceos.fulfilment.application.ShippingTrackingStateApplier.TrackingObservation;
import com.commerceos.fulfilment.application.ShippingWebhookProcessingService.BatchOutcome;
import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShippingConnection;
import com.commerceos.fulfilment.domain.ShippingOperationState;
import com.commerceos.fulfilment.domain.ShippingProvider;
import com.commerceos.fulfilment.domain.ShippingProviderOperation;
import com.commerceos.fulfilment.domain.ShippingTrackingEvent.TrackingEventSource;
import com.commerceos.fulfilment.domain.ShiprocketStatusPolicy;
import com.commerceos.fulfilment.domain.ShiprocketStatusPolicy.MappedStatus;
import com.commerceos.fulfilment.internal.config.ShippingProperties;
import com.commerceos.fulfilment.internal.persistence.ShipmentJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingConnectionJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingProviderOperationJdbcRepository;
import com.commerceos.orders.application.OrderFulfilmentPort;
import com.commerceos.orders.application.OrderFulfilmentPort.OrderFulfilmentContext;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Durable multi-tenant shipping reconciliation service recovering queued shipping webhooks, stalled
 * {@code TIMEOUT_AMBIGUOUS} / expired {@code INITIATING} Shiprocket creation leases, and in-flight
 * shipment tracking status without holding PostgreSQL locks across HTTP I/O.
 */
@Service
public class ShippingReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ShippingReconciliationService.class);
    private static final String RECON_ACTOR = "shiprocket-reconciliation";
    private static final Duration TRACK_POLL_INTERVAL = Duration.ofSeconds(60);

    private final TenantTransactionExecutor tenantTxExecutor;
    private final ShippingWebhookProcessingService webhookProcessingService;
    private final ShippingProviderOperationJdbcRepository operationRepository;
    private final ShippingConnectionJdbcRepository connectionRepository;
    private final ShipmentJdbcRepository shipmentRepository;
    private final OrderFulfilmentPort orderFulfilmentPort;
    private final ShippingTrackingStateApplier stateApplier;
    private final ShippingProperties properties;

    public ShippingReconciliationService(
            TenantTransactionExecutor tenantTxExecutor,
            ShippingWebhookProcessingService webhookProcessingService,
            ShippingProviderOperationJdbcRepository operationRepository,
            ShippingConnectionJdbcRepository connectionRepository,
            ShipmentJdbcRepository shipmentRepository,
            OrderFulfilmentPort orderFulfilmentPort,
            ShippingTrackingStateApplier stateApplier,
            ShippingProperties properties) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor);
        this.webhookProcessingService = Objects.requireNonNull(webhookProcessingService);
        this.operationRepository = Objects.requireNonNull(operationRepository);
        this.connectionRepository = Objects.requireNonNull(connectionRepository);
        this.shipmentRepository = Objects.requireNonNull(shipmentRepository);
        this.orderFulfilmentPort = Objects.requireNonNull(orderFulfilmentPort);
        this.stateApplier = Objects.requireNonNull(stateApplier);
        this.properties = Objects.requireNonNull(properties);
    }

    public record ShippingReconcileCycleOutcome(
            int webhooksProcessed, int ambiguousOperationsResolved, int shipmentsUpdatedFromTracking) {}

    public ShippingReconcileCycleOutcome reconcileTenant(UUID tenantId, String workerId, int batchSize) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(workerId, "workerId must not be null");
        int limit = Math.max(1, batchSize);

        BatchOutcome webhookOutcome = webhookProcessingService.processDueEventsForTenant(tenantId, workerId, limit);
        int opsResolved = reconcileAmbiguousCreateOps(tenantId, workerId, limit);
        int trackingUpdated = reconcileInFlightShipments(tenantId, limit);
        return new ShippingReconcileCycleOutcome(webhookOutcome.processed(), opsResolved, trackingUpdated);
    }

    private int reconcileAmbiguousCreateOps(UUID tenantId, String workerId, int limit) {
        List<ShippingProviderOperation> candidates = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> operationRepository.findDueCreateReconciliationOps(
                        tenantId,
                        connectionRepository.dbClockNow(tenantId),
                        properties.reconciliation().maxRecoveryAttempts(),
                        limit));

        int resolved = 0;
        for (ShippingProviderOperation op : candidates) {
            if (reconcileSingleCreateOp(tenantId, op.id(), workerId)) {
                resolved++;
            }
        }
        return resolved;
    }

    private boolean reconcileSingleCreateOp(UUID tenantId, UUID opId, String workerId) {
        CreateLeasePlan leasePlan = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            ShippingProviderOperation lockedOp =
                    operationRepository.lockByIdForUpdate(tenantId, opId).orElse(null);
            if (lockedOp == null || lockedOp.isLeaseActive(dbNow)) {
                return null;
            }
            if (lockedOp.state() != ShippingOperationState.TIMEOUT_AMBIGUOUS
                    && lockedOp.state() != ShippingOperationState.INITIATING) {
                return null;
            }
            Shipment shipment =
                    shipmentRepository.findById(tenantId, lockedOp.shipmentId()).orElse(null);
            ShippingConnection conn = connectionRepository
                    .findById(tenantId, lockedOp.connectionId())
                    .orElse(null);
            if (shipment == null || conn == null) {
                return null;
            }
            OrderFulfilmentContext orderCtx =
                    orderFulfilmentPort.readOrderAndItemsForFulfilment(tenantId, shipment.orderId());
            long nextGen = lockedOp.leaseGeneration() + 1L;
            Instant leaseUntil = dbNow.plus(properties.shiprocket().operationLeaseDuration());
            if (operationRepository.renewLeaseForRecovery(
                            tenantId, lockedOp.id(), lockedOp.version(), workerId, nextGen, leaseUntil, dbNow)
                    != 1) {
                return null;
            }
            ShippingProviderOperation renewed = operationRepository
                    .lockByIdForUpdate(tenantId, lockedOp.id())
                    .orElseThrow();
            String channelOrderId = ShippingParcelCalculator.deriveChannelOrderId(orderCtx.order(), shipment.id());
            return new CreateLeasePlan(renewed, shipment.id(), stateApplier.toConnectionContext(conn), channelOrderId);
        });

        if (leasePlan == null) {
            return false;
        }
        assertOutsideTransaction();
        ExternalOrderLookupOutcome lookup;
        try {
            lookup = stateApplier
                    .resolveShiprocketPort()
                    .findExternalOrderByChannelOrderId(leasePlan.connCtx(), leasePlan.channelOrderId());
        } catch (RuntimeException ex) {
            log.warn("Shiprocket create reconciliation lookup error for {}: {}", opId, ex.getMessage());
            lookup = new ExternalOrderLookupOutcome.Unavailable("PROVIDER_ERROR", "Tracking lookup failed");
        }
        return finalizeCreateReconcile(tenantId, leasePlan, lookup);
    }

    private boolean finalizeCreateReconcile(UUID tenantId, CreateLeasePlan plan, ExternalOrderLookupOutcome lookup) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            ShippingProviderOperation op = plan.op();
            if (lookup instanceof ExternalOrderLookupOutcome.Found found) {
                int opUpdated = operationRepository.completeWithFence(
                        tenantId,
                        op.id(),
                        op.leaseGeneration(),
                        ShippingOperationState.RECONCILED,
                        found.order().providerOrderId(),
                        found.order().providerShipmentId(),
                        null,
                        op.reconcileAttempts(),
                        null,
                        null,
                        dbNow);
                if (opUpdated != 1) {
                    return false;
                }
                Shipment locked = shipmentRepository
                        .lockByIdForUpdate(tenantId, plan.shipmentId())
                        .orElse(null);
                if (locked != null && locked.providerShipmentId() == null) {
                    shipmentRepository.recordProviderShipmentCreated(
                            tenantId,
                            locked.id(),
                            locked.version(),
                            op.connectionId(),
                            ShippingProvider.SHIPROCKET,
                            found.order().providerOrderId(),
                            found.order().providerShipmentId(),
                            found.order().rawStatus(),
                            dbNow);
                }
                return true;
            }
            if (lookup instanceof ExternalOrderLookupOutcome.NotFound) {
                return operationRepository.completeWithFence(
                                tenantId,
                                op.id(),
                                op.leaseGeneration(),
                                ShippingOperationState.FAILED,
                                null,
                                null,
                                null,
                                op.reconcileAttempts() + 1,
                                "RECONCILED_NOT_CREATED",
                                "Confirmed absent on Shiprocket",
                                dbNow)
                        == 1;
            }
            ExternalOrderLookupOutcome.Unavailable unavail = (ExternalOrderLookupOutcome.Unavailable) lookup;
            operationRepository.completeWithFence(
                    tenantId,
                    op.id(),
                    op.leaseGeneration(),
                    ShippingOperationState.TIMEOUT_AMBIGUOUS,
                    null,
                    null,
                    null,
                    op.reconcileAttempts() + 1,
                    SafeMetadataSanitizer.sanitizeSummary(unavail.safeErrorCode(), 64),
                    SafeMetadataSanitizer.sanitizeSummary(unavail.safeSummary(), 255),
                    dbNow);
            return false;
        });
    }

    private int reconcileInFlightShipments(UUID tenantId, int limit) {
        List<TrackingPollPlan> targets = tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Instant dbNow = connectionRepository.dbClockNow(tenantId);
            Instant syncCutoff = dbNow.minus(TRACK_POLL_INTERVAL);
            return shipmentRepository.findTrackableShiprocketShipments(tenantId, syncCutoff, limit).stream()
                    .map(s -> buildPollPlan(tenantId, s))
                    .filter(Objects::nonNull)
                    .toList();
        });

        assertOutsideTransaction();
        int updated = 0;
        for (TrackingPollPlan target : targets) {
            TrackingSnapshotResult snap = stateApplier
                    .resolveShiprocketPort()
                    .fetchTracking(
                            target.connCtx(),
                            new TrackingLookupRequest(
                                    target.shipment().providerOrderId(),
                                    target.shipment().providerShipmentId(),
                                    target.shipment().trackingNumber()));
            if (!snap.found()) {
                continue;
            }
            MappedStatus mapped = ShiprocketStatusPolicy.resolveStatus(snap.providerStatusCode(), snap.rawStatus());
            boolean changed = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
                Instant dbNow = connectionRepository.dbClockNow(tenantId);
                return stateApplier.applyObservationInTx(
                        tenantId,
                        target.shipment().id(),
                        new TrackingObservation(
                                TrackingEventSource.RECONCILIATION,
                                snap.providerStatusCode(),
                                snap.rawStatus(),
                                mapped.targetState(),
                                snap.rawStatus(),
                                snap.trackingUrl(),
                                snap.eventTimestamp(),
                                dbNow,
                                null,
                                RECON_ACTOR),
                        dbNow);
            });
            if (changed) {
                updated++;
            }
        }
        return updated;
    }

    private TrackingPollPlan buildPollPlan(UUID tenantId, Shipment s) {
        if (s.shippingConnectionId() == null) {
            return null;
        }
        ShippingConnection conn = connectionRepository
                .findById(tenantId, s.shippingConnectionId())
                .orElse(null);
        if (conn == null) {
            return null;
        }
        return new TrackingPollPlan(s, stateApplier.toConnectionContext(conn));
    }

    private static void assertOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Shiprocket reconciliation HTTP I/O must execute outside DB transactions.");
        }
    }

    private record CreateLeasePlan(
            ShippingProviderOperation op, UUID shipmentId, ShippingConnectionContext connCtx, String channelOrderId) {}

    private record TrackingPollPlan(Shipment shipment, ShippingConnectionContext connCtx) {}
}
