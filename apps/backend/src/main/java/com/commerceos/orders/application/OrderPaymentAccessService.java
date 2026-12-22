package com.commerceos.orders.application;

import com.commerceos.customers.application.CustomerReadFacade;
import com.commerceos.customers.application.CustomerReadFacade.CustomerCheckoutSummary;
import com.commerceos.inventory.application.InventoryReservationPort;
import com.commerceos.inventory.application.InventoryReservationPort.ReservationResult;
import com.commerceos.orders.domain.Order;
import com.commerceos.orders.domain.OrderOwnershipType;
import com.commerceos.orders.domain.OrderPaymentMethod;
import com.commerceos.orders.domain.OrderStatus;
import com.commerceos.orders.internal.persistence.OrderJdbcRepository;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Enforces storefront shopper/guest ownership verification and live inventory/coupon hold
 * checks inside tenant transactions before payment initiation, verification, or order reads.
 */
@Service
public class OrderPaymentAccessService implements OrderPaymentAccessPort {

    private static final int MAX_RETAINED_ORDER_TOKENS = 8;
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");

    private final OrderJdbcRepository orderRepository;
    private final OrderPlacementPort orderPlacementPort;
    private final CustomerReadFacade customerReadFacade;
    private final InventoryReservationPort inventoryReservationPort;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final ObjectProvider<GuestTrackingGrantStore> trackingGrantStoreProvider;
    private final boolean secureCookie;

    public OrderPaymentAccessService(
            OrderJdbcRepository orderRepository,
            OrderPlacementPort orderPlacementPort,
            CustomerReadFacade customerReadFacade,
            InventoryReservationPort inventoryReservationPort,
            TenantTransactionExecutor tenantTxExecutor,
            ObjectProvider<GuestTrackingGrantStore> trackingGrantStoreProvider,
            @Value("${commerceos.auth.cookie.secure:true}") boolean secureCookie) {
        this.orderRepository = Objects.requireNonNull(orderRepository, "orderRepository must not be null");
        this.orderPlacementPort = Objects.requireNonNull(orderPlacementPort, "orderPlacementPort must not be null");
        this.customerReadFacade = Objects.requireNonNull(customerReadFacade, "customerReadFacade must not be null");
        this.inventoryReservationPort =
                Objects.requireNonNull(inventoryReservationPort, "inventoryReservationPort must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.trackingGrantStoreProvider =
                Objects.requireNonNull(trackingGrantStoreProvider, "trackingGrantStoreProvider must not be null");
        this.secureCookie = secureCookie;
    }

    @Override
    public List<String> readGuestOrderTokens(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) {
            return List.of();
        }
        String expectedCookieName = secureCookie ? "__Host-cos_guest_order" : "cos_guest_order";
        List<String> valid = new ArrayList<>();
        for (Cookie cookie : request.getCookies()) {
            if (!expectedCookieName.equals(cookie.getName()) || cookie.getValue() == null) {
                continue;
            }
            for (String part : cookie.getValue().split("\\.")) {
                if (HEX64.matcher(part).matches() && !valid.contains(part)) {
                    valid.add(part);
                    if (valid.size() >= MAX_RETAINED_ORDER_TOKENS) {
                        return List.copyOf(valid);
                    }
                }
            }
        }
        return List.copyOf(valid);
    }

    @Override
    public PayableOrderContext authorizeAndInspectForPayment(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID orderId,
            List<String> rawGuestOrderTokens,
            Duration minimumRemainingHold,
            boolean lockOrderForShare) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        Duration minHold = minimumRemainingHold == null ? Duration.ZERO : minimumRemainingHold;

        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Instant dbNow = orderRepository.dbClockNow(tenantId);

        Order order = (lockOrderForShare
                        ? orderRepository.lockByIdForShare(tenantId, orderId)
                        : orderRepository.findById(tenantId, orderId))
                .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));

        String actorScope = resolveVerifiedOwnerScope(actor, tenantId, order, rawGuestOrderTokens, dbNow);
        boolean prepaidPending =
                order.paymentMethod() == OrderPaymentMethod.PREPAID && order.status() == OrderStatus.PENDING_PAYMENT;

        HoldStatus holdStatus = evaluateHoldStatus(tenantId, order, dbNow, minHold);
        return new PayableOrderContext(
                order,
                actorScope,
                dbNow,
                prepaidPending,
                holdStatus.active(),
                holdStatus.expiresAt(),
                holdStatus.failureReason());
    }

    @Override
    public AuthorizedOrderReadContext authorizeOrderRead(
            AuthenticatedActor actor, UUID tenantId, UUID orderId, List<String> rawGuestOrderTokens) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        return tenantTxExecutor.executeInTenantReadOnlyTransaction(tenantId, () -> {
            Instant dbNow = orderRepository.dbClockNow(tenantId);
            Order order = orderRepository
                    .findById(tenantId, orderId)
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            String actorScope = resolveVerifiedOwnerScope(actor, tenantId, order, rawGuestOrderTokens, dbNow);
            return new AuthorizedOrderReadContext(order, actorScope, dbNow);
        });
    }

    @Override
    public Optional<Order> findOrderWithinTenant(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return orderRepository.findById(tenantId, orderId);
    }

    @Override
    public Optional<Order> lockOrderByIdForUpdate(UUID tenantId, UUID orderId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return orderRepository.lockByIdForUpdate(tenantId, orderId);
    }

    private String resolveVerifiedOwnerScope(
            AuthenticatedActor actor, UUID tenantId, Order order, List<String> rawGuestTokens, Instant dbNow) {
        if (actor != null) {
            if (actor.audience() != AuthAudience.SHOPPER
                    || actor.authState() != AuthSessionState.AUTHENTICATED
                    || !tenantId.equals(actor.tenantId())) {
                throw CommerceOsException.notFound("Order was not found.");
            }
            CustomerCheckoutSummary customer = customerReadFacade
                    .findActiveCustomerForShopper(tenantId, actor.userId())
                    .orElseThrow(() -> CommerceOsException.notFound("Order was not found."));
            if (order.ownershipType() != OrderOwnershipType.ACCOUNT
                    || !customer.customerId().equals(order.customerId())) {
                throw CommerceOsException.notFound("Order was not found.");
            }
            return "customer:" + customer.customerId();
        }
        if (order.ownershipType() != OrderOwnershipType.GUEST || rawGuestTokens == null || rawGuestTokens.isEmpty()) {
            throw CommerceOsException.notFound("Order was not found.");
        }
        if (matchesAnyGuestToken(tenantId, order, rawGuestTokens, dbNow)) {
            return "guest:" + order.id();
        }
        throw CommerceOsException.notFound("Order was not found.");
    }

    private boolean matchesAnyGuestToken(UUID tenantId, Order order, List<String> rawGuestTokens, Instant dbNow) {
        GuestTrackingGrantStore trackingGrantStore = trackingGrantStoreProvider.getIfAvailable();
        for (String token : rawGuestTokens) {
            if (orderPlacementPort.verifyGuestOrderToken(tenantId, order, token, dbNow)) {
                return true;
            }
            if (trackingGrantStore != null && trackingGrantStore.matchesTrackingGrant(tenantId, order.id(), token)) {
                return true;
            }
        }
        return false;
    }

    private HoldStatus evaluateHoldStatus(UUID tenantId, Order order, Instant dbNow, Duration minHold) {
        if (order.stockReservationGroupId() == null) {
            return new HoldStatus(false, null, "Order does not hold an active inventory reservation.");
        }
        Optional<ReservationResult> resOpt =
                inventoryReservationPort.findById(tenantId, order.stockReservationGroupId());
        if (resOpt.isEmpty()) {
            return new HoldStatus(false, null, "Inventory reservation group was not found.");
        }
        ReservationResult res = resOpt.get();
        if (!res.isActive()) {
            return new HoldStatus(
                    false, res.expiresAt(), "Inventory reservation is no longer active (" + res.status() + ").");
        }
        Instant cutoff = dbNow.plus(minHold);
        if (!res.expiresAt().isAfter(cutoff)) {
            return new HoldStatus(
                    false,
                    res.expiresAt(),
                    "Inventory reservation hold has expired or lacks sufficient remaining TTL.");
        }
        if (order.couponRedemptionId() != null
                && !orderRepository.isCouponRedemptionActive(tenantId, order.couponRedemptionId(), dbNow)) {
            return new HoldStatus(false, res.expiresAt(), "Coupon reservation hold is no longer active.");
        }
        return new HoldStatus(true, res.expiresAt(), null);
    }

    private record HoldStatus(boolean active, Instant expiresAt, String failureReason) {}
}
