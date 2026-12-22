package com.commerceos.orders.application;

import static com.commerceos.orders.application.OrderCancellationDtos.CancellationLineRequest;
import static com.commerceos.orders.application.OrderCancellationDtos.CancellationLineView;
import static com.commerceos.orders.application.OrderCancellationDtos.CancellationResponse;
import static com.commerceos.orders.application.OrderCancellationDtos.CreateCancellationRequest;

import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.AllocatedCancellationLine;
import com.commerceos.inventory.application.InventoryReservationPort.AllocatedCancellationReleaseCommand;
import com.commerceos.orders.domain.CancellationRequest;
import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.domain.OrderStatusHistoryEntry;
import com.commerceos.orders.internal.persistence.CancellationRequestJdbcRepository;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Single authoritative cancellation path. It locks orders then line items and only releases
 * inventory after current eligibility is established; payment and coupon calls are transactional
 * local ledger operations, never provider I/O.
 */
@Service
public class OrderCancellationService {

    private static final Duration IDEMPOTENCY_TTL = Duration.ofHours(24);
    private static final String OP_SHOPPER_CREATE = "ORDER_CANCELLATION_CREATE";
    private static final String OP_MERCHANT_REVIEW = "ORDER_CANCELLATION_REVIEW";

    private final TenantTransactionExecutor tenantTxExecutor;
    private final OrderPaymentAccessPort paymentAccessPort;
    private final OrderIdempotencyPort idempotencyPort;
    private final OrderJdbcRepository orderRepository;
    private final CancellationRequestJdbcRepository cancellationRepository;
    private final InventoryReservationPort inventoryPort;
    private final OrderCancellationCouponPort couponPort;
    private final OrderCancellationFinancialRecoveryPort financialRecoveryPort;
    private final OrderCancellationFulfilmentPort fulfilmentPort;
    private final OrderExchangeService orderExchangeService;
    private final MerchantAuthorizationGuard authorizationGuard;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public OrderCancellationService(
            TenantTransactionExecutor tenantTxExecutor,
            OrderPaymentAccessPort paymentAccessPort,
            OrderIdempotencyPort idempotencyPort,
            OrderJdbcRepository orderRepository,
            CancellationRequestJdbcRepository cancellationRepository,
            InventoryReservationPort inventoryPort,
            OrderCancellationCouponPort couponPort,
            OrderCancellationFinancialRecoveryPort financialRecoveryPort,
            OrderCancellationFulfilmentPort fulfilmentPort,
            OrderExchangeService orderExchangeService,
            MerchantAuthorizationGuard authorizationGuard,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            JsonMapper jsonMapper,
            Clock clock) {
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.paymentAccessPort = Objects.requireNonNull(paymentAccessPort, "paymentAccessPort must not be null");
        this.idempotencyPort = Objects.requireNonNull(idempotencyPort, "idempotencyPort must not be null");
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.cancellationRepository =
                Objects.requireNonNull(cancellationRepository, "cancellationRepository must not be null");
        this.inventoryPort = Objects.requireNonNull(inventoryPort, "inventoryPort must not be null");
        this.couponPort = Objects.requireNonNull(couponPort, "couponPort must not be null");
        this.financialRecoveryPort =
                Objects.requireNonNull(financialRecoveryPort, "financialRecoveryPort must not be null");
        this.fulfilmentPort = Objects.requireNonNull(fulfilmentPort, "fulfilmentPort must not be null");
        this.orderExchangeService =
                Objects.requireNonNull(orderExchangeService, "orderExchangeService must not be null");
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public CancellationResponse requestShopperCancellation(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            List<String> guestTokens,
            String idempotencyKey,
            CreateCancellationRequest request) {
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            var access = paymentAccessPort.authorizeAndInspectForPayment(
                    actor, tenantId, orderId, guestTokens, Duration.ZERO, false);
            return createOrReplay(
                    tenantId,
                    orderId,
                    ActorType.SHOPPER,
                    access.actorScope(),
                    access.actorScope(),
                    idempotencyKey,
                    request);
        });
    }

    public CancellationResponse merchantCancel(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            String idempotencyKey,
            CreateCancellationRequest request) {
        var workspace = authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_CANCEL_APPROVE);
        String actorId = workspace.merchantUserId().toString();
        return createOrReplay(
                tenantId, orderId, ActorType.MERCHANT_USER, "merchant:" + actorId, actorId, idempotencyKey, request);
    }

    public CancellationResponse approve(
            AuthenticatedActor actor, UUID tenantId, UUID requestId, String idempotencyKey, String reviewReason) {
        var workspace = authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_CANCEL_APPROVE);
        return review(
                tenantId,
                requestId,
                "merchant:" + workspace.merchantUserId(),
                workspace.merchantUserId().toString(),
                idempotencyKey,
                reviewReason,
                true);
    }

    public CancellationResponse reject(
            AuthenticatedActor actor, UUID tenantId, UUID requestId, String idempotencyKey, String reviewReason) {
        var workspace = authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_CANCEL_APPROVE);
        return review(
                tenantId,
                requestId,
                "merchant:" + workspace.merchantUserId(),
                workspace.merchantUserId().toString(),
                idempotencyKey,
                reviewReason,
                false);
    }

    public List<CancellationResponse> listForOrder(AuthenticatedActor actor, UUID tenantId, UUID orderId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.ORDER_VIEW);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId,
                () -> cancellationRepository.findByOrderId(tenantId, orderId).stream()
                        .map(r -> toResponse(
                                r, orderRepository.findById(tenantId, orderId).orElseThrow(), false))
                        .toList());
    }

    public List<CancellationResponse> listForShopperOrder(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, List<String> guestTokens) {
        paymentAccessPort.authorizeOrderRead(actor, tenantId, orderId, guestTokens);
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Order order = orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            return cancellationRepository.findByOrderId(tenantId, orderId).stream()
                    .map(r -> toResponse(r, order, false))
                    .toList();
        });
    }

    private CancellationResponse createOrReplay(
            UUID tenantId,
            UUID orderId,
            ActorType requesterType,
            String actorScope,
            String actorId,
            String rawKey,
            CreateCancellationRequest request) {
        validateCreate(request);
        String keyHash = sha256(requiredKey(rawKey));
        String requestHash = sha256(canonicalCreateHash(orderId, request));
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            idempotencyPort.acquireOperationLock(tenantId, actorScope, OP_SHOPPER_CREATE, keyHash);
            Instant now = orderRepository.dbClockNow(tenantId);
            var idem = idempotencyPort.beginOrReplay(
                    tenantId, actorScope, OP_SHOPPER_CREATE, keyHash, requestHash, now, IDEMPOTENCY_TTL);
            if (idem.replayed()) {
                CancellationRequest replay = cancellationRepository
                        .findById(tenantId, idem.existingResourceId())
                        .orElseThrow();
                Order replayOrder = orderRepository.findById(tenantId, orderId).orElseThrow();
                return toResponse(replay, replayOrder, true);
            }
            Order order = orderRepository
                    .lockByIdForUpdate(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            List<OrderItem> items = orderRepository.lockItemsByOrderIdForUpdate(tenantId, orderId);
            List<Line> lines = resolveLines(order, items, request.items());
            CancellationRequestStatus initial = initialStatus(order);
            fulfilmentPort.assertCancellationSafe(tenantId, orderId);
            String snapshot = writeSnapshot(lines);
            CancellationRequest cancellation = new CancellationRequest(
                    UUID.randomUUID(),
                    tenantId,
                    orderId,
                    requesterType,
                    actorId,
                    request.reason().trim(),
                    snapshot,
                    initial,
                    null,
                    null,
                    null,
                    null,
                    rawKey.trim(),
                    null,
                    1L,
                    now,
                    now);
            cancellationRepository.insert(cancellation);
            CancellationRequest finalRequest = cancellation;
            Order finalOrder = order;
            if (initial != CancellationRequestStatus.PENDING_REVIEW) {
                AppliedCancellation applied =
                        applyCancellation(order, items, lines, cancellation, requesterType, actorId, now);
                finalRequest = applied.request();
                finalOrder = applied.order();
            }
            idempotencyPort.markCompleted(tenantId, idem.recordId(), finalRequest.id(), now);
            recordEvent(
                    finalRequest,
                    finalOrder,
                    requesterType,
                    actorId,
                    now,
                    initial == CancellationRequestStatus.PENDING_REVIEW
                            ? "orders.cancellation_requested.v1"
                            : "orders.cancellation_applied.v1");
            return toResponse(finalRequest, finalOrder, false);
        });
    }

    private CancellationResponse review(
            UUID tenantId,
            UUID requestId,
            String actorScope,
            String actorId,
            String rawKey,
            String reviewReason,
            boolean approve) {
        String reason = normalizeReason(reviewReason, "/reason");
        String keyHash = sha256(requiredKey(rawKey));
        String requestHash = sha256(requestId + ":" + approve + ":" + reason);
        return tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            authorizationGuard.requireAuthorizedActiveOrRestrictedInTransaction(
                    tenantId, UUID.fromString(actorId), WorkspacePermission.ORDER_CANCEL_APPROVE);
            idempotencyPort.acquireOperationLock(tenantId, actorScope, OP_MERCHANT_REVIEW, keyHash);
            Instant now = orderRepository.dbClockNow(tenantId);
            var idem = idempotencyPort.beginOrReplay(
                    tenantId, actorScope, OP_MERCHANT_REVIEW, keyHash, requestHash, now, IDEMPOTENCY_TTL);
            if (idem.replayed()) {
                CancellationRequest replay = cancellationRepository
                        .findById(tenantId, idem.existingResourceId())
                        .orElseThrow();
                return toResponse(
                        replay,
                        orderRepository.findById(tenantId, replay.orderId()).orElseThrow(),
                        true);
            }
            CancellationRequest pending = cancellationRepository
                    .lockByIdForUpdate(tenantId, requestId)
                    .orElseThrow(() -> CommerceOsException.notFound("Cancellation request was not found."));
            if (pending.status() != CancellationRequestStatus.PENDING_REVIEW) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Cancellation request has already been resolved.");
            }
            Order order = orderRepository
                    .lockByIdForUpdate(tenantId, pending.orderId())
                    .orElseThrow();
            List<OrderItem> items = orderRepository.lockItemsByOrderIdForUpdate(tenantId, order.id());
            CancellationRequest finalRequest;
            Order finalOrder = order;
            if (!approve) {
                if (cancellationRepository.resolve(
                                tenantId,
                                pending.id(),
                                pending.version(),
                                pending.status(),
                                CancellationRequestStatus.REJECTED,
                                actorId,
                                now,
                                reason,
                                now,
                                null,
                                now)
                        != 1) {
                    throw CommerceOsException.conflict("Concurrent cancellation review prevented rejection.");
                }
                finalRequest =
                        cancellationRepository.findById(tenantId, pending.id()).orElseThrow();
            } else {
                if (order.status() != OrderStatus.CONFIRMED && order.status() != OrderStatus.PROCESSING) {
                    throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Order is no longer cancellable.");
                }
                List<Line> lines = readSnapshot(pending.itemsSnapshotJson());
                validateLinesRemainEligible(order, items, lines);
                fulfilmentPort.assertCancellationSafe(tenantId, order.id());
                if (cancellationRepository.resolve(
                                tenantId,
                                pending.id(),
                                pending.version(),
                                pending.status(),
                                CancellationRequestStatus.APPROVED,
                                actorId,
                                now,
                                reason,
                                null,
                                null,
                                now)
                        != 1) {
                    throw CommerceOsException.conflict("Concurrent cancellation review prevented approval.");
                }
                CancellationRequest approved =
                        cancellationRepository.findById(tenantId, pending.id()).orElseThrow();
                AppliedCancellation applied =
                        applyCancellation(order, items, lines, approved, ActorType.MERCHANT_USER, actorId, now);
                finalRequest = applied.request();
                finalOrder = applied.order();
            }
            idempotencyPort.markCompleted(tenantId, idem.recordId(), finalRequest.id(), now);
            recordEvent(
                    finalRequest,
                    finalOrder,
                    ActorType.MERCHANT_USER,
                    actorId,
                    now,
                    approve ? "orders.cancellation_applied.v1" : "orders.cancellation_rejected.v1");
            return toResponse(finalRequest, finalOrder, false);
        });
    }

    private AppliedCancellation applyCancellation(
            Order order,
            List<OrderItem> items,
            List<Line> lines,
            CancellationRequest request,
            ActorType actorType,
            String actorId,
            Instant now) {
        validateLinesRemainEligible(order, items, lines);
        releaseCommitments(order, items, lines, request, actorType, actorId);
        incrementCancelledQuantities(order, lines);
        UUID recoveryId = commitFinancialRecovery(order, items, lines, request, actorType, actorId, now);
        Order refreshed = transitionOrderIfFullyCancelled(order, request, actorType, actorId, now);
        CancellationRequestStatus next =
                recoveryId == null ? CancellationRequestStatus.APPLIED : CancellationRequestStatus.RECOVERY_REQUIRED;
        finalizeCancellationRequest(order, request, next, recoveryId, now);
        return new AppliedCancellation(
                cancellationRepository.findById(order.tenantId(), request.id()).orElseThrow(), refreshed);
    }

    private void releaseCommitments(
            Order order,
            List<OrderItem> items,
            List<Line> lines,
            CancellationRequest request,
            ActorType actorType,
            String actorId) {
        if (order.status() == OrderStatus.PENDING_PAYMENT) {
            if (order.stockReservationGroupId() != null) {
                inventoryPort.release(new InventoryReservationPort.ReleaseReservationCommand(
                        order.tenantId(),
                        order.stockReservationGroupId(),
                        null,
                        actorType,
                        actorId,
                        "Order cancellation " + request.id()));
            }
            if (order.couponRedemptionId() != null) {
                couponPort.releaseUnusedCouponReservation(
                        order.tenantId(),
                        order.couponRedemptionId(),
                        actorType,
                        actorId,
                        "Order cancellation " + request.id());
            }
        } else {
            if (order.stockReservationGroupId() == null) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Confirmed order has no allocated inventory commitment.");
            }
            List<AllocatedCancellationLine> releaseLines = lines.stream()
                    .map(line -> {
                        OrderItem item = items.stream()
                                .filter(i -> i.id().equals(line.orderItemId()))
                                .findFirst()
                                .orElseThrow();
                        return new AllocatedCancellationLine(item.id(), line.quantity(), item.orderedQty());
                    })
                    .toList();
            inventoryPort.releaseAllocatedForCancellation(new AllocatedCancellationReleaseCommand(
                    order.tenantId(),
                    order.id(),
                    order.stockReservationGroupId(),
                    request.id(),
                    actorType,
                    actorId,
                    "Order cancellation " + request.id(),
                    releaseLines));
        }
    }

    private void incrementCancelledQuantities(Order order, List<Line> lines) {
        for (Line line : lines) {
            if (orderRepository.incrementItemCancelledQty(
                            order.tenantId(), order.id(), line.orderItemId(), line.quantity())
                    != 1) {
                throw CommerceOsException.conflict("Cancellation quantity is no longer available.");
            }
        }
    }

    private UUID commitFinancialRecovery(
            Order order,
            List<OrderItem> items,
            List<Line> lines,
            CancellationRequest request,
            ActorType actorType,
            String actorId,
            Instant now) {
        if (order.exchangeId() != null) {
            return null;
        }
        long recoveryAmount = cancellationAmount(order, items, lines);
        if (recoveryAmount <= 0L) {
            return null;
        }
        List<OrderCancellationFinancialRecoveryPort.RecoveredLine> recoveredLines = lines.stream()
                .map(l -> {
                    OrderItem item = items.stream()
                            .filter(i -> i.id().equals(l.orderItemId()))
                            .findFirst()
                            .orElseThrow();
                    long itemAmount =
                            Math.multiplyExact(item.lineTotalPaise(), (long) l.quantity()) / item.orderedQty();
                    return new OrderCancellationFinancialRecoveryPort.RecoveredLine(
                            l.orderItemId(), l.quantity(), itemAmount);
                })
                .toList();
        return financialRecoveryPort
                .commitCapturedCancellationRecovery(
                        new OrderCancellationFinancialRecoveryPort.CancellationRecoveryCommand(
                                order.tenantId(),
                                order.id(),
                                request.id(),
                                recoveryAmount,
                                order.currency(),
                                actorType,
                                actorId,
                                now,
                                recoveredLines))
                .map(OrderCancellationFinancialRecoveryPort.RecoveryCommitment::refundId)
                .orElse(null);
    }

    private Order transitionOrderIfFullyCancelled(
            Order order, CancellationRequest request, ActorType actorType, String actorId, Instant now) {
        Order refreshed = orderRepository.findById(order.tenantId(), order.id()).orElseThrow();
        boolean allCancelled = orderRepository.findItemsByOrderId(order.tenantId(), order.id()).stream()
                .allMatch(i -> i.cancelledQty() == i.orderedQty() && i.shippedQty() == 0);
        if (allCancelled
                && (order.status() == OrderStatus.PENDING_PAYMENT
                        || order.status() == OrderStatus.CONFIRMED
                        || order.status() == OrderStatus.PROCESSING)) {
            if (orderRepository.transitionToCancelled(
                            order.tenantId(), order.id(), order.status(), order.version(), now)
                    != 1) {
                throw CommerceOsException.conflict("Concurrent order modification prevented cancellation.");
            }
            orderRepository.insertStatusHistory(new OrderStatusHistoryEntry(
                    UUID.randomUUID(),
                    order.tenantId(),
                    order.id(),
                    order.status(),
                    OrderStatus.CANCELLED,
                    actorId,
                    actorType,
                    "Cancellation request " + request.id(),
                    now,
                    request.id().toString()));
            refreshed = orderRepository.findById(order.tenantId(), order.id()).orElseThrow();
            if (order.exchangeId() != null) {
                orderExchangeService.rollbackUndispatchedReplacementExchangeInTx(
                        order.tenantId(), order.exchangeId(), actorType, actorId, now);
            }
        }
        return refreshed;
    }

    private void finalizeCancellationRequest(
            Order order, CancellationRequest request, CancellationRequestStatus next, UUID recoveryId, Instant now) {
        if (cancellationRepository.resolve(
                        order.tenantId(),
                        request.id(),
                        request.version(),
                        request.status(),
                        next,
                        null,
                        null,
                        null,
                        now,
                        recoveryId,
                        now)
                != 1) {
            throw CommerceOsException.conflict("Concurrent cancellation completion prevented finalization.");
        }
    }

    private static CancellationRequestStatus initialStatus(Order order) {
        if (order.status() == OrderStatus.PENDING_PAYMENT || order.status() == OrderStatus.CONFIRMED) {
            return CancellationRequestStatus.AUTO_APPROVED;
        }
        if (order.status() == OrderStatus.PROCESSING) {
            return CancellationRequestStatus.PENDING_REVIEW;
        }
        throw CommerceOsException.of(ApiErrorCode.INVALID_TRANSITION, "Order is not eligible for cancellation.");
    }

    private static List<Line> resolveLines(
            Order order, List<OrderItem> items, List<CancellationLineRequest> requested) {
        Map<UUID, OrderItem> byId = new LinkedHashMap<>();
        for (OrderItem item : items) {
            byId.put(item.id(), item);
        }
        List<Line> lines = requested == null || requested.isEmpty()
                ? allEligibleLines(order, items)
                : requestedLines(requested, byId);
        rejectEmptyLines(lines);
        validateLinesRemainEligible(order, items, lines);
        rejectPartialUnpaidCancellation(order, items, lines);
        return List.copyOf(lines);
    }

    private static void rejectPartialUnpaidCancellation(Order order, List<OrderItem> items, List<Line> lines) {
        if (order.status() != OrderStatus.PENDING_PAYMENT) {
            return;
        }
        boolean cancelsEntireOrder = lines.size() == items.size()
                && lines.stream()
                        .allMatch(line -> items.stream()
                                .anyMatch(item -> item.id().equals(line.orderItemId())
                                        && line.quantity() == item.orderedQty() - item.cancelledQty()));
        if (!cancelsEntireOrder) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "Partial cancellation is not available while the unpaid order holds a single stock and coupon reservation.");
        }
    }

    private static List<Line> allEligibleLines(Order order, List<OrderItem> items) {
        List<Line> lines = new ArrayList<>();
        for (OrderItem item : items) {
            int available = availableQuantity(order, item);
            if (available > 0) {
                lines.add(new Line(item.id(), available));
            }
        }
        return lines;
    }

    private static List<Line> requestedLines(List<CancellationLineRequest> requested, Map<UUID, OrderItem> byId) {
        List<Line> lines = new ArrayList<>();
        for (CancellationLineRequest requestedLine : requested) {
            if (requestedLine == null
                    || requestedLine.orderItemId() == null
                    || requestedLine.quantity() <= 0
                    || !byId.containsKey(requestedLine.orderItemId())) {
                throw CommerceOsException.validationFailed(
                        "Invalid cancellation order item.",
                        List.of(new FieldViolation(
                                "/items",
                                "Each item must belong to the order and request a positive quantity.",
                                "INVALID_ORDER_ITEM")));
            }
            if (lines.stream().anyMatch(line -> line.orderItemId().equals(requestedLine.orderItemId()))) {
                throw CommerceOsException.validationFailed(
                        "Duplicate cancellation order item.",
                        List.of(new FieldViolation("/items", "Order item may only be cancelled once.", "DUPLICATE")));
            }
            lines.add(new Line(requestedLine.orderItemId(), requestedLine.quantity()));
        }
        return lines;
    }

    private static void rejectEmptyLines(List<Line> lines) {
        if (lines.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "No unshipped order quantity is eligible for cancellation.");
        }
    }

    private static void validateLinesRemainEligible(Order order, List<OrderItem> items, List<Line> lines) {
        Map<UUID, OrderItem> byId = new LinkedHashMap<>();
        for (OrderItem item : items) {
            byId.put(item.id(), item);
        }
        for (Line line : lines) {
            OrderItem item = byId.get(line.orderItemId());
            int available = item == null ? -1 : availableQuantity(order, item);
            if (line.quantity() <= 0 || line.quantity() > available) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Requested cancellation quantity is no longer eligible.");
            }
        }
    }

    private static int availableQuantity(Order order, OrderItem item) {
        return order.status() == OrderStatus.PENDING_PAYMENT
                ? item.orderedQty() - item.cancelledQty()
                : item.allocatedQty() - item.shippedQty();
    }

    private long cancellationAmount(Order order, List<OrderItem> items, List<Line> lines) {
        boolean all = lines.size() == items.size()
                && lines.stream()
                        .allMatch(line -> items.stream()
                                .anyMatch(item ->
                                        item.id().equals(line.orderItemId()) && line.quantity() == item.orderedQty()));
        if (all) {
            return order.grandTotalPaise();
        }
        long total = 0L;
        for (Line line : lines) {
            OrderItem item = items.stream()
                    .filter(i -> i.id().equals(line.orderItemId()))
                    .findFirst()
                    .orElseThrow();
            long scaled = Math.multiplyExact(item.lineTotalPaise(), (long) line.quantity());
            if (scaled % item.orderedQty() != 0L) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION,
                        "Partial cancellation cannot be safely allocated to the immutable financial snapshot.");
            }
            total = Math.addExact(total, scaled / item.orderedQty());
        }
        return total;
    }

    private void recordEvent(
            CancellationRequest request,
            Order order,
            ActorType actorType,
            String actorId,
            Instant now,
            String eventType) {
        auditRecorder.recordTenant(new TenantAuditEntry(
                order.tenantId(),
                actorId,
                actorType,
                null,
                eventType.replace(".v1", ""),
                "cancellation:" + request.id(),
                AuditResult.SUCCESS,
                Map.of(
                        "orderId",
                        order.id().toString(),
                        "status",
                        request.status().name()),
                now,
                request.id().toString()));
        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                order.tenantId(),
                UUID.randomUUID(),
                "CANCELLATION_REQUEST",
                request.id().toString(),
                request.version(),
                eventType,
                1,
                Map.of(
                        "cancellationRequestId",
                        request.id().toString(),
                        "orderId",
                        order.id().toString(),
                        "status",
                        request.status().name()),
                now,
                null));
    }

    private String writeSnapshot(List<Line> lines) {
        return jsonMapper.writeValueAsString(lines);
    }

    private List<Line> readSnapshot(String json) {
        return jsonMapper.readValue(json, jsonMapper.getTypeFactory().constructCollectionType(List.class, Line.class));
    }

    private CancellationResponse toResponse(CancellationRequest request, Order order, boolean replay) {
        List<Line> lines = readSnapshot(request.itemsSnapshotJson());
        return new CancellationResponse(
                request.id(),
                request.orderId(),
                request.status(),
                order.status(),
                lines.stream()
                        .map(l -> new CancellationLineView(l.orderItemId(), l.quantity()))
                        .toList(),
                request.status() == CancellationRequestStatus.RECOVERY_REQUIRED,
                request.financialRecoveryReference(),
                replay,
                request.createdAt(),
                request.resolvedAt());
    }

    private static void validateCreate(CreateCancellationRequest request) {
        if (request == null) {
            throw CommerceOsException.validationFailed("Cancellation request is required.", List.of());
        }
        normalizeReason(request.reason(), "/reason");
    }

    private static String normalizeReason(String raw, String pointer) {
        if (raw == null || raw.isBlank() || raw.trim().length() > 300) {
            throw CommerceOsException.validationFailed(
                    "Invalid cancellation reason.",
                    List.of(new FieldViolation(pointer, "Reason must be 1..300 characters.", "INVALID")));
        }
        return raw.trim();
    }

    private static String requiredKey(String raw) {
        if (raw == null || raw.isBlank() || raw.trim().length() > 128) {
            throw CommerceOsException.validationFailed(
                    "Idempotency-Key is required.",
                    List.of(new FieldViolation(
                            "/headers/Idempotency-Key", "Idempotency-Key must be 1..128 characters.", "REQUIRED")));
        }
        return raw.trim();
    }

    private static String canonicalCreateHash(UUID orderId, CreateCancellationRequest request) {
        return orderId + ":" + normalizeReason(request.reason(), "/reason") + ":"
                + (request.items() == null
                        ? List.of()
                        : request.items().stream()
                                .sorted(Comparator.comparing(CancellationLineRequest::orderItemId))
                                .map(i -> i.orderItemId() + ":" + i.quantity())
                                .toList());
    }

    private static String sha256(String raw) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record Line(UUID orderItemId, int quantity) {}

    private record AppliedCancellation(CancellationRequest request, Order order) {}
}
