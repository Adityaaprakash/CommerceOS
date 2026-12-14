package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.application.FulfilmentDtos.ManualFallbackRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.RecordShipmentExceptionRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.RecordShipmentRtoRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentResponse;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentTrackingEventDto;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentTrackingHistoryResponse;
import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShipmentItem;
import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.domain.ShippingTrackingEvent;
import com.commerceos.fulfilment.domain.ShippingTrackingEvent.TrackingEventSource;
import com.commerceos.fulfilment.internal.persistence.ShipmentJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingProviderOperationJdbcRepository;
import com.commerceos.fulfilment.internal.persistence.ShippingTrackingEventJdbcRepository;
import com.commerceos.orders.application.OrderFulfilmentPort;
import com.commerceos.orders.application.OrderFulfilmentPort.InvoiceSummary;
import com.commerceos.orders.application.OrderFulfilmentPort.OrderFulfilmentContext;
import com.commerceos.orders.application.OrderReturnRtoPort;
import com.commerceos.orders.application.OrderReturnRtoPort.RtoLine;
import com.commerceos.orders.application.OrderReturnRtoPort.RtoReceipt;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.SafeMetadataSanitizer;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Handles merchant-driven shipment delivery exceptions, RTO initiation/physical receipt with Phase
 * 7C return-inspection handoff metadata (without blind inventory restocking or COD ledger
 * mutation), safe manual courier fallback, and tracking timeline queries.
 */
@Service
public class ShipmentLifecycleExceptionService {

    private static final String EVENT_SHIPMENT_EXCEPTION = "fulfilment.shipment.exception.v1";
    private static final String EVENT_SHIPMENT_RTO = "fulfilment.shipment.rto.v1";
    private static final String EVENT_SHIPMENT_RTO_RECEIVED = "fulfilment.shipment.returned_to_origin.v1";
    private static final String EVENT_MANUAL_FALLBACK = "fulfilment.shipment.manual_fallback.v1";
    private static final Pattern SAFE_HTTPS_URL = Pattern.compile("^https://[A-Za-z0-9.-]+(:[0-9]+)?(/.*)?$");

    private final MerchantAuthorizationGuard authGuard;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ShipmentJdbcRepository shipmentRepository;
    private final ShippingProviderOperationJdbcRepository operationRepository;
    private final ShippingTrackingEventJdbcRepository trackingRepository;
    private final OrderFulfilmentPort orderFulfilmentPort;
    private final OrderReturnRtoPort orderReturnRtoPort;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;

    public ShipmentLifecycleExceptionService(
            MerchantAuthorizationGuard authGuard,
            TenantTransactionExecutor tenantTxExecutor,
            ShipmentJdbcRepository shipmentRepository,
            ShippingProviderOperationJdbcRepository operationRepository,
            ShippingTrackingEventJdbcRepository trackingRepository,
            OrderFulfilmentPort orderFulfilmentPort,
            OrderReturnRtoPort orderReturnRtoPort,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher) {
        this.authGuard = Objects.requireNonNull(authGuard);
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor);
        this.shipmentRepository = Objects.requireNonNull(shipmentRepository);
        this.operationRepository = Objects.requireNonNull(operationRepository);
        this.trackingRepository = Objects.requireNonNull(trackingRepository);
        this.orderFulfilmentPort = Objects.requireNonNull(orderFulfilmentPort);
        this.orderReturnRtoPort = Objects.requireNonNull(orderReturnRtoPort);
        this.auditRecorder = Objects.requireNonNull(auditRecorder);
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher);
    }

    public ShipmentTrackingHistoryResponse listTrackingEvents(
            AuthenticatedActor actor, UUID tenantId, UUID shipmentId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFILMENT_VIEW);

        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            shipmentRepository
                    .findById(tenantId, shipmentId)
                    .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
            List<ShipmentTrackingEventDto> events = trackingRepository.findByShipmentId(tenantId, shipmentId).stream()
                    .map(e -> new ShipmentTrackingEventDto(
                            e.id(),
                            e.source(),
                            e.providerStatusCode(),
                            e.providerRawStatus(),
                            e.mappedState(),
                            e.activitySummary(),
                            e.occurredAt()))
                    .toList();
            return new ShipmentTrackingHistoryResponse(shipmentId, events);
        });
    }

    public ShipmentResponse recordException(
            AuthenticatedActor actor, UUID tenantId, UUID shipmentId, RecordShipmentExceptionRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);
            LockedShipmentBundle bundle = loadAndLockShipment(tenantId, shipmentId);
            Shipment locked = bundle.shipment();

            if (locked.state() == ShipmentState.DELIVERY_EXCEPTION) {
                return toResponse(tenantId, locked, true);
            }
            if (!locked.state().canTransitionTo(ShipmentState.DELIVERY_EXCEPTION)) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Shipment in state " + locked.state() + " cannot enter DELIVERY_EXCEPTION.");
            }

            Instant now = bundle.orderCtx().dbNow();
            String reasonCode = request != null
                            && request.reasonCode() != null
                            && !request.reasonCode().isBlank()
                    ? SafeMetadataSanitizer.sanitizeSummary(request.reasonCode(), 64)
                    : "MERCHANT_REPORTED_EXCEPTION";
            String notes = request != null ? SafeMetadataSanitizer.sanitizeSummary(request.notes(), 240) : null;
            String summary = notes != null ? reasonCode + ": " + notes : reasonCode;

            applyTransitionAndHistory(
                    tenantId,
                    locked,
                    ShipmentState.DELIVERY_EXCEPTION,
                    reasonCode,
                    summary,
                    actorId,
                    now,
                    "fulfilment.shipment_exception",
                    EVENT_SHIPMENT_EXCEPTION,
                    correlationId);
            return toResponse(tenantId, reloadShipment(tenantId, shipmentId), false);
        });
    }

    public ShipmentResponse recordRto(
            AuthenticatedActor actor, UUID tenantId, UUID shipmentId, RecordShipmentRtoRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        ShipmentState target = parseRtoTarget(request);

        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);
            LockedShipmentBundle bundle = loadAndLockShipment(tenantId, shipmentId);
            Shipment locked = bundle.shipment();

            if (locked.state() == target) {
                return toResponse(tenantId, locked, true);
            }
            if (!locked.state().canTransitionTo(target)) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Shipment in state " + locked.state() + " cannot transition to " + target + ".");
            }

            Instant now = bundle.orderCtx().dbNow();
            String summary = resolveRtoSummary(target, request);
            boolean received = target == ShipmentState.RETURNED_TO_ORIGIN;
            String auditAction = received ? "fulfilment.shipment_rto_received" : "fulfilment.shipment_rto_initiated";
            String outboxType = received ? EVENT_SHIPMENT_RTO_RECEIVED : EVENT_SHIPMENT_RTO;

            applyTransitionAndHistory(
                    tenantId,
                    locked,
                    target,
                    target.name(),
                    summary,
                    actorId,
                    now,
                    auditAction,
                    outboxType,
                    correlationId);
            if (received) {
                recordPhysicalRtoReceipt(tenantId, locked, actorId);
            }
            return toResponse(tenantId, reloadShipment(tenantId, shipmentId), false);
        });
    }

    private void recordPhysicalRtoReceipt(UUID tenantId, Shipment shipment, String actorId) {
        List<RtoLine> items = shipmentRepository.findItemsByShipmentId(tenantId, shipment.id()).stream()
                .map(item -> new RtoLine(item.orderItemId(), item.quantity()))
                .toList();
        UUID invoiceId = orderFulfilmentPort
                .findInvoiceSummaryByShipmentId(tenantId, shipment.id())
                .map(InvoiceSummary::invoiceId)
                .orElse(null);
        orderReturnRtoPort.recordPhysicalRtoReceipt(new RtoReceipt(
                tenantId, shipment.orderId(), shipment.id(), shipment.originLocationId(), invoiceId, actorId, items));
    }

    private static ShipmentState parseRtoTarget(RecordShipmentRtoRequest request) {
        ShipmentState target =
                request != null && request.targetState() != null ? request.targetState() : ShipmentState.RTO;
        if (target != ShipmentState.RTO && target != ShipmentState.RETURNED_TO_ORIGIN) {
            throw CommerceOsException.validationFailed(
                    "targetState must be RTO or RETURNED_TO_ORIGIN.",
                    List.of(new FieldViolation("/targetState", "Unsupported RTO targetState.", "INVALID")));
        }
        return target;
    }

    private static String resolveRtoSummary(ShipmentState target, RecordShipmentRtoRequest request) {
        String reason = request != null ? SafeMetadataSanitizer.sanitizeSummary(request.reason(), 160) : null;
        String handoffNote = request != null ? SafeMetadataSanitizer.sanitizeSummary(request.handoffNote(), 160) : null;
        if (target == ShipmentState.RETURNED_TO_ORIGIN) {
            return buildPhase7CHandoffSummary(reason, handoffNote);
        }
        return reason != null ? reason : "RTO initiated by merchant";
    }

    public ShipmentResponse switchToManualFallback(
            AuthenticatedActor actor, UUID tenantId, UUID shipmentId, ManualFallbackRequest request) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(shipmentId, "shipmentId must not be null");
        Objects.requireNonNull(request, "request must not be null");

        String trackingUrl = normalizeTrackingUrl(request.trackingUrl());
        String carrier = sanitizeOptional(request.carrier(), 120);
        String trackingNumber = sanitizeOptional(request.trackingNumber(), 120);
        String reason = SafeMetadataSanitizer.sanitizeSummary(request.reason().trim(), 240);

        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);
            LockedShipmentBundle bundle = loadAndLockShipment(tenantId, shipmentId);
            Shipment locked = bundle.shipment();

            if (locked.manualFallback()) {
                return toResponse(tenantId, locked, true);
            }
            if (locked.state() != ShipmentState.DRAFT && locked.state() != ShipmentState.PACKED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Manual courier fallback requires DRAFT or PACKED state (current: " + locked.state() + ").");
            }
            if (operationRepository.hasUnresolvedOperationsForShipment(tenantId, shipmentId)) {
                throw CommerceOsException.of(
                        ApiErrorCode.SHIPPING_OUTCOME_UNRESOLVED,
                        "Cannot enable manual fallback while an external Shiprocket operation is INITIATING or TIMEOUT_AMBIGUOUS.");
            }

            Instant now = bundle.orderCtx().dbNow();
            int updated = shipmentRepository.markManualFallback(
                    tenantId, shipmentId, locked.version(), reason, carrier, trackingNumber, trackingUrl, now);
            if (updated != 1) {
                throw CommerceOsException.conflict("Concurrent shipment modification during manual fallback switch.");
            }

            Shipment refreshed = reloadShipment(tenantId, shipmentId);
            trackingRepository.insertIfAbsent(new ShippingTrackingEvent(
                    UUID.randomUUID(),
                    tenantId,
                    shipmentId,
                    TrackingEventSource.MERCHANT_MANUAL,
                    null,
                    "MANUAL_FALLBACK",
                    refreshed.state(),
                    reason,
                    null,
                    now,
                    now));

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("orderId", locked.orderId().toString());
            meta.put("reason", reason);
            if (locked.providerOrderId() != null) {
                meta.put("priorProviderOrderId", locked.providerOrderId());
            }
            recordAuditAndOutbox(
                    tenantId,
                    refreshed,
                    actorId,
                    "fulfilment.shipment_manual_fallback",
                    EVENT_MANUAL_FALLBACK,
                    meta,
                    now,
                    correlationId);
            return toResponse(tenantId, refreshed, false);
        });
    }

    private LockedShipmentBundle loadAndLockShipment(UUID tenantId, UUID shipmentId) {
        Shipment snapshot = shipmentRepository
                .findById(tenantId, shipmentId)
                .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
        OrderFulfilmentContext orderCtx =
                orderFulfilmentPort.lockOrderAndItemsForFulfilment(tenantId, snapshot.orderId());
        Shipment locked = shipmentRepository
                .lockByIdForUpdate(tenantId, shipmentId)
                .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
        return new LockedShipmentBundle(orderCtx, locked);
    }

    private void applyTransitionAndHistory(
            UUID tenantId,
            Shipment locked,
            ShipmentState targetState,
            String rawStatus,
            String summary,
            String actorId,
            Instant now,
            String auditAction,
            String outboxType,
            String correlationId) {
        int updated = shipmentRepository.applyProviderStateTransition(
                tenantId,
                locked.id(),
                locked.state(),
                locked.version(),
                targetState,
                null,
                SafeMetadataSanitizer.sanitizeSummary(rawStatus, 120),
                null,
                null,
                null,
                now);
        if (updated != 1) {
            throw CommerceOsException.conflict("Concurrent modification prevented transition to " + targetState);
        }

        trackingRepository.insertIfAbsent(new ShippingTrackingEvent(
                UUID.randomUUID(),
                tenantId,
                locked.id(),
                TrackingEventSource.MERCHANT_MANUAL,
                null,
                SafeMetadataSanitizer.sanitizeSummary(rawStatus, 120),
                targetState,
                summary,
                null,
                now,
                now));

        Shipment refreshed = reloadShipment(tenantId, locked.id());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("orderId", locked.orderId().toString());
        meta.put("priorState", locked.state().name());
        meta.put("newState", targetState.name());
        meta.put("summary", summary);
        if (targetState == ShipmentState.RETURNED_TO_ORIGIN) {
            meta.put("phase7cInspectionHandoff", "AWAITING_RETURN_INSPECTION");
        }
        recordAuditAndOutbox(tenantId, refreshed, actorId, auditAction, outboxType, meta, now, correlationId);
    }

    private void recordAuditAndOutbox(
            UUID tenantId,
            Shipment shipment,
            String actorId,
            String auditAction,
            String outboxType,
            Map<String, Object> meta,
            Instant now,
            String correlationId) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                ActorType.MERCHANT_USER,
                null,
                auditAction,
                "shipment:" + shipment.id(),
                AuditResult.SUCCESS,
                SafeMetadataSanitizer.sanitizeMap(meta),
                now,
                correlationId));

        Map<String, Object> payload = new LinkedHashMap<>(meta);
        payload.put("shipmentId", shipment.id().toString());
        payload.put("orderId", shipment.orderId().toString());
        payload.put("state", shipment.state().name());
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "SHIPMENT",
                shipment.id().toString(),
                shipment.version(),
                outboxType,
                1,
                payload,
                now,
                null));
    }

    private Shipment reloadShipment(UUID tenantId, UUID shipmentId) {
        return shipmentRepository
                .findById(tenantId, shipmentId)
                .orElseThrow(() -> new IllegalStateException("Shipment disappeared after update"));
    }

    private ShipmentResponse toResponse(UUID tenantId, Shipment s, boolean replay) {
        List<ShipmentItem> items = shipmentRepository.findItemsByShipmentId(tenantId, s.id());
        InvoiceSummary inv = (s.state() == ShipmentState.DRAFT || s.state() == ShipmentState.PACKED)
                ? null
                : orderFulfilmentPort
                        .findInvoiceSummaryByShipmentId(tenantId, s.id())
                        .orElse(null);
        return ShippingParcelCalculator.toResponse(s, items, inv, replay);
    }

    private static String buildPhase7CHandoffSummary(String reason, String handoffNote) {
        StringBuilder sb = new StringBuilder("phase7c_handoff: awaiting_return_inspection");
        if (reason != null) {
            sb.append(" | reason=").append(reason);
        }
        if (handoffNote != null) {
            sb.append(" | note=").append(handoffNote);
        }
        String built = sb.toString();
        return built.length() > 240 ? built.substring(0, 240) : built;
    }

    private static String sanitizeOptional(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return SafeMetadataSanitizer.sanitizeSummary(raw.trim(), maxLen);
    }

    private static String normalizeTrackingUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (!SAFE_HTTPS_URL.matcher(trimmed).matches()) {
            throw CommerceOsException.validationFailed(
                    "Tracking URL must use https.",
                    List.of(new FieldViolation("/trackingUrl", "Tracking URL must be a valid https URL.", "INVALID")));
        }
        return trimmed;
    }

    private record LockedShipmentBundle(OrderFulfilmentContext orderCtx, Shipment shipment) {}
}
