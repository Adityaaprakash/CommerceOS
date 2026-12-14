package com.commerceos.orders.application;

import com.commerceos.orders.domain.CancellationRequest;
import com.commerceos.orders.domain.CancellationRequestStatus;
import com.commerceos.orders.domain.Exchange;
import com.commerceos.orders.domain.ExchangeStatus;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderItem;
import com.commerceos.orders.domain.ReturnItem;
import com.commerceos.orders.domain.ReturnRequest;
import com.commerceos.orders.domain.ReturnRequestStatus;
import com.commerceos.orders.domain.ReturnResolution;
import com.commerceos.orders.domain.ReturnResolutionObligation;
import com.commerceos.orders.domain.ReturnResolutionObligationStatus;
import com.commerceos.orders.internal.persistence.CancellationRequestJdbcRepository;
import com.commerceos.orders.internal.persistence.ExchangeJdbcRepository;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.orders.internal.persistence.ReturnRequestJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.TenantDirectory;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Coordinates locked order, cancellation, return obligation, and exchange mutual-exclusivity
 * invariants on behalf of the {@code payments} refund engine.
 */
@Service
public class OrderRefundService implements OrderRefundPort {

    private static final Set<ExchangeStatus> ACTIVE_EXCHANGE_STATUSES = EnumSet.of(
            ExchangeStatus.REQUESTED,
            ExchangeStatus.RESERVED,
            ExchangeStatus.REPLACEMENT_CREATED,
            ExchangeStatus.COMPLETED);

    private static final Set<ReturnResolutionObligationStatus> REFUND_ELIGIBLE_OBLIGATION_STATUSES = EnumSet.of(
            ReturnResolutionObligationStatus.PENDING, ReturnResolutionObligationStatus.REFUND_FALLBACK_PENDING);

    private final TenantDirectory tenantDirectory;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final OrderJdbcRepository orderRepository;
    private final CancellationRequestJdbcRepository cancellationRepository;
    private final ReturnRequestJdbcRepository returnRepository;
    private final ExchangeJdbcRepository exchangeRepository;

    public OrderRefundService(
            TenantDirectory tenantDirectory,
            TenantTransactionExecutor tenantTxExecutor,
            OrderJdbcRepository orderRepository,
            CancellationRequestJdbcRepository cancellationRepository,
            ReturnRequestJdbcRepository returnRepository,
            ExchangeJdbcRepository exchangeRepository) {
        this.tenantDirectory = Objects.requireNonNull(tenantDirectory, "tenantDirectory must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.cancellationRepository =
                Objects.requireNonNull(cancellationRepository, "cancellationRepository must not be null");
        this.returnRepository = Objects.requireNonNull(returnRepository, "returnRepository must not be null");
        this.exchangeRepository = Objects.requireNonNull(exchangeRepository, "exchangeRepository must not be null");
    }

    @Override
    public OrderRefundContext lockOrderRefundContext(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        tenantDirectory
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() -> CommerceOsException.notFound("Tenant was not found."));

        Order order = orderRepository
                .lockByIdForUpdate(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
        List<OrderItem> items = orderRepository.lockItemsByOrderIdForUpdate(tenantId, orderId);
        List<CancellationRequest> cancellations = cancellationRepository.findByOrderId(tenantId, orderId);
        List<ReturnRequest> returnRequests = returnRepository.findByOrderId(tenantId, orderId);
        List<ReturnItem> returnItems = returnRequests.stream()
                .flatMap(rr -> returnRepository.lockItemsForUpdate(tenantId, rr.id()).stream())
                .toList();
        List<ReturnResolutionObligation> obligations = returnRepository.findObligationsByOrderId(tenantId, orderId);
        List<Exchange> exchanges = exchangeRepository.findByOriginalOrderId(tenantId, orderId);
        Instant dbNow = orderRepository.dbClockNow(tenantId);
        return new OrderRefundContext(
                order, items, cancellations, returnRequests, returnItems, obligations, exchanges, dbNow);
    }

    @Override
    public OrderRefundContext readOrderRefundContext(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);

        Order order = orderRepository
                .findById(tenantId, orderId)
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
        List<OrderItem> items = orderRepository.findItemsByOrderId(tenantId, orderId);
        List<CancellationRequest> cancellations = cancellationRepository.findByOrderId(tenantId, orderId);
        List<ReturnRequest> returnRequests = returnRepository.findByOrderId(tenantId, orderId);
        List<ReturnItem> returnItems = returnRequests.stream()
                .flatMap(rr -> returnRepository.findItems(tenantId, rr.id()).stream())
                .toList();
        List<ReturnResolutionObligation> obligations = returnRepository.findObligationsByOrderId(tenantId, orderId);
        List<Exchange> exchanges = exchangeRepository.findByOriginalOrderId(tenantId, orderId);
        Instant dbNow = orderRepository.dbClockNow(tenantId);
        return new OrderRefundContext(
                order, items, cancellations, returnRequests, returnItems, obligations, exchanges, dbNow);
    }

    @Override
    public void reserveRefundOrderEffectsInTx(ReserveOrderRefundCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(cmd.tenantId());
        validateScopedRequests(cmd);

        List<Exchange> activeExchanges =
                exchangeRepository.findByOriginalOrderId(cmd.tenantId(), cmd.orderId()).stream()
                        .filter(ex -> ACTIVE_EXCHANGE_STATUSES.contains(ex.status()))
                        .toList();

        for (ItemEntitlementReservation res : cmd.itemReservations()) {
            reserveSingleItemEntitlement(cmd, res, activeExchanges);
        }

        if (cmd.settleImmediately() && cmd.returnRequestId() != null) {
            markReturnRequestResolvedIfAllDone(cmd.tenantId(), cmd.returnRequestId(), cmd.refundId(), cmd.now());
        }
    }

    @Override
    public void finalizeOrReleaseRefundOrderEffectsInTx(OrderRefundSettlementCommand cmd) {
        Objects.requireNonNull(cmd, "command must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(cmd.tenantId());
        if (cmd.succeeded()) {
            finalizeSucceededObligations(cmd);
        } else {
            releaseFailedEntitlements(cmd);
        }
    }

    private void validateScopedRequests(ReserveOrderRefundCommand cmd) {
        if (cmd.cancellationRequestId() != null) {
            CancellationRequest req = cancellationRepository
                    .lockByIdForUpdate(cmd.tenantId(), cmd.cancellationRequestId())
                    .orElseThrow(() -> CommerceOsException.notFound("Cancellation request was not found."));
            if (!req.orderId().equals(cmd.orderId())) {
                throw CommerceOsException.conflict("Cancellation request does not belong to target order.");
            }
            if (req.status() == CancellationRequestStatus.REJECTED
                    || req.status() == CancellationRequestStatus.PENDING_REVIEW) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Cancellation request is not approved for refund execution.");
            }
        }
        if (cmd.returnRequestId() != null) {
            ReturnRequest rr = returnRepository
                    .lockByIdForUpdate(cmd.tenantId(), cmd.returnRequestId())
                    .orElseThrow(() -> CommerceOsException.notFound("Return request was not found."));
            if (!rr.orderId().equals(cmd.orderId())) {
                throw CommerceOsException.conflict("Return request does not belong to target order.");
            }
            if (rr.status() != ReturnRequestStatus.INSPECTED && rr.status() != ReturnRequestStatus.RESOLUTION_PENDING) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_TRANSITION, "Return request has not reached inspected resolution state.");
            }
        }
    }

    private void reserveSingleItemEntitlement(
            ReserveOrderRefundCommand cmd, ItemEntitlementReservation res, List<Exchange> activeExchanges) {
        if (res.returnResolutionObligationId() != null) {
            ReturnResolutionObligation obligation = returnRepository
                    .lockObligationByIdForUpdate(cmd.tenantId(), res.returnResolutionObligationId())
                    .orElseThrow(() -> CommerceOsException.notFound("Return resolution obligation was not found."));
            if (!obligation.orderId().equals(cmd.orderId())
                    || !obligation.orderItemId().equals(res.orderItemId())) {
                throw CommerceOsException.conflict("Return obligation does not match order item.");
            }
            if (!REFUND_ELIGIBLE_OBLIGATION_STATUSES.contains(obligation.status())) {
                throw CommerceOsException.of(
                        ApiErrorCode.CONFLICT,
                        "Return resolution obligation is already reserved or resolved: " + obligation.status());
            }
            boolean hasActiveExchange = activeExchanges.stream()
                    .anyMatch(ex -> ex.returnResolutionObligationId().equals(obligation.id()));
            if (hasActiveExchange) {
                throw CommerceOsException.of(
                        ApiErrorCode.CONFLICT,
                        "Return obligation is claimed by an active exchange and cannot also be refunded.");
            }
            ReturnResolutionObligationStatus nextStatus = cmd.settleImmediately()
                    ? ReturnResolutionObligationStatus.RESOLVED
                    : ReturnResolutionObligationStatus.REFUND_RESERVED;
            int updated = returnRepository.updateObligationStatus(
                    cmd.tenantId(),
                    obligation.id(),
                    obligation.status(),
                    nextStatus,
                    cmd.refundId(),
                    cmd.settleImmediately() ? cmd.now() : null,
                    cmd.now());
            if (updated != 1) {
                throw CommerceOsException.conflict("Concurrent return obligation modification prevented refund.");
            }
        }

        int qtyUpdated = orderRepository.incrementItemRefundedQty(
                cmd.tenantId(), cmd.orderId(), res.orderItemId(), res.quantity(), res.requireReturnedUnitsOnly());
        if (qtyUpdated != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Requested refund quantity exceeds eligible cancelled or returned units.");
        }
    }

    private void finalizeSucceededObligations(OrderRefundSettlementCommand cmd) {
        for (SettledRefundItem item : cmd.items()) {
            UUID obId = item.returnResolutionObligationId();
            if (obId == null) {
                continue;
            }
            returnRepository.lockObligationByIdForUpdate(cmd.tenantId(), obId).ifPresent(ob -> {
                if (ob.status() == ReturnResolutionObligationStatus.REFUND_RESERVED
                        && Objects.equals(ob.resolvedReferenceId(), cmd.refundId())) {
                    returnRepository.updateObligationStatus(
                            cmd.tenantId(),
                            ob.id(),
                            ReturnResolutionObligationStatus.REFUND_RESERVED,
                            ReturnResolutionObligationStatus.RESOLVED,
                            cmd.refundId(),
                            cmd.now(),
                            cmd.now());
                }
            });
        }
        if (cmd.returnRequestId() != null) {
            markReturnRequestResolvedIfAllDone(cmd.tenantId(), cmd.returnRequestId(), cmd.refundId(), cmd.now());
        }
    }

    private void releaseFailedEntitlements(OrderRefundSettlementCommand cmd) {
        for (SettledRefundItem item : cmd.items()) {
            if (item.orderItemId() != null && item.quantity() > 0) {
                orderRepository.decrementItemRefundedQty(
                        cmd.tenantId(), cmd.orderId(), item.orderItemId(), item.quantity());
            }
            UUID obId = item.returnResolutionObligationId();
            if (obId == null) {
                continue;
            }
            returnRepository.lockObligationByIdForUpdate(cmd.tenantId(), obId).ifPresent(ob -> {
                if (ob.status() == ReturnResolutionObligationStatus.REFUND_RESERVED
                        && Objects.equals(ob.resolvedReferenceId(), cmd.refundId())) {
                    ReturnResolutionObligationStatus revertedStatus =
                            ob.requestedResolution() == ReturnResolution.EXCHANGE
                                    ? ReturnResolutionObligationStatus.REFUND_FALLBACK_PENDING
                                    : ReturnResolutionObligationStatus.PENDING;
                    returnRepository.updateObligationStatus(
                            cmd.tenantId(),
                            ob.id(),
                            ReturnResolutionObligationStatus.REFUND_RESERVED,
                            revertedStatus,
                            null,
                            null,
                            cmd.now());
                }
            });
        }
    }

    private void markReturnRequestResolvedIfAllDone(UUID tenantId, UUID returnRequestId, UUID refundId, Instant now) {
        List<ReturnResolutionObligation> all = returnRepository.findObligationsByRequestId(tenantId, returnRequestId);
        if (!all.isEmpty() && all.stream().allMatch(ob -> ob.status() == ReturnResolutionObligationStatus.RESOLVED)) {
            returnRepository.findById(tenantId, returnRequestId).ifPresent(rr -> {
                if (rr.status() == ReturnRequestStatus.RESOLUTION_PENDING) {
                    returnRepository.markResolved(tenantId, returnRequestId, refundId.toString(), now);
                }
            });
        }
    }
}
