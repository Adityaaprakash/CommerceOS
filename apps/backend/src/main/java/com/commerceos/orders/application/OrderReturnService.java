package com.commerceos.orders.application;

import com.commerceos.inventory.application.ReturnInventoryPort;
import com.commerceos.inventory.application.ReturnInventoryPort.ReturnDispositionCommand;
import com.commerceos.orders.application.OrderReturnDtos.CreateReturnRequest;
import com.commerceos.orders.application.OrderReturnDtos.InspectReturnRequest;
import com.commerceos.orders.application.OrderReturnDtos.ReceiveReturnRequest;
import com.commerceos.orders.application.OrderReturnDtos.ReturnEvidenceView;
import com.commerceos.orders.application.OrderReturnDtos.ReturnLineRequest;
import com.commerceos.orders.application.OrderReturnDtos.ReturnLineView;
import com.commerceos.orders.application.OrderReturnDtos.ReturnResponse;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.ReturnItem;
import com.commerceos.orders.domain.ReturnReason;
import com.commerceos.orders.domain.ReturnRequest;
import com.commerceos.orders.domain.ReturnRequestStatus;
import com.commerceos.orders.domain.ReturnResolution;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.orders.internal.persistence.ReturnRequestJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Serializes post-delivery returns with the order and inventory ledgers. Receipt records never
 * change sellable stock; only inspection applies one immutable restock or quarantine movement.
 */
@Service
public class OrderReturnService implements OrderReturnRtoPort {
    private static final int DEFAULT_RETURN_WINDOW_DAYS = 7;
    private static final Set<WorkspacePermission> MERCHANT_RETURN_READ_PERMISSIONS = EnumSet.of(
            WorkspacePermission.ORDER_CANCEL_APPROVE,
            WorkspacePermission.ORDER_FULFILMENT_VIEW,
            WorkspacePermission.ORDER_VIEW,
            WorkspacePermission.REFUND_INITIATE);

    private final OrderPaymentAccessPort orderPaymentAccessPort;
    private final OrderReturnFulfilmentPort fulfilmentPort;
    private final MerchantAuthorizationGuard merchantAuthorizationGuard;
    private final OrderJdbcRepository orderRepository;
    private final ReturnRequestJdbcRepository returnRepository;
    private final ReturnInventoryPort returnInventoryPort;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final Clock clock;
    private final ObjectMapper jsonMapper;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;

    public OrderReturnService(
            OrderPaymentAccessPort orderPaymentAccessPort,
            OrderReturnFulfilmentPort fulfilmentPort,
            MerchantAuthorizationGuard merchantAuthorizationGuard,
            OrderJdbcRepository orderRepository,
            ReturnRequestJdbcRepository returnRepository,
            ReturnInventoryPort returnInventoryPort,
            TenantTransactionExecutor tenantTxExecutor,
            Clock clock,
            ObjectMapper jsonMapper,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher) {
        this.orderPaymentAccessPort =
                Objects.requireNonNull(orderPaymentAccessPort, "orderPaymentAccessPort must not be null");
        this.fulfilmentPort = Objects.requireNonNull(fulfilmentPort, "fulfilmentPort must not be null");
        this.merchantAuthorizationGuard =
                Objects.requireNonNull(merchantAuthorizationGuard, "merchantAuthorizationGuard must not be null");
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.returnRepository = Objects.requireNonNull(returnRepository, "returnRepository must not be null");
        this.returnInventoryPort = Objects.requireNonNull(returnInventoryPort, "returnInventoryPort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
    }

    public ReturnResponse requestShopperReturn(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            List<String> guestOrderTokens,
            String idempotencyKey,
            CreateReturnRequest input) {
        String cleanKey = requireText(idempotencyKey, "Idempotency-Key");
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            orderPaymentAccessPort.authorizeAndInspectForPayment(
                    actor, tenantId, orderId, guestOrderTokens, Duration.ZERO, false);
            String requesterId = shopperActorId(actor, orderId);
            ReturnRequest replay = returnRepository
                    .findByIdempotency(tenantId, orderId, cleanKey)
                    .orElse(null);
            if (replay != null) {
                return view(replay, returnRepository.findItems(tenantId, replay.id()), true);
            }
            Order order = lockOrder(tenantId, orderId);
            List<OrderItem> orderItems = orderRepository.lockItemsByOrderIdForUpdate(tenantId, orderId);
            Instant now = clock.instant();
            validateDeliveryWindow(tenantId, order, now);
            List<ReturnItem> items = validateAndBuildItems(tenantId, order, orderItems, input, now);
            ReturnRequest request = new ReturnRequest(
                    UUID.randomUUID(),
                    tenantId,
                    orderId,
                    ActorType.SHOPPER,
                    requesterId,
                    input.reason(),
                    input.requestedResolution(),
                    ReturnRequestStatus.REQUESTED,
                    order.policySnapshotJson(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    cleanKey,
                    1L,
                    now,
                    now);
            List<ReturnItem> attached = items.stream()
                    .map(item -> withRequestId(item, request.id()))
                    .toList();
            returnRepository.insert(request, attached);
            recordEvent(request, ActorType.SHOPPER, requesterId, now, "RETURN_REQUESTED.v1");
            return view(request, attached, false);
        });
    }

    public List<ReturnResponse> listForOrder(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, List<String> guestOrderTokens) {
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            orderPaymentAccessPort.authorizeAndInspectForPayment(
                    actor, tenantId, orderId, guestOrderTokens, Duration.ZERO, false);
            return returnRepository.findByOrderId(tenantId, orderId).stream()
                    .map(request -> withEvidence(
                            tenantId, view(request, returnRepository.findItems(tenantId, request.id()), false)))
                    .toList();
        });
    }

    public ReturnResponse withdrawShopperReturn(
            AuthenticatedActor actor, UUID tenantId, UUID requestId, List<String> guestOrderTokens) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            ReturnRequest request = lockRequest(tenantId, requestId);
            orderPaymentAccessPort.authorizeAndInspectForPayment(
                    actor, tenantId, request.orderId(), guestOrderTokens, Duration.ZERO, false);
            if (request.status() != ReturnRequestStatus.REQUESTED) {
                throw CommerceOsException.conflict("Only an unreviewed return request can be withdrawn.");
            }
            Instant now = clock.instant();
            returnRepository.withdraw(tenantId, requestId, now);
            return view(reload(tenantId, requestId), returnRepository.findItems(tenantId, requestId), false);
        });
    }

    public List<ReturnResponse> merchantList(AuthenticatedActor actor, UUID tenantId) {
        return merchantList(actor, tenantId, null);
    }

    public List<ReturnResponse> merchantList(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        merchantAuthorizationGuard.requireAnyPermission(actor, tenantId, MERCHANT_RETURN_READ_PERMISSIONS);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            List<ReturnRequest> requests = orderId == null
                    ? returnRepository.findByTenant(tenantId)
                    : returnRepository.findByOrderId(tenantId, orderId);
            return requests.stream()
                    .map(request -> withEvidence(
                            tenantId, view(request, returnRepository.findItems(tenantId, request.id()), false)))
                    .toList();
        });
    }

    public ReturnResponse merchantGet(AuthenticatedActor actor, UUID tenantId, UUID requestId) {
        merchantAuthorizationGuard.requireAnyPermission(actor, tenantId, MERCHANT_RETURN_READ_PERMISSIONS);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            ReturnRequest request = requireRequest(tenantId, requestId);
            return withEvidence(tenantId, view(request, returnRepository.findItems(tenantId, requestId), false));
        });
    }

    public ReturnResponse approve(AuthenticatedActor actor, UUID tenantId, UUID requestId, String reason) {
        UUID merchantId = merchantAuthorizationGuard
                .requirePermission(actor, tenantId, WorkspacePermission.ORDER_CANCEL_APPROVE)
                .merchantUserId();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            merchantAuthorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, merchantId, WorkspacePermission.ORDER_CANCEL_APPROVE);
            ReturnRequest request = lockRequest(tenantId, requestId);
            requireStatus(request, ReturnRequestStatus.REQUESTED);
            Order order = lockOrder(tenantId, request.orderId());
            List<OrderItem> orderItems = orderRepository.lockItemsByOrderIdForUpdate(tenantId, order.id());
            validateDeliveryWindow(tenantId, order, clock.instant());
            validateCurrentEligibility(tenantId, request, orderItems);
            Instant now = clock.instant();
            returnRepository.approveItems(tenantId, requestId, now);
            returnRepository.review(
                    tenantId,
                    requestId,
                    ReturnRequestStatus.APPROVED,
                    merchantId.toString(),
                    requireText(reason, "reason"),
                    now);
            ReturnRequest approved = reload(tenantId, requestId);
            recordEvent(approved, ActorType.MERCHANT_USER, merchantId.toString(), now, "RETURN_APPROVED.v1");
            return view(approved, returnRepository.findItems(tenantId, requestId), false);
        });
    }

    public ReturnResponse reject(AuthenticatedActor actor, UUID tenantId, UUID requestId, String reason) {
        UUID merchantId = merchantAuthorizationGuard
                .requirePermission(actor, tenantId, WorkspacePermission.ORDER_CANCEL_APPROVE)
                .merchantUserId();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            merchantAuthorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, merchantId, WorkspacePermission.ORDER_CANCEL_APPROVE);
            ReturnRequest request = lockRequest(tenantId, requestId);
            requireStatus(request, ReturnRequestStatus.REQUESTED);
            Instant now = clock.instant();
            returnRepository.review(
                    tenantId,
                    requestId,
                    ReturnRequestStatus.REJECTED,
                    merchantId.toString(),
                    requireText(reason, "reason"),
                    now);
            ReturnRequest rejected = reload(tenantId, requestId);
            recordEvent(rejected, ActorType.MERCHANT_USER, merchantId.toString(), now, "RETURN_REJECTED.v1");
            return view(rejected, returnRepository.findItems(tenantId, requestId), false);
        });
    }

    public ReturnResponse receive(AuthenticatedActor actor, UUID tenantId, UUID requestId, ReceiveReturnRequest input) {
        UUID merchantId = merchantAuthorizationGuard
                .requirePermission(actor, tenantId, WorkspacePermission.ORDER_FULFIL_SHIP)
                .merchantUserId();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            merchantAuthorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, merchantId, WorkspacePermission.ORDER_FULFIL_SHIP);
            ReturnRequest request = lockRequest(tenantId, requestId);
            requireOneOf(
                    request,
                    ReturnRequestStatus.APPROVED,
                    ReturnRequestStatus.IN_TRANSIT,
                    ReturnRequestStatus.RECEIVED);
            ReturnItem item =
                    requireItem(returnRepository.lockItemsForUpdate(tenantId, requestId), input.returnItemId());
            if (input.quantity() > item.approvedQty() - item.receivedQty()) {
                throw CommerceOsException.conflict("Receipt quantity exceeds approved return quantity.");
            }
            Instant now = clock.instant();
            String operationKey = requireText(input.operationKey(), "operationKey");
            boolean inserted = returnRepository.insertReceipt(
                    UUID.randomUUID(),
                    tenantId,
                    requestId,
                    item.id(),
                    input.stockLocationId(),
                    input.quantity(),
                    operationKey,
                    merchantId.toString(),
                    now);
            if (!inserted) {
                if (!returnRepository.receiptOperationMatches(
                        tenantId, requestId, item.id(), input.stockLocationId(), input.quantity(), operationKey)) {
                    throw CommerceOsException.conflict(
                            "Receipt operation key was previously used with another payload.");
                }
                return view(reload(tenantId, requestId), returnRepository.findItems(tenantId, requestId), true);
            }
            returnRepository.addReceivedQuantity(tenantId, item.id(), input.quantity(), now);
            returnRepository.markReceived(tenantId, requestId, merchantId.toString(), now);
            ReturnRequest received = reload(tenantId, requestId);
            recordEvent(received, ActorType.MERCHANT_USER, merchantId.toString(), now, "RETURN_RECEIVED.v1");
            return view(received, returnRepository.findItems(tenantId, requestId), false);
        });
    }

    public ReturnResponse inspect(AuthenticatedActor actor, UUID tenantId, UUID requestId, InspectReturnRequest input) {
        UUID merchantId = merchantAuthorizationGuard
                .requirePermission(actor, tenantId, WorkspacePermission.INVENTORY_FULFILMENT_ADJUST)
                .merchantUserId();
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            merchantAuthorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, merchantId, WorkspacePermission.INVENTORY_FULFILMENT_ADJUST);
            ReturnRequest request = lockRequest(tenantId, requestId);
            Order order = lockOrder(tenantId, request.orderId());
            List<OrderItem> orderItems = orderRepository.lockItemsByOrderIdForUpdate(tenantId, order.id());
            ReturnItem item =
                    requireItem(returnRepository.lockItemsForUpdate(tenantId, requestId), input.returnItemId());
            String operationKey = requireText(input.operationKey(), "operationKey");
            if (returnRepository.inspectionOperationMatches(
                    tenantId,
                    requestId,
                    item.id(),
                    input.stockLocationId(),
                    input.restockQuantity(),
                    input.quarantineQuantity(),
                    operationKey)) {
                return view(reload(tenantId, requestId), returnRepository.findItems(tenantId, requestId), true);
            }
            requireOneOf(request, ReturnRequestStatus.RECEIVED, ReturnRequestStatus.INSPECTED);
            OrderItem orderItem = requireOrderItem(orderItems, item.orderItemId());
            int total = input.restockQuantity() + input.quarantineQuantity();
            if (total <= 0 || total > item.receivedQty() - item.inspectedQty()) {
                throw CommerceOsException.conflict("Inspection quantity exceeds physically received return quantity.");
            }
            if (orderItem.hasAddons() && input.restockQuantity() > 0) {
                throw CommerceOsException.conflict(
                        "Customized returns must remain in quarantine pending manual disposition.");
            }
            Instant now = clock.instant();
            boolean inspectionInserted = returnRepository.addInspection(
                    UUID.randomUUID(),
                    tenantId,
                    requestId,
                    item.id(),
                    input.stockLocationId(),
                    input.restockQuantity(),
                    input.quarantineQuantity(),
                    requireText(input.reason(), "reason"),
                    operationKey,
                    merchantId.toString(),
                    now);
            if (!inspectionInserted) {
                if (!returnRepository.inspectionOperationMatches(
                        tenantId,
                        requestId,
                        item.id(),
                        input.stockLocationId(),
                        input.restockQuantity(),
                        input.quarantineQuantity(),
                        operationKey)) {
                    throw CommerceOsException.conflict(
                            "Inspection operation key was previously used with another payload.");
                }
                return view(reload(tenantId, requestId), returnRepository.findItems(tenantId, requestId), true);
            }
            returnInventoryPort.applyReturnDisposition(new ReturnDispositionCommand(
                    tenantId,
                    request.id(),
                    orderItem.variantId(),
                    input.stockLocationId(),
                    input.restockQuantity(),
                    input.quarantineQuantity(),
                    operationKey,
                    input.reason(),
                    merchantId.toString()));
            returnRepository.addInspectedQuantity(
                    tenantId, item.id(), total, input.restockQuantity(), input.quarantineQuantity(), now);
            if (orderRepository.incrementItemReturnedQty(tenantId, order.id(), orderItem.id(), total) != 1) {
                throw CommerceOsException.conflict("Order item is no longer returnable.");
            }
            List<ReturnItem> refreshedItems = returnRepository.findItems(tenantId, requestId);
            persistFinalizedResolutionObligations(request, orderItems, refreshedItems, now);
            if (refreshedItems.stream().allMatch(line -> line.inspectedQty() == line.approvedQty())) {
                returnRepository.markResolutionPending(tenantId, requestId, "return:" + requestId, now);
            }
            ReturnRequest inspected = reload(tenantId, requestId);
            recordInspectionEvents(inspected, input, merchantId.toString(), now);
            return view(inspected, refreshedItems, false);
        });
    }

    @Override
    public void recordPhysicalRtoReceipt(RtoReceipt command) {
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        Objects.requireNonNull(command.orderId(), "orderId must not be null");
        Objects.requireNonNull(command.shipmentId(), "shipmentId must not be null");
        Objects.requireNonNull(command.stockLocationId(), "stockLocationId must not be null");
        String actorId = requireText(command.receivedBy(), "receivedBy");
        String idempotencyKey = "rto:" + command.shipmentId();

        if (returnRepository
                .findByIdempotency(command.tenantId(), command.orderId(), idempotencyKey)
                .isPresent()) {
            return;
        }
        Order order = lockOrder(command.tenantId(), command.orderId());
        List<OrderItem> orderItems = orderRepository.lockItemsByOrderIdForUpdate(command.tenantId(), order.id());
        Instant now = clock.instant();
        List<ReturnItem> items = buildRtoItems(command, orderItems, now);
        ReturnRequest request = new ReturnRequest(
                UUID.randomUUID(),
                command.tenantId(),
                command.orderId(),
                ActorType.SYSTEM,
                "rto:" + command.shipmentId(),
                ReturnReason.OTHER,
                ReturnResolution.REFUND,
                ReturnRequestStatus.RECEIVED,
                order.policySnapshotJson(),
                "Merchant-confirmed physical RTO receipt",
                actorId,
                now,
                actorId,
                now,
                rtoResolutionReference(command),
                idempotencyKey,
                1L,
                now,
                now);
        List<ReturnItem> attached =
                items.stream().map(item -> withRequestId(item, request.id())).toList();
        returnRepository.insert(request, attached);
        for (ReturnItem item : attached) {
            boolean inserted = returnRepository.insertReceipt(
                    UUID.randomUUID(),
                    command.tenantId(),
                    request.id(),
                    item.id(),
                    command.stockLocationId(),
                    item.receivedQty(),
                    "rto-receipt:" + command.shipmentId() + ":" + item.id(),
                    actorId,
                    now);
            if (!inserted) {
                throw new IllegalStateException("RTO receipt operation already exists for a new return request.");
            }
        }
        recordEvent(request, ActorType.MERCHANT_USER, actorId, now, "RETURN_RTO_ASSOCIATED.v1");
        recordEvent(request, ActorType.MERCHANT_USER, actorId, now, "RETURN_RECEIVED.v1");
    }

    private List<ReturnItem> buildRtoItems(RtoReceipt command, List<OrderItem> orderItems, Instant now) {
        if (command.items() == null || command.items().isEmpty()) {
            throw CommerceOsException.conflict("RTO receipt must contain at least one shipment item.");
        }
        Map<UUID, OrderItem> byId = new HashMap<>();
        orderItems.forEach(item -> byId.put(item.id(), item));
        Set<UUID> seen = new HashSet<>();
        List<ReturnItem> items = new ArrayList<>();
        for (RtoLine line : command.items()) {
            if (line == null || line.orderItemId() == null || line.quantity() <= 0 || !seen.add(line.orderItemId())) {
                throw CommerceOsException.conflict("RTO receipt lines must be unique and positive.");
            }
            OrderItem orderItem = byId.get(line.orderItemId());
            if (orderItem == null) {
                throw CommerceOsException.conflict("RTO shipment item does not belong to its order.");
            }
            validateRtoLineEligibility(command.tenantId(), orderItem, line.quantity());
            items.add(new ReturnItem(
                    UUID.randomUUID(),
                    command.tenantId(),
                    UUID.randomUUID(),
                    command.orderId(),
                    orderItem.id(),
                    command.shipmentId(),
                    line.quantity(),
                    line.quantity(),
                    line.quantity(),
                    0,
                    0,
                    0,
                    1L,
                    now,
                    now));
        }
        return items;
    }

    private void validateRtoLineEligibility(UUID tenantId, OrderItem orderItem, int quantity) {
        int rtoCommitted = returnRepository.committedRtoReturnQuantity(tenantId, orderItem.id());
        int ordinaryCommitted = returnRepository.committedOrdinaryReturnQuantity(tenantId, orderItem.id());
        int eligibleRto = Math.min(
                (orderItem.shippedQty() - orderItem.deliveredQty()) - rtoCommitted,
                orderItem.shippedQty() - ordinaryCommitted - rtoCommitted);
        if (quantity > eligibleRto) {
            throw CommerceOsException.conflict("RTO quantity exceeds shipped quantity available for return.");
        }
    }

    private static String rtoResolutionReference(RtoReceipt command) {
        return command.invoiceId() == null
                ? "rto:" + command.shipmentId()
                : "rto:" + command.shipmentId() + ":invoice:" + command.invoiceId();
    }

    private void persistFinalizedResolutionObligations(
            ReturnRequest request, List<OrderItem> orderItems, List<ReturnItem> returnItems, Instant now) {
        Map<UUID, OrderItem> orderItemsById = new HashMap<>();
        orderItems.forEach(item -> orderItemsById.put(item.id(), item));
        for (ReturnItem returnItem : returnItems) {
            if (returnItem.approvedQty() == 0 || returnItem.inspectedQty() != returnItem.approvedQty()) {
                continue;
            }
            OrderItem orderItem = requireOrderItem(orderItems, returnItem.orderItemId());
            String operationKey = "return-resolution:" + request.id() + ":" + returnItem.id();
            returnRepository.insertResolutionObligation(
                    request.tenantId(),
                    request.id(),
                    returnItem.id(),
                    request.orderId(),
                    orderItem.id(),
                    request.requestedResolution().name(),
                    operationKey,
                    resolutionSnapshot(request, returnItem, orderItemsById.get(returnItem.orderItemId())),
                    now);
        }
    }

    private String resolutionSnapshot(ReturnRequest request, ReturnItem returnItem, OrderItem orderItem) {
        return jsonMapper.writeValueAsString(Map.of(
                "returnRequestId", request.id().toString(),
                "returnItemId", returnItem.id().toString(),
                "orderId", request.orderId().toString(),
                "orderItemId", orderItem.id().toString(),
                "requestedResolution", request.requestedResolution().name(),
                "sourceResolutionReference", request.resolutionReference() == null ? "" : request.resolutionReference(),
                "inspectedQuantity", returnItem.inspectedQty(),
                "restockQuantity", returnItem.restockQty(),
                "quarantineQuantity", returnItem.quarantineQty(),
                "orderPolicySnapshot", request.policySnapshotJson()));
    }

    private void recordInspectionEvents(
            ReturnRequest request, InspectReturnRequest input, String merchantId, Instant now) {
        recordEvent(request, ActorType.MERCHANT_USER, merchantId, now, "RETURN_INSPECTED.v1");
        if (input.restockQuantity() > 0) {
            recordEvent(request, ActorType.MERCHANT_USER, merchantId, now, "RETURN_RESTOCKED.v1");
        }
        if (input.quarantineQuantity() > 0) {
            recordEvent(request, ActorType.MERCHANT_USER, merchantId, now, "RETURN_QUARANTINED.v1");
        }
        if (request.status() == ReturnRequestStatus.RESOLUTION_PENDING) {
            recordEvent(request, ActorType.MERCHANT_USER, merchantId, now, "RETURN_RESOLUTION_PENDING.v1");
        }
    }

    private void recordEvent(
            ReturnRequest request, ActorType actorType, String actorId, Instant now, String eventType) {
        Map<String, Object> metadata = Map.of(
                "orderId", request.orderId().toString(),
                "returnRequestId", request.id().toString(),
                "status", request.status().name());
        auditRecorder.recordTenant(new TenantAuditEntry(
                request.tenantId(),
                actorId,
                actorType,
                null,
                eventType.replace(".v1", ""),
                "return:" + request.id(),
                AuditResult.SUCCESS,
                metadata,
                now,
                request.id().toString()));
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                request.tenantId(),
                UUID.randomUUID(),
                "RETURN_REQUEST",
                request.id().toString(),
                request.version(),
                eventType,
                1,
                metadata,
                now,
                null));
    }

    private List<ReturnItem> validateAndBuildItems(
            UUID tenantId, Order order, List<OrderItem> orderItems, CreateReturnRequest input, Instant now) {
        if (input == null || input.items() == null || input.items().isEmpty()) {
            throw CommerceOsException.validationFailed("At least one return item is required.", List.of());
        }
        Map<UUID, OrderItem> byId = new HashMap<>();
        orderItems.forEach(item -> byId.put(item.id(), item));
        Set<UUID> seen = new HashSet<>();
        List<ReturnItem> items = new ArrayList<>();
        for (ReturnLineRequest line : input.items()) {
            if (line == null || line.orderItemId() == null || line.quantity() <= 0 || !seen.add(line.orderItemId())) {
                throw CommerceOsException.conflict("Return item lines must be unique and positive.");
            }
            OrderItem orderItem = byId.get(line.orderItemId());
            if (orderItem == null) {
                throw CommerceOsException.notFound("Return item does not belong to this order.");
            }
            validateLineEligibility(tenantId, input.reason(), orderItem, line.quantity());
            items.add(new ReturnItem(
                    UUID.randomUUID(),
                    tenantId,
                    UUID.randomUUID(),
                    order.id(),
                    orderItem.id(),
                    null,
                    line.quantity(),
                    0,
                    0,
                    0,
                    0,
                    0,
                    1L,
                    now,
                    now));
        }
        return items;
    }

    private void validateCurrentEligibility(UUID tenantId, ReturnRequest request, List<OrderItem> orderItems) {
        Map<UUID, OrderItem> byId = new HashMap<>();
        orderItems.forEach(item -> byId.put(item.id(), item));
        for (ReturnItem line : returnRepository.lockItemsForUpdate(tenantId, request.id())) {
            OrderItem orderItem = byId.get(line.orderItemId());
            if (orderItem == null) {
                throw CommerceOsException.conflict("Return request references an invalid order item.");
            }
            validateLineEligibility(tenantId, request.reason(), orderItem, line.requestedQty(), line.requestedQty());
        }
    }

    private void validateLineEligibility(
            UUID tenantId, ReturnReason reason, OrderItem orderItem, int requestedQuantity) {
        validateLineEligibility(tenantId, reason, orderItem, requestedQuantity, 0);
    }

    private void validateLineEligibility(
            UUID tenantId,
            ReturnReason reason,
            OrderItem orderItem,
            int requestedQuantity,
            int currentRequestQuantity) {
        if (orderItem.hasAddons() && !reason.permitsCustomizedItem()) {
            throw CommerceOsException.conflict("Customized items require a defect, damage, or incorrect-item claim.");
        }
        int ordinaryCommitted =
                returnRepository.committedOrdinaryReturnQuantity(tenantId, orderItem.id()) - currentRequestQuantity;
        int rtoCommitted = returnRepository.committedRtoReturnQuantity(tenantId, orderItem.id());
        int eligible = Math.min(
                orderItem.deliveredQty() - ordinaryCommitted,
                orderItem.shippedQty() - ordinaryCommitted - rtoCommitted);
        if (requestedQuantity > eligible) {
            throw CommerceOsException.conflict("Return quantity exceeds delivered quantity available for return.");
        }
    }

    private void validateDeliveryWindow(UUID tenantId, Order order, Instant now) {
        Instant deliveredAt = fulfilmentPort
                .latestDeliveredAt(tenantId, order.id())
                .orElseThrow(
                        () -> CommerceOsException.conflict("Only physically delivered orders are return eligible."));
        if (deliveredAt
                .plus(returnWindowDays(order.policySnapshotJson()), ChronoUnit.DAYS)
                .isBefore(now)) {
            throw CommerceOsException.conflict("The return window has expired.");
        }
    }

    private ReturnRequest lockRequest(UUID tenantId, UUID requestId) {
        return returnRepository
                .lockByIdForUpdate(tenantId, requestId)
                .orElseThrow(() -> CommerceOsException.notFound("Return request was not found."));
    }

    private ReturnRequest requireRequest(UUID tenantId, UUID requestId) {
        return returnRepository
                .findById(tenantId, requestId)
                .orElseThrow(() -> CommerceOsException.notFound("Return request was not found."));
    }

    private ReturnRequest reload(UUID tenantId, UUID requestId) {
        return requireRequest(tenantId, requestId);
    }

    private Order lockOrder(UUID tenantId, UUID orderId) {
        return orderRepository
                .lockByIdForUpdate(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
    }

    private static ReturnItem requireItem(List<ReturnItem> items, UUID itemId) {
        return items.stream()
                .filter(item -> item.id().equals(itemId))
                .findFirst()
                .orElseThrow(() -> CommerceOsException.notFound("Return item was not found."));
    }

    private static OrderItem requireOrderItem(List<OrderItem> items, UUID itemId) {
        return items.stream()
                .filter(item -> item.id().equals(itemId))
                .findFirst()
                .orElseThrow(() -> CommerceOsException.notFound("Order item was not found."));
    }

    private static void requireStatus(ReturnRequest request, ReturnRequestStatus expected) {
        if (request.status() != expected) {
            throw CommerceOsException.conflict("Return request is not in " + expected.name() + " status.");
        }
    }

    private static void requireOneOf(ReturnRequest request, ReturnRequestStatus... expected) {
        for (ReturnRequestStatus status : expected) {
            if (request.status() == status) {
                return;
            }
        }
        throw CommerceOsException.conflict("Return request is not ready for this operation.");
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw CommerceOsException.conflict(name + " is required.");
        }
        return value.trim();
    }

    private static String shopperActorId(AuthenticatedActor actor, UUID orderId) {
        return actor == null ? "guest:" + orderId : actor.userId().toString();
    }

    private int returnWindowDays(String policySnapshotJson) {
        try {
            JsonNode policy = jsonMapper.readTree(policySnapshotJson);
            int configured = policy.path("returnWindowDays").asInt(DEFAULT_RETURN_WINDOW_DAYS);
            return configured >= 1 && configured <= 30 ? configured : DEFAULT_RETURN_WINDOW_DAYS;
        } catch (RuntimeException ex) {
            return DEFAULT_RETURN_WINDOW_DAYS;
        }
    }

    private static ReturnItem withRequestId(ReturnItem item, UUID requestId) {
        return new ReturnItem(
                item.id(),
                item.tenantId(),
                requestId,
                item.orderId(),
                item.orderItemId(),
                item.shipmentId(),
                item.requestedQty(),
                item.approvedQty(),
                item.receivedQty(),
                item.inspectedQty(),
                item.restockQty(),
                item.quarantineQty(),
                item.version(),
                item.createdAt(),
                item.updatedAt());
    }

    private static ReturnResponse view(ReturnRequest request, List<ReturnItem> items, boolean replay) {
        List<ReturnLineView> lines = items.stream()
                .map(item -> new ReturnLineView(
                        item.id(),
                        item.orderItemId(),
                        item.requestedQty(),
                        item.approvedQty(),
                        item.receivedQty(),
                        item.inspectedQty(),
                        item.restockQty(),
                        item.quarantineQty()))
                .toList();
        return new ReturnResponse(
                request.id(),
                request.orderId(),
                request.reason(),
                request.requestedResolution(),
                request.status(),
                lines,
                request.resolutionReference(),
                replay,
                request.createdAt(),
                request.updatedAt(),
                List.of());
    }

    private ReturnResponse withEvidence(UUID tenantId, ReturnResponse response) {
        List<ReturnEvidenceView> evidence = returnRepository.listEvidenceSummaries(tenantId, response.id()).stream()
                .map(e -> new ReturnEvidenceView(
                        e.id(),
                        e.contentType(),
                        e.sizeBytes(),
                        e.status(),
                        "APPROVED".equals(e.status()),
                        e.createdAt()))
                .toList();
        return new ReturnResponse(
                response.id(),
                response.orderId(),
                response.reason(),
                response.requestedResolution(),
                response.status(),
                response.items(),
                response.resolutionReference(),
                response.idempotentReplay(),
                response.createdAt(),
                response.updatedAt(),
                evidence);
    }
}
