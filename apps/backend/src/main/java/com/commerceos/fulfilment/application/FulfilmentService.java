package com.commerceos.fulfilment.application;

import com.commerceos.fulfilment.application.FulfilmentDtos.CreateShipmentItemRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.CreateShipmentRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.DispatchShipmentRequest;
import com.commerceos.fulfilment.application.FulfilmentDtos.OrderShipmentsResponse;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentItemResponse;
import com.commerceos.fulfilment.application.FulfilmentDtos.ShipmentResponse;
import com.commerceos.fulfilment.domain.Shipment;
import com.commerceos.fulfilment.domain.ShipmentItem;
import com.commerceos.fulfilment.domain.ShipmentState;
import com.commerceos.fulfilment.internal.persistence.ShipmentJdbcRepository;
import com.commerceos.inventory.application.InventoryReadFacade;
import com.commerceos.inventory.application.InventoryReadFacade.StockLocationSummary;
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.DispatchAllocatedCommand;
import com.commerceos.inventory.application.InventoryReservationPort.DispatchLineDemand;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationResult;
import com.commerceos.inventory.domain.ReservationStatus;
import com.commerceos.orders.application.OrderFulfilmentPort;
import com.commerceos.orders.application.OrderFulfilmentPort.DispatchSettlementOutcome;
import com.commerceos.orders.application.OrderFulfilmentPort.InvoiceSummary;
import com.commerceos.orders.application.OrderFulfilmentPort.OrderFulfilmentContext;
import com.commerceos.orders.application.OrderFulfilmentPort.RecordDeliveryCommand;
import com.commerceos.orders.application.OrderFulfilmentPort.SettleDispatchCommand;
import com.commerceos.orders.application.OrderIdempotencyPort;
import com.commerceos.orders.application.OrderIdempotencyPort.IdempotencyBeginOutcome;
import com.commerceos.orders.application.OrderInvoiceService;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderAddonType;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderItemAddon;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authoritative manual fulfilment orchestrator supporting partial shipments, packing, atomic
 * inventory/invoice dispatch, delivery confirmation, and provider-neutral lifecycle guards.
 */
@Service
public class FulfilmentService {

    private static final String DEFAULT_CARRIER = "MANUAL";
    private static final String EVENT_SHIPMENT_CREATED = "fulfilment.shipment.created.v1";
    private static final String EVENT_SHIPMENT_PACKED = "fulfilment.shipment.packed.v1";
    private static final String EVENT_SHIPMENT_DISPATCHED = "fulfilment.shipment.dispatched.v1";
    private static final String EVENT_SHIPMENT_DELIVERED = "fulfilment.shipment.delivered.v1";

    private static final Duration IDEMPOTENCY_TTL = Duration.ofDays(7);
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    private static final Pattern SAFE_HTTPS_URL = Pattern.compile("^https://[A-Za-z0-9.-]+(:[0-9]+)?(/.*)?$");

    private final MerchantAuthorizationGuard authGuard;
    private final ShipmentJdbcRepository shipmentRepository;
    private final OrderFulfilmentPort orderFulfilmentPort;
    private final OrderIdempotencyPort orderIdempotencyPort;
    private final InventoryReservationPort inventoryReservationPort;
    private final InventoryReadFacade inventoryReadFacade;
    private final OrderInvoiceService orderInvoiceService;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public FulfilmentService(
            MerchantAuthorizationGuard authGuard,
            ShipmentJdbcRepository shipmentRepository,
            OrderFulfilmentPort orderFulfilmentPort,
            OrderIdempotencyPort orderIdempotencyPort,
            InventoryReservationPort inventoryReservationPort,
            InventoryReadFacade inventoryReadFacade,
            OrderInvoiceService orderInvoiceService,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            JsonMapper jsonMapper,
            Clock clock) {
        this.authGuard = Objects.requireNonNull(authGuard, "authGuard must not be null");
        this.shipmentRepository = Objects.requireNonNull(shipmentRepository, "shipmentRepository must not be null");
        this.orderFulfilmentPort = Objects.requireNonNull(orderFulfilmentPort, "orderFulfilmentPort must not be null");
        this.orderIdempotencyPort =
                Objects.requireNonNull(orderIdempotencyPort, "orderIdempotencyPort must not be null");
        this.inventoryReservationPort =
                Objects.requireNonNull(inventoryReservationPort, "inventoryReservationPort must not be null");
        this.inventoryReadFacade = Objects.requireNonNull(inventoryReadFacade, "inventoryReadFacade must not be null");
        this.orderInvoiceService = Objects.requireNonNull(orderInvoiceService, "orderInvoiceService must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public OrderShipmentsResponse listOrderShipments(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFILMENT_VIEW);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<Shipment> shipments = shipmentRepository.findByOrderId(tenantId, orderId);
            List<ShipmentItem> allItems = shipmentRepository.findItemsByOrderId(tenantId, orderId);
            Map<UUID, List<ShipmentItem>> itemsByShipmentId = new LinkedHashMap<>();
            for (ShipmentItem item : allItems) {
                itemsByShipmentId
                        .computeIfAbsent(item.shipmentId(), k -> new ArrayList<>())
                        .add(item);
            }
            List<ShipmentResponse> responses = shipments.stream()
                    .map(s -> toResponse(
                            s,
                            itemsByShipmentId.getOrDefault(s.id(), List.of()),
                            lookupInvoiceSummary(tenantId, s),
                            false))
                    .toList();
            return new OrderShipmentsResponse(orderId, responses);
        });
    }

    public ShipmentResponse getShipment(AuthenticatedActor actor, UUID tenantId, UUID shipmentId) {
        authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFILMENT_VIEW);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Shipment s = shipmentRepository
                    .findById(tenantId, shipmentId)
                    .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
            List<ShipmentItem> items = shipmentRepository.findItemsByShipmentId(tenantId, shipmentId);
            return toResponse(s, items, lookupInvoiceSummary(tenantId, s), false);
        });
    }

    public ShipmentResponse createShipment(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            String rawIdempotencyKey,
            CreateShipmentRequest request) {
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String keyHash = sha256Hex(validateRequiredIdempotencyKey(rawIdempotencyKey));
        String carrier = normalizeCarrier(request.carrier(), "/carrier");
        String trackingNumber = normalizeOptionalScalar(request.trackingNumber(), "/trackingNumber", 120);
        String trackingUrl = normalizeTrackingUrl(request.trackingUrl());
        Map<UUID, Integer> requestedQtyByItem = validateCreateItems(request.items());
        String requestHash = buildCreateRequestHash(orderId, carrier, trackingNumber, trackingUrl, requestedQtyByItem);
        String actorScope = "MERCHANT_USER:" + workspace.merchantUserId();
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);

            orderIdempotencyPort.acquireOperationLock(tenantId, actorScope, "SHIPMENT_CREATE", keyHash);
            OrderFulfilmentContext orderCtx = orderFulfilmentPort.lockOrderAndItemsForFulfilment(tenantId, orderId);
            Instant now = orderCtx.dbNow();

            IdempotencyBeginOutcome idem = orderIdempotencyPort.beginOrReplay(
                    tenantId, actorScope, "SHIPMENT_CREATE", keyHash, requestHash, now, IDEMPOTENCY_TTL);
            if (idem.replayed()) {
                Shipment existing = shipmentRepository
                        .findById(tenantId, idem.existingResourceId())
                        .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
                List<ShipmentItem> existingItems = shipmentRepository.findItemsByShipmentId(tenantId, existing.id());
                return toResponse(existing, existingItems, lookupInvoiceSummary(tenantId, existing), true);
            }

            Order order = orderCtx.order();
            assertOrderFulfillable(order);
            List<Shipment> existingShipments = shipmentRepository.lockByOrderIdForUpdate(tenantId, orderId);
            List<ShipmentItem> existingItems = shipmentRepository.findItemsByOrderId(tenantId, orderId);

            Map<UUID, Integer> alreadyCommittedByItem = computeCommittedByItem(existingShipments, existingItems);
            Map<UUID, OrderItem> orderItemMap = new LinkedHashMap<>();
            for (OrderItem oi : orderCtx.items()) {
                orderItemMap.put(oi.id(), oi);
            }

            for (Map.Entry<UUID, Integer> req : requestedQtyByItem.entrySet()) {
                OrderItem oi = orderItemMap.get(req.getKey());
                if (oi == null) {
                    throw CommerceOsException.validationFailed(
                            "Shipment item does not belong to target order.",
                            List.of(new FieldViolation(
                                    "/items",
                                    "Order item " + req.getKey() + " does not belong to order " + orderId + ".",
                                    "ORDER_ITEM_NOT_IN_ORDER")));
                }
                int committed = alreadyCommittedByItem.getOrDefault(oi.id(), 0);
                int maxEligible = Math.min(oi.allocatedQty(), oi.orderedQty() - oi.cancelledQty());
                int remaining = maxEligible - committed;
                if (req.getValue() > remaining) {
                    throw CommerceOsException.conflict("Requested shipment quantity ("
                            + req.getValue()
                            + ") exceeds remaining fulfillable quantity ("
                            + Math.max(0, remaining)
                            + ") for item "
                            + oi.id()
                            + ".");
                }
            }

            UUID originLocationId = resolveOriginLocationId(tenantId, order);
            UUID shipmentId = UUID.randomUUID();
            Shipment shipment = new Shipment(
                    shipmentId,
                    tenantId,
                    orderId,
                    originLocationId,
                    carrier,
                    trackingNumber,
                    trackingUrl,
                    ShipmentState.DRAFT,
                    rawIdempotencyKey.trim(),
                    order.addressSnapshotJson(),
                    0L,
                    actorId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    1L,
                    now,
                    now);
            shipmentRepository.insertShipment(shipment);

            List<ShipmentItem> shipmentItems = new ArrayList<>(requestedQtyByItem.size());
            requestedQtyByItem.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> shipmentItems.add(new ShipmentItem(
                            UUID.randomUUID(), tenantId, shipmentId, orderId, entry.getKey(), entry.getValue(), now)));
            shipmentRepository.insertShipmentItems(shipmentItems);

            orderIdempotencyPort.markCompleted(tenantId, idem.recordId(), shipmentId, now);

            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    actorId,
                    ActorType.MERCHANT_USER,
                    null,
                    "fulfilment.shipment_created",
                    "shipment:" + shipmentId,
                    AuditResult.SUCCESS,
                    Map.of("orderId", orderId.toString(), "carrier", carrier, "itemCount", shipmentItems.size()),
                    now,
                    correlationId));

            outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                    tenantId,
                    UUID.randomUUID(),
                    "SHIPMENT",
                    shipmentId.toString(),
                    1L,
                    EVENT_SHIPMENT_CREATED,
                    1,
                    Map.of(
                            "shipmentId", shipmentId.toString(),
                            "orderId", orderId.toString(),
                            "carrier", carrier,
                            "state", ShipmentState.DRAFT.name()),
                    now,
                    null));

            return toResponse(shipment, shipmentItems, null, false);
        });
    }

    public ShipmentResponse packShipment(
            AuthenticatedActor actor, UUID tenantId, UUID shipmentId, String rawIdempotencyKey) {
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String keyHash = normalizeOptionalIdempotencyKeyHash(rawIdempotencyKey);
        String actorScope = "MERCHANT_USER:" + workspace.merchantUserId();
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);

            IdempotencyBeginOutcome idem = beginOptionalIdempotency(
                    tenantId, actorScope, "SHIPMENT_PACK", keyHash, sha256Hex("PACK:" + shipmentId));

            Shipment snapshot = shipmentRepository
                    .findById(tenantId, shipmentId)
                    .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
            OrderFulfilmentContext orderCtx =
                    orderFulfilmentPort.lockOrderAndItemsForFulfilment(tenantId, snapshot.orderId());
            Shipment locked = shipmentRepository
                    .lockByIdForUpdate(tenantId, shipmentId)
                    .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));

            if (idem != null && idem.replayed() && !shipmentId.equals(idem.existingResourceId())) {
                throw CommerceOsException.of(
                        ApiErrorCode.IDEMPOTENCY_CONFLICT, "Idempotency-Key belongs to a different shipment.");
            }
            if (locked.state() == ShipmentState.PACKED) {
                completeOptionalIdempotency(tenantId, idem, locked.id(), clock.instant());
                List<ShipmentItem> items = shipmentRepository.findItemsByShipmentId(tenantId, locked.id());
                return toResponse(locked, items, lookupInvoiceSummary(tenantId, locked), true);
            }
            if (!locked.state().canTransitionTo(ShipmentState.PACKED)) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Shipment in state " + locked.state() + " cannot be packed.");
            }

            Order order = orderCtx.order();
            assertOrderFulfillable(order);
            verifyOrderAllocationIntact(tenantId, order);

            Instant now = orderCtx.dbNow();
            orderFulfilmentPort.markProcessingForPacking(
                    tenantId, order.id(), ActorType.MERCHANT_USER, actorId, correlationId);
            int updated = shipmentRepository.markPacked(tenantId, shipmentId, locked.version(), actorId, now, now);
            if (updated != 1) {
                throw CommerceOsException.conflict("Concurrent modification prevented packing shipment " + shipmentId);
            }
            completeOptionalIdempotency(tenantId, idem, shipmentId, now);

            Shipment packed = shipmentRepository
                    .findById(tenantId, shipmentId)
                    .orElseThrow(() -> new IllegalStateException("Shipment disappeared after pack"));
            List<ShipmentItem> items = shipmentRepository.findItemsByShipmentId(tenantId, shipmentId);

            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    actorId,
                    ActorType.MERCHANT_USER,
                    null,
                    "fulfilment.shipment_packed",
                    "shipment:" + shipmentId,
                    AuditResult.SUCCESS,
                    Map.of("orderId", packed.orderId().toString()),
                    now,
                    correlationId));

            outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                    tenantId,
                    UUID.randomUUID(),
                    "SHIPMENT",
                    shipmentId.toString(),
                    packed.version(),
                    EVENT_SHIPMENT_PACKED,
                    1,
                    Map.of(
                            "shipmentId", shipmentId.toString(),
                            "orderId", packed.orderId().toString(),
                            "state", ShipmentState.PACKED.name()),
                    now,
                    null));

            return toResponse(packed, items, null, false);
        });
    }

    private record DispatchTxResult(ShipmentResponse response, UUID invoiceIdToRender) {}

    private record ValidatedDispatchItems(
            Map<UUID, Integer> dispatchedQtyByOrderItemId, List<DispatchLineDemand> inventoryDemands) {}

    public ShipmentResponse dispatchShipment(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID shipmentId,
            String rawIdempotencyKey,
            DispatchShipmentRequest request) {
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String keyHash = normalizeOptionalIdempotencyKeyHash(rawIdempotencyKey);
        DispatchInputs inputs = normalizeDispatchInputs(request);
        String requestHash =
                buildDispatchRequestHash(shipmentId, inputs.carrier(), inputs.trackingNumber(), inputs.url());
        String actorScope = "MERCHANT_USER:" + workspace.merchantUserId();
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        DispatchTxResult txResult = tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);

            IdempotencyBeginOutcome idem =
                    beginOptionalIdempotency(tenantId, actorScope, "SHIPMENT_DISPATCH", keyHash, requestHash);

            Shipment snapshot = shipmentRepository
                    .findById(tenantId, shipmentId)
                    .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
            OrderFulfilmentContext orderCtx =
                    orderFulfilmentPort.lockOrderAndItemsForFulfilment(tenantId, snapshot.orderId());
            Shipment locked = shipmentRepository
                    .lockByIdForUpdate(tenantId, shipmentId)
                    .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));

            assertIdempotentShipmentMatch(idem, shipmentId);
            if (locked.state() == ShipmentState.SHIPPED || locked.state() == ShipmentState.DELIVERED) {
                completeOptionalIdempotency(tenantId, idem, locked.id(), clock.instant());
                List<ShipmentItem> existingItems = shipmentRepository.findItemsByShipmentId(tenantId, locked.id());
                return new DispatchTxResult(
                        toResponse(locked, existingItems, lookupInvoiceSummary(tenantId, locked), true), null);
            }
            if (locked.state() != ShipmentState.PACKED) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Shipment must be PACKED before dispatch (current state: " + locked.state() + ").");
            }

            Order order = orderCtx.order();
            assertOrderFulfillable(order);
            List<ShipmentItem> shipmentItems = shipmentRepository.findItemsByShipmentId(tenantId, shipmentId);
            ValidatedDispatchItems validated = validateAndBuildDispatchDemands(orderCtx, shipmentItems);

            // Rank 7: Deduct allocated and physical on-hand stock atomically in sorted inventoryId order.
            inventoryReservationPort.dispatchAllocated(new DispatchAllocatedCommand(
                    tenantId,
                    order.id(),
                    shipmentId,
                    locked.originLocationId(),
                    order.stockReservationGroupId(),
                    ActorType.MERCHANT_USER,
                    actorId,
                    "Dispatched shipment " + shipmentId + " for order "
                            + order.displayNumber().value(),
                    validated.inventoryDemands()));

            String finalCarrier = inputs.carrier() != null ? inputs.carrier() : locked.carrier();
            String finalTracking = inputs.trackingNumber() != null ? inputs.trackingNumber() : locked.trackingNumber();
            String finalUrl = inputs.url() != null ? inputs.url() : locked.trackingUrl();
            Instant now = orderCtx.dbNow();

            int updated = shipmentRepository.markDispatched(
                    tenantId, shipmentId, locked.version(), finalCarrier, finalTracking, finalUrl, actorId, now, now);
            if (updated != 1) {
                throw CommerceOsException.conflict(
                        "Concurrent modification prevented dispatch of shipment " + shipmentId);
            }

            // Rank 8: Update order shipped quantities, transition CONFIRMED -> PROCESSING, and issue ADR-009 invoice.
            DispatchSettlementOutcome settled =
                    orderFulfilmentPort.settleDispatchAndIssueInvoice(new SettleDispatchCommand(
                            tenantId,
                            order.id(),
                            shipmentId,
                            locked.originLocationId(),
                            finalCarrier,
                            finalTracking,
                            validated.dispatchedQtyByOrderItemId(),
                            ActorType.MERCHANT_USER,
                            actorId,
                            correlationId));

            completeOptionalIdempotency(tenantId, idem, shipmentId, now);
            Shipment dispatched = shipmentRepository
                    .findById(tenantId, shipmentId)
                    .orElseThrow(() -> new IllegalStateException("Shipment disappeared after dispatch"));
            recordDispatchAuditAndOutbox(
                    tenantId, order, dispatched, settled, finalCarrier, finalTracking, actorId, now, correlationId);

            return new DispatchTxResult(
                    toResponse(
                            dispatched,
                            shipmentItems,
                            new InvoiceSummary(settled.invoiceId(), settled.invoiceNumber()),
                            false),
                    settled.invoiceNewlyIssued() ? settled.invoiceId() : null);
        });

        // Perform PDF rendering & S3 upload strictly outside database transaction locks.
        if (txResult.invoiceIdToRender() != null) {
            orderInvoiceService.tryGenerateAndStorePdfBestEffort(tenantId, txResult.invoiceIdToRender());
        }
        return txResult.response();
    }

    private record DispatchInputs(String carrier, String trackingNumber, String url) {}

    private DispatchInputs normalizeDispatchInputs(DispatchShipmentRequest request) {
        if (request == null) {
            return new DispatchInputs(null, null, null);
        }
        String reqCarrier = request.carrier() != null && !request.carrier().isBlank()
                ? normalizeCarrier(request.carrier(), "/carrier")
                : null;
        String reqTracking = normalizeOptionalScalar(request.trackingNumber(), "/trackingNumber", 120);
        String reqUrl = normalizeTrackingUrl(request.trackingUrl());
        return new DispatchInputs(reqCarrier, reqTracking, reqUrl);
    }

    private static void assertIdempotentShipmentMatch(IdempotencyBeginOutcome idem, UUID shipmentId) {
        if (idem != null && idem.replayed() && !shipmentId.equals(idem.existingResourceId())) {
            throw CommerceOsException.of(
                    ApiErrorCode.IDEMPOTENCY_CONFLICT, "Idempotency-Key belongs to a different shipment.");
        }
    }

    private static ValidatedDispatchItems validateAndBuildDispatchDemands(
            OrderFulfilmentContext orderCtx, List<ShipmentItem> shipmentItems) {
        if (shipmentItems.isEmpty()) {
            throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Shipment contains no items to dispatch.");
        }
        Map<UUID, OrderItem> orderItemById = new LinkedHashMap<>();
        for (OrderItem oi : orderCtx.items()) {
            orderItemById.put(oi.id(), oi);
        }
        Map<UUID, Integer> dispatchedQtyByOrderItemId = new LinkedHashMap<>();
        List<DispatchLineDemand> inventoryDemands = new ArrayList<>();
        for (ShipmentItem si : shipmentItems) {
            OrderItem oi = orderItemById.get(si.orderItemId());
            if (oi == null) {
                throw CommerceOsException.conflict("Shipment item references unknown order line.");
            }
            int maxEligible = Math.min(oi.allocatedQty(), oi.orderedQty() - oi.cancelledQty());
            if (oi.shippedQty() + si.quantity() > maxEligible) {
                throw CommerceOsException.conflict(
                        "Dispatching shipment would exceed allocated quantity on order item " + oi.id() + ".");
            }
            dispatchedQtyByOrderItemId.put(oi.id(), si.quantity());
            inventoryDemands.add(new DispatchLineDemand(oi.variantId(), si.quantity()));
            addComponentDemands(orderCtx, oi.id(), si.quantity(), inventoryDemands);
        }
        return new ValidatedDispatchItems(dispatchedQtyByOrderItemId, inventoryDemands);
    }

    private static void addComponentDemands(
            OrderFulfilmentContext orderCtx,
            UUID orderItemId,
            int shippedQty,
            List<DispatchLineDemand> inventoryDemands) {
        for (OrderItemAddon addon : orderCtx.addonsByItemId().getOrDefault(orderItemId, List.of())) {
            if (addon.type() == OrderAddonType.OPTION_COMPONENT && addon.componentVariantIdSnapshot() != null) {
                int unitsPerItem = Math.max(1, addon.componentUnitsPerItem());
                inventoryDemands.add(new DispatchLineDemand(
                        addon.componentVariantIdSnapshot(), Math.multiplyExact(shippedQty, unitsPerItem)));
            }
        }
    }

    private void recordDispatchAuditAndOutbox(
            UUID tenantId,
            Order order,
            Shipment dispatched,
            DispatchSettlementOutcome settled,
            String finalCarrier,
            String finalTracking,
            String actorId,
            Instant now,
            String correlationId) {
        UUID shipmentId = dispatched.id();
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                ActorType.MERCHANT_USER,
                null,
                "fulfilment.shipment_dispatched",
                "shipment:" + shipmentId,
                AuditResult.SUCCESS,
                Map.of(
                        "orderId", order.id().toString(),
                        "carrier", finalCarrier,
                        "invoiceNumber", settled.invoiceNumber()),
                now,
                correlationId));

        Map<String, Object> outboxPayload = new LinkedHashMap<>();
        outboxPayload.put("shipmentId", shipmentId.toString());
        outboxPayload.put("orderId", order.id().toString());
        outboxPayload.put("carrier", finalCarrier);
        if (finalTracking != null) {
            outboxPayload.put("trackingNumber", finalTracking);
        }
        outboxPayload.put("invoiceId", settled.invoiceId().toString());
        outboxPayload.put("invoiceNumber", settled.invoiceNumber());
        outboxPayload.put("state", ShipmentState.SHIPPED.name());
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "SHIPMENT",
                shipmentId.toString(),
                dispatched.version(),
                EVENT_SHIPMENT_DISPATCHED,
                1,
                outboxPayload,
                now,
                null));
    }

    public ShipmentResponse deliverShipment(
            AuthenticatedActor actor, UUID tenantId, UUID shipmentId, String rawIdempotencyKey) {
        var workspace = authGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP);
        String keyHash = normalizeOptionalIdempotencyKeyHash(rawIdempotencyKey);
        String actorScope = "MERCHANT_USER:" + workspace.merchantUserId();
        String actorId = workspace.merchantUserId().toString();
        String correlationId = MDC.get("correlationId");

        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, workspace.merchantUserId(), WorkspacePermission.ORDER_FULFIL_SHIP);

            IdempotencyBeginOutcome idem = beginOptionalIdempotency(
                    tenantId, actorScope, "SHIPMENT_DELIVER", keyHash, sha256Hex("DELIVER:" + shipmentId));

            Shipment snapshot = shipmentRepository
                    .findById(tenantId, shipmentId)
                    .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));
            OrderFulfilmentContext orderCtx =
                    orderFulfilmentPort.lockOrderAndItemsForFulfilment(tenantId, snapshot.orderId());
            List<Shipment> orderShipments = shipmentRepository.lockByOrderIdForUpdate(tenantId, snapshot.orderId());
            Shipment locked = orderShipments.stream()
                    .filter(s -> s.id().equals(shipmentId))
                    .findFirst()
                    .orElseThrow(() -> CommerceOsException.notFound("Shipment was not found."));

            if (idem != null && idem.replayed() && !shipmentId.equals(idem.existingResourceId())) {
                throw CommerceOsException.of(
                        ApiErrorCode.IDEMPOTENCY_CONFLICT, "Idempotency-Key belongs to a different shipment.");
            }
            if (locked.state() == ShipmentState.DELIVERED) {
                completeOptionalIdempotency(tenantId, idem, locked.id(), clock.instant());
                List<ShipmentItem> items = shipmentRepository.findItemsByShipmentId(tenantId, locked.id());
                return toResponse(locked, items, lookupInvoiceSummary(tenantId, locked), true);
            }
            if (locked.state() != ShipmentState.SHIPPED && locked.state() != ShipmentState.DELIVERY_EXCEPTION) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Shipment must be SHIPPED before delivery confirmation (current state: "
                                + locked.state()
                                + ").");
            }

            List<ShipmentItem> shipmentItems = shipmentRepository.findItemsByShipmentId(tenantId, shipmentId);
            Map<UUID, Integer> deliveredQtyByOrderItemId = new LinkedHashMap<>();
            for (ShipmentItem si : shipmentItems) {
                deliveredQtyByOrderItemId.merge(si.orderItemId(), si.quantity(), Math::addExact);
            }

            Instant now = orderCtx.dbNow();
            int updated = shipmentRepository.markDelivered(
                    tenantId, shipmentId, locked.state(), locked.version(), actorId, now, now);
            if (updated != 1) {
                throw CommerceOsException.conflict("Concurrent modification prevented delivery confirmation.");
            }

            boolean allShipmentsDelivered = orderShipments.stream()
                    .filter(s -> s.state().consumesOrderAllowance())
                    .allMatch(s -> s.id().equals(shipmentId) || s.state() == ShipmentState.DELIVERED);

            orderFulfilmentPort.recordDeliveryOnOrder(new RecordDeliveryCommand(
                    tenantId,
                    locked.orderId(),
                    shipmentId,
                    deliveredQtyByOrderItemId,
                    allShipmentsDelivered,
                    ActorType.MERCHANT_USER,
                    actorId,
                    correlationId));

            completeOptionalIdempotency(tenantId, idem, shipmentId, now);

            Shipment delivered = shipmentRepository
                    .findById(tenantId, shipmentId)
                    .orElseThrow(() -> new IllegalStateException("Shipment disappeared after delivery"));

            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    actorId,
                    ActorType.MERCHANT_USER,
                    null,
                    "fulfilment.shipment_delivered",
                    "shipment:" + shipmentId,
                    AuditResult.SUCCESS,
                    Map.of("orderId", delivered.orderId().toString()),
                    now,
                    correlationId));

            outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                    tenantId,
                    UUID.randomUUID(),
                    "SHIPMENT",
                    shipmentId.toString(),
                    delivered.version(),
                    EVENT_SHIPMENT_DELIVERED,
                    1,
                    Map.of(
                            "shipmentId", shipmentId.toString(),
                            "orderId", delivered.orderId().toString(),
                            "state", ShipmentState.DELIVERED.name()),
                    now,
                    null));

            return toResponse(delivered, shipmentItems, lookupInvoiceSummary(tenantId, delivered), false);
        });
    }

    private void assertOrderFulfillable(Order order) {
        if (order.status() != OrderStatus.CONFIRMED && order.status() != OrderStatus.PROCESSING) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Order in status " + order.status() + " is not eligible for fulfilment.");
        }
        if (order.exceptionFlag()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Order has an unresolved exception and cannot be fulfilled.");
        }
    }

    private void verifyOrderAllocationIntact(UUID tenantId, Order order) {
        if (order.stockReservationGroupId() == null) {
            return;
        }
        Optional<ReservationResult> group =
                inventoryReservationPort.findById(tenantId, order.stockReservationGroupId());
        if (group.isEmpty() || group.get().status() != ReservationStatus.ALLOCATED) {
            throw CommerceOsException.of(
                    ApiErrorCode.STOCK_UNAVAILABLE, "Order stock allocations are not active for packing.");
        }
    }

    private UUID resolveOriginLocationId(UUID tenantId, Order order) {
        if (order.policySnapshotJson() != null && !order.policySnapshotJson().isBlank()) {
            try {
                JsonNode policy = jsonMapper.readTree(order.policySnapshotJson());
                JsonNode node = policy.path("originLocationId");
                if (!node.isMissingNode()
                        && !node.isNull()
                        && !node.asString("").isBlank()) {
                    return UUID.fromString(node.asString(""));
                }
            } catch (RuntimeException ignored) {
                // Fall back to active location below.
            }
        }
        return inventoryReadFacade
                .findActiveStockLocation(tenantId)
                .map(StockLocationSummary::id)
                .orElseThrow(() -> CommerceOsException.conflict("Active merchant stock origin is not configured."));
    }

    private static Map<UUID, Integer> computeCommittedByItem(List<Shipment> shipments, List<ShipmentItem> items) {
        Set<UUID> countingShipmentIds = new LinkedHashSet<>();
        for (Shipment s : shipments) {
            if (s.state().consumesOrderAllowance()) {
                countingShipmentIds.add(s.id());
            }
        }
        Map<UUID, Integer> committed = new LinkedHashMap<>();
        for (ShipmentItem item : items) {
            if (countingShipmentIds.contains(item.shipmentId())) {
                committed.merge(item.orderItemId(), item.quantity(), Math::addExact);
            }
        }
        return committed;
    }

    private InvoiceSummary lookupInvoiceSummary(UUID tenantId, Shipment shipment) {
        if (shipment.state() == ShipmentState.DRAFT || shipment.state() == ShipmentState.PACKED) {
            return null;
        }
        return orderFulfilmentPort
                .findInvoiceSummaryByShipmentId(tenantId, shipment.id())
                .orElse(null);
    }

    private static ShipmentResponse toResponse(
            Shipment s, List<ShipmentItem> items, InvoiceSummary inv, boolean replay) {
        List<ShipmentItemResponse> itemDtos = items.stream()
                .map(i -> new ShipmentItemResponse(i.id(), i.orderItemId(), i.quantity()))
                .toList();
        return new ShipmentResponse(
                s.id(),
                s.orderId(),
                s.originLocationId(),
                s.carrier(),
                s.trackingNumber(),
                s.trackingUrl(),
                s.state(),
                s.version(),
                s.packedAt(),
                s.shippedAt(),
                s.deliveredAt(),
                inv != null ? inv.invoiceId() : null,
                inv != null ? inv.invoiceNumber() : null,
                replay,
                itemDtos,
                s.provider(),
                s.providerOrderId(),
                s.providerShipmentId(),
                s.courierCompanyId(),
                s.pickupTokenNumber(),
                s.pickupScheduledAt(),
                s.providerRawStatus(),
                s.manualFallback());
    }

    private IdempotencyBeginOutcome beginOptionalIdempotency(
            UUID tenantId, String actorScope, String operation, String keyHash, String requestHash) {
        if (keyHash == null) {
            return null;
        }
        orderIdempotencyPort.acquireOperationLock(tenantId, actorScope, operation, keyHash);
        Instant now = clock.instant();
        return orderIdempotencyPort.beginOrReplay(
                tenantId, actorScope, operation, keyHash, requestHash, now, IDEMPOTENCY_TTL);
    }

    private void completeOptionalIdempotency(
            UUID tenantId, IdempotencyBeginOutcome idem, UUID resourceId, Instant updatedAt) {
        if (idem != null && !idem.replayed()) {
            orderIdempotencyPort.markCompleted(tenantId, idem.recordId(), resourceId, updatedAt);
        }
    }

    private static Map<UUID, Integer> validateCreateItems(List<CreateShipmentItemRequest> items) {
        Map<UUID, Integer> qtyByItem = new LinkedHashMap<>();
        Set<UUID> seen = new LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            CreateShipmentItemRequest item = items.get(i);
            if (!seen.add(item.orderItemId())) {
                throw CommerceOsException.validationFailed(
                        "Duplicate orderItemId in shipment creation request.",
                        List.of(new FieldViolation(
                                "/items/" + i + "/orderItemId",
                                "Duplicate orderItemId is not allowed.",
                                "DUPLICATE_ITEM")));
            }
            qtyByItem.put(item.orderItemId(), item.quantity());
        }
        return qtyByItem;
    }

    private static String validateRequiredIdempotencyKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header is required.",
                    List.of(new FieldViolation("/Idempotency-Key", "Idempotency-Key is required.", "REQUIRED")));
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH || trimmed.chars().anyMatch(ch -> ch < 0x21 || ch > 0x7E)) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key header format is invalid.",
                    List.of(new FieldViolation(
                            "/Idempotency-Key",
                            "Idempotency-Key must be 1..128 printable ASCII characters without spaces.",
                            "INVALID_FORMAT")));
        }
        return trimmed;
    }

    private static String normalizeOptionalIdempotencyKeyHash(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return null;
        }
        return sha256Hex(validateRequiredIdempotencyKey(rawKey));
    }

    private static String normalizeCarrier(String rawCarrier, String pointer) {
        if (rawCarrier == null || rawCarrier.isBlank()) {
            return DEFAULT_CARRIER;
        }
        return normalizeRequiredSafeScalar(rawCarrier, pointer, 120);
    }

    private static String normalizeOptionalScalar(String raw, String pointer, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return normalizeRequiredSafeScalar(raw, pointer, maxLen);
    }

    private static String normalizeRequiredSafeScalar(String raw, String pointer, int maxLen) {
        String normalized = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC);
        if (normalized.isEmpty() || normalized.length() > maxLen) {
            throw CommerceOsException.validationFailed(
                    "Invalid text field length.",
                    List.of(new FieldViolation(
                            pointer, "Length must be between 1 and " + maxLen + ".", "OUT_OF_RANGE")));
        }
        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            int type = Character.getType(cp);
            if (cp < 0x20 || cp == 0x7F || type == Character.FORMAT || type == Character.CONTROL) {
                throw CommerceOsException.validationFailed(
                        "Control or invisible formatting characters are prohibited.",
                        List.of(new FieldViolation(pointer, "Disallowed control characters.", "INVALID_CHARACTERS")));
            }
            i += Character.charCount(cp);
        }
        return normalized;
    }

    private static String normalizeTrackingUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String clean = normalizeRequiredSafeScalar(rawUrl, "/trackingUrl", 512);
        String lower = clean.toLowerCase(Locale.ROOT);
        if (!SAFE_HTTPS_URL.matcher(clean).matches()
                || lower.contains("://localhost")
                || lower.contains("://127.")
                || lower.contains("://[::1]")) {
            throw CommerceOsException.validationFailed(
                    "Invalid tracking URL.",
                    List.of(new FieldViolation(
                            "/trackingUrl", "Tracking URL must be a valid public HTTPS URL.", "INVALID_URL")));
        }
        return clean;
    }

    private static String buildCreateRequestHash(
            UUID orderId, String carrier, String trackingNumber, String trackingUrl, Map<UUID, Integer> qtyByItem) {
        StringBuilder sb = new StringBuilder();
        sb.append(orderId)
                .append('|')
                .append(carrier)
                .append('|')
                .append(trackingNumber == null ? "" : trackingNumber)
                .append('|')
                .append(trackingUrl == null ? "" : trackingUrl);
        qtyByItem.entrySet().stream()
                .sorted(Comparator.comparing(e -> e.getKey().toString()))
                .forEach(e -> sb.append('|').append(e.getKey()).append(':').append(e.getValue()));
        return sha256Hex(sb.toString());
    }

    private static String buildDispatchRequestHash(
            UUID shipmentId, String carrier, String trackingNumber, String trackingUrl) {
        return sha256Hex("DISPATCH|"
                + shipmentId
                + "|"
                + (carrier == null ? "" : carrier)
                + "|"
                + (trackingNumber == null ? "" : trackingNumber)
                + "|"
                + (trackingUrl == null ? "" : trackingUrl));
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
