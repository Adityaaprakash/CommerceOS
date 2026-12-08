package com.commerceos.orders.application;

import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.LateCaptureAllocateCommand;
import com.commerceos.inventory.application.InventoryReservationPort.LateCaptureAllocationOutcome;
import com.commerceos.orders.application.OrderCouponSettlementPort.CouponSettlementOutcome;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.domain.OrderStatusHistoryEntry;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.outbox.OutboxPublisher;
import com.commerceos.shared.outbox.TenantOutboxEvent;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Authoritative PostgreSQL commercial order confirmation and ADR-011 late-capture recovery
 * orchestrator enforcing deterministic locking ({@code orders -> order_items -> inventory -> coupons}).
 */
@Service
public class OrderConfirmationService implements OrderConfirmationPort {

    private static final String EVENT_ORDER_CREATED = "orders.created.v1";
    private static final String EVENT_ORDER_CONFIRMED = "orders.confirmed.v1";

    private final OrderJdbcRepository orderRepository;
    private final InventoryReservationPort inventoryReservationPort;
    private final OrderCouponSettlementPort couponSettlementPort;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final AuditRecorder auditRecorder;
    private final OutboxPublisher outboxPublisher;
    private final Clock clock;

    public OrderConfirmationService(
            OrderJdbcRepository orderRepository,
            InventoryReservationPort inventoryReservationPort,
            OrderCouponSettlementPort couponSettlementPort,
            TenantTransactionExecutor tenantTxExecutor,
            AuditRecorder auditRecorder,
            OutboxPublisher outboxPublisher,
            Clock clock) {
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.inventoryReservationPort =
                Objects.requireNonNull(inventoryReservationPort, "inventoryReservationPort must not be null");
        this.couponSettlementPort =
                Objects.requireNonNull(couponSettlementPort, "couponSettlementPort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public OrderCaptureConfirmationOutcome confirmActiveOrRecoverLateCapture(OrderCaptureConfirmationCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");
        ActorType actorType = normalizeAuditActor(command.actorType());
        String cleanActorId = normalizeActorId(command.actorId());

        return tenantTxExecutor.executeInTenantTransaction(
                tenantId, () -> confirmInTx(command, tenantId, orderId, actorType, cleanActorId));
    }

    @Override
    public Order confirmCodOrder(CodOrderConfirmationCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        UUID orderId = Objects.requireNonNull(command.orderId(), "orderId must not be null");
        UUID stockGroupId =
                Objects.requireNonNull(command.stockReservationGroupId(), "stockReservationGroupId must not be null");
        Instant reservationExpiresAt =
                Objects.requireNonNull(command.reservationExpiresAt(), "reservationExpiresAt must not be null");
        ActorType actorType = normalizeAuditActor(command.actorType());
        String cleanActorId = normalizeActorId(command.actorId());

        return tenantTxExecutor.executeInTenantTransaction(
                tenantId,
                () -> confirmCodInTx(
                        command, tenantId, orderId, stockGroupId, reservationExpiresAt, actorType, cleanActorId));
    }

    private Order confirmCodInTx(
            CodOrderConfirmationCommand command,
            UUID tenantId,
            UUID orderId,
            UUID stockGroupId,
            Instant reservationExpiresAt,
            ActorType actorType,
            String actorId) {
        Order order = orderRepository
                .lockByIdForUpdate(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
        if (order.paymentMethod() != OrderPaymentMethod.COD) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Only COD orders are eligible for confirmCodOrder.");
        }
        if (order.status() == OrderStatus.CONFIRMED
                || order.status() == OrderStatus.PROCESSING
                || order.status() == OrderStatus.COMPLETED) {
            if (stockGroupId.equals(order.stockReservationGroupId())) {
                return order;
            }
            throw CommerceOsException.conflict("COD order is already confirmed with a different reservation group.");
        }
        if (order.status() != OrderStatus.PENDING_PAYMENT) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION,
                    "COD order cannot be confirmed from status "
                            + order.status().name() + ".");
        }

        orderRepository.lockItemsByOrderIdForUpdate(tenantId, orderId);
        Instant now = clock.instant();
        int attached = orderRepository.attachReservations(
                tenantId, orderId, stockGroupId, reservationExpiresAt, command.couponRedemptionId(), now);
        if (attached != 1) {
            throw new IllegalStateException(
                    "Expected single order row update on COD reservation attach for " + orderId);
        }
        long expectedVersion = order.version();

        orderRepository.markAllItemsAllocated(tenantId, orderId);
        int updated = orderRepository.transitionToConfirmed(
                tenantId, orderId, OrderStatus.PENDING_PAYMENT, expectedVersion, now, now);
        if (updated != 1) {
            throw new IllegalStateException("Concurrent update prevented confirming COD order " + orderId);
        }

        Order confirmed = orderRepository
                .findById(tenantId, orderId)
                .orElseThrow(() -> new IllegalStateException("COD order vanished after confirmation: " + orderId));

        orderRepository.insertStatusHistory(new OrderStatusHistoryEntry(
                UUID.randomUUID(),
                tenantId,
                orderId,
                null,
                OrderStatus.CONFIRMED,
                actorId,
                actorType,
                "COD order placed and confirmed from validated checkout quote",
                now,
                command.correlationId()));

        Map<String, Object> safeMeta = new LinkedHashMap<>();
        safeMeta.put("orderId", confirmed.id().toString());
        safeMeta.put("displayNumber", confirmed.displayNumber().value());
        safeMeta.put("ownershipType", confirmed.ownershipType().name());
        safeMeta.put("paymentMethod", OrderPaymentMethod.COD.name());
        safeMeta.put("status", OrderStatus.CONFIRMED.name());
        safeMeta.put("grandTotalPaise", confirmed.grandTotalPaise());
        safeMeta.put("codFeePaise", confirmed.codFeePaise());
        safeMeta.put("currency", confirmed.currency());
        safeMeta.put("stockReservationGroupId", stockGroupId.toString());

        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                actorType,
                null,
                "ORDER_CREATED",
                "order:" + confirmed.id(),
                AuditResult.SUCCESS,
                safeMeta,
                now,
                command.correlationId()));

        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                actorType,
                null,
                "ORDER_CONFIRMED",
                "order:" + confirmed.id(),
                AuditResult.SUCCESS,
                safeMeta,
                now,
                command.correlationId()));

        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "Order",
                confirmed.id().toString(),
                confirmed.version(),
                EVENT_ORDER_CREATED,
                1,
                safeMeta,
                now,
                null));

        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                tenantId,
                UUID.randomUUID(),
                "Order",
                confirmed.id().toString(),
                confirmed.version(),
                EVENT_ORDER_CONFIRMED,
                1,
                safeMeta,
                now,
                null));

        return confirmed;
    }

    @Override
    public void markOrderPaymentException(
            UUID tenantId, UUID orderId, String reason, ActorType actorType, String actorId, String correlationId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        ActorType effectiveActor = normalizeAuditActor(actorType);
        String cleanActorId = normalizeActorId(actorId);

        tenantTxExecutor.executeInTenantTransaction(tenantId, () -> {
            Order locked = orderRepository
                    .lockByIdForUpdate(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            Instant now = clock.instant();
            if (!locked.exceptionFlag()) {
                orderRepository.markExceptionFlag(tenantId, orderId, true, now);
            }
            auditRecorder.recordTenant(new TenantAuditEntry(
                    tenantId,
                    cleanActorId,
                    effectiveActor,
                    null,
                    "ORDER_PAYMENT_EXCEPTION_MARKED",
                    "order:" + orderId,
                    AuditResult.FAILURE,
                    Map.of(
                            "orderId", orderId.toString(),
                            "orderStatus", locked.status().name(),
                            "reason", reason == null ? "Payment capture exception" : reason),
                    now,
                    correlationId));
            return null;
        });
    }

    private OrderCaptureConfirmationOutcome confirmInTx(
            OrderCaptureConfirmationCommand command, UUID tenantId, UUID orderId, ActorType actorType, String actorId) {
        Order order = orderRepository
                .lockByIdForUpdate(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));

        OrderCaptureConfirmationOutcome preconditionFailure = validatePreconditions(order, command);
        if (preconditionFailure != null) {
            return preconditionFailure;
        }

        orderRepository.lockItemsByOrderIdForUpdate(tenantId, orderId);
        Instant now = clock.instant();
        String reason = "Authoritative payment capture " + command.providerPaymentId();

        AllocationDecision stockDecision = allocateStockForOrder(tenantId, order, actorType, actorId, reason);
        if (stockDecision.insufficient() != null) {
            return recordInsufficientStockException(
                    order, stockDecision.insufficient(), actorType, actorId, now, command);
        }

        boolean lateRecovery = order.status() == OrderStatus.EXPIRED || stockDecision.recoveredAfterExpiry();
        boolean couponOverage = false;
        if (order.couponRedemptionId() != null) {
            CouponSettlementOutcome couponOutcome = couponSettlementPort.settleForOrderConfirmation(
                    tenantId, order.couponRedemptionId(), orderId, lateRecovery, actorType, actorId, reason);
            couponOverage = couponOutcome.overageApplied();
        }

        return finalizeOrderConfirmation(
                order, stockDecision.effectiveGroupId(), lateRecovery, couponOverage, actorType, actorId, command, now);
    }

    private static OrderCaptureConfirmationOutcome validatePreconditions(
            Order order, OrderCaptureConfirmationCommand command) {
        if (order.paymentMethod() != OrderPaymentMethod.PREPAID) {
            return new OrderCaptureConfirmationOutcome.IneligibleState(
                    order, "NOT_PREPAID_ORDER", "Only PREPAID orders are eligible for payment capture confirmation.");
        }
        if (order.grandTotalPaise() != command.capturedAmountPaise()
                || !order.currency().equalsIgnoreCase(command.currency())) {
            return new OrderCaptureConfirmationOutcome.IneligibleState(
                    order, "AMOUNT_OR_CURRENCY_MISMATCH", "Captured amount or currency does not match order total.");
        }
        if (order.status() == OrderStatus.CONFIRMED
                || order.status() == OrderStatus.PROCESSING
                || order.status() == OrderStatus.COMPLETED) {
            return new OrderCaptureConfirmationOutcome.AlreadyConfirmed(order);
        }
        if (order.status() == OrderStatus.CANCELLED || order.status() == OrderStatus.RTO_RETURNED) {
            return new OrderCaptureConfirmationOutcome.IneligibleState(
                    order,
                    "CAPTURE_ON_CANCELLED_ORDER",
                    "Captured payment arrived on terminal order status "
                            + order.status().name() + ".");
        }
        return null;
    }

    private AllocationDecision allocateStockForOrder(
            UUID tenantId, Order order, ActorType actorType, String actorId, String reason) {
        if (order.stockReservationGroupId() == null) {
            return new AllocationDecision(null, order.status() == OrderStatus.EXPIRED, null);
        }
        LateCaptureAllocationOutcome outcome =
                inventoryReservationPort.recoverAndAllocateForLateCapture(new LateCaptureAllocateCommand(
                        tenantId,
                        order.stockReservationGroupId(),
                        order.id(),
                        ActorType.SYSTEM,
                        "order-confirmation:" + order.id(),
                        reason));
        if (outcome instanceof LateCaptureAllocationOutcome.Allocated allocated) {
            return new AllocationDecision(
                    allocated.effectiveReservationGroupId(), allocated.recoveredAfterExpiry(), null);
        }
        return new AllocationDecision(null, false, (LateCaptureAllocationOutcome.InsufficientStock) outcome);
    }

    private OrderCaptureConfirmationOutcome recordInsufficientStockException(
            Order order,
            LateCaptureAllocationOutcome.InsufficientStock insufficient,
            ActorType actorType,
            String actorId,
            Instant now,
            OrderCaptureConfirmationCommand command) {
        orderRepository.markExceptionFlag(order.tenantId(), order.id(), true, now);
        Order updated = orderRepository.findById(order.tenantId(), order.id()).orElse(order);
        auditRecorder.recordTenant(new TenantAuditEntry(
                order.tenantId(),
                actorId,
                actorType,
                null,
                "ORDER_LATE_CAPTURE_STOCK_UNAVAILABLE",
                "order:" + order.id(),
                AuditResult.FAILURE,
                Map.of(
                        "orderId", order.id().toString(),
                        "displayNumber", order.displayNumber().value(),
                        "missingInventoryId", String.valueOf(insufficient.missingInventoryId()),
                        "missingVariantId", String.valueOf(insufficient.missingVariantId()),
                        "providerPaymentId", command.providerPaymentId()),
                now,
                command.correlationId()));
        return new OrderCaptureConfirmationOutcome.InsufficientStock(
                updated, insufficient.missingInventoryId(), insufficient.missingVariantId(), insufficient.safeReason());
    }

    private OrderCaptureConfirmationOutcome finalizeOrderConfirmation(
            Order order,
            UUID effectiveGroupId,
            boolean lateRecovery,
            boolean couponOverage,
            ActorType actorType,
            String actorId,
            OrderCaptureConfirmationCommand command,
            Instant now) {
        long expectedVersion = order.version();
        if (effectiveGroupId != null && !effectiveGroupId.equals(order.stockReservationGroupId())) {
            int linked = orderRepository.updateStockReservationGroupForRecovery(
                    order.tenantId(), order.id(), effectiveGroupId, now);
            if (linked != 1) {
                throw new IllegalStateException("Failed to attach recovered reservation group to order " + order.id());
            }
            expectedVersion++;
        }

        orderRepository.markAllItemsAllocated(order.tenantId(), order.id());
        int updated = orderRepository.transitionToConfirmed(
                order.tenantId(), order.id(), order.status(), expectedVersion, now, now);
        if (updated != 1) {
            throw new IllegalStateException("Concurrent update prevented confirming order " + order.id());
        }

        Order confirmed = orderRepository
                .findById(order.tenantId(), order.id())
                .orElseThrow(() -> new IllegalStateException("Order vanished after confirmation: " + order.id()));

        String historyReason = lateRecovery
                ? "ADR-011 late-capture recovery confirmed via payment " + command.providerPaymentId()
                : "Prepaid capture confirmed via payment " + command.providerPaymentId();
        orderRepository.insertStatusHistory(new OrderStatusHistoryEntry(
                UUID.randomUUID(),
                order.tenantId(),
                order.id(),
                order.status(),
                OrderStatus.CONFIRMED,
                actorId,
                actorType,
                historyReason,
                now,
                command.correlationId()));

        Map<String, Object> safeMeta = new LinkedHashMap<>();
        safeMeta.put("orderId", confirmed.id().toString());
        safeMeta.put("displayNumber", confirmed.displayNumber().value());
        safeMeta.put("priorStatus", order.status().name());
        safeMeta.put("newStatus", OrderStatus.CONFIRMED.name());
        safeMeta.put("paymentAttemptId", String.valueOf(command.paymentAttemptId()));
        safeMeta.put("providerPaymentId", command.providerPaymentId());
        safeMeta.put("lateCaptureRecovered", lateRecovery);
        safeMeta.put("couponOverageApplied", couponOverage);

        auditRecorder.recordTenant(new TenantAuditEntry(
                order.tenantId(),
                actorId,
                actorType,
                null,
                lateRecovery ? "ORDER_LATE_CAPTURE_RECOVERED" : "ORDER_CONFIRMED",
                "order:" + order.id(),
                AuditResult.SUCCESS,
                safeMeta,
                now,
                command.correlationId()));

        outboxPublisher.enqueueTenant(new TenantOutboxEvent(
                order.tenantId(),
                UUID.randomUUID(),
                "Order",
                confirmed.id().toString(),
                confirmed.version(),
                EVENT_ORDER_CONFIRMED,
                1,
                safeMeta,
                now,
                null));

        return new OrderCaptureConfirmationOutcome.Confirmed(
                confirmed, lateRecovery, couponOverage, effectiveGroupId, false);
    }

    private static ActorType normalizeAuditActor(ActorType actorType) {
        return actorType == null || actorType == ActorType.ANONYMOUS ? ActorType.SYSTEM : actorType;
    }

    private static String normalizeActorId(String rawActorId) {
        return rawActorId == null || rawActorId.isBlank() ? "system:order-confirmation" : rawActorId.trim();
    }

    private record AllocationDecision(
            UUID effectiveGroupId,
            boolean recoveredAfterExpiry,
            LateCaptureAllocationOutcome.InsufficientStock insufficient) {}
}
