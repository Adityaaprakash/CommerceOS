package com.commerceos.checkout.application;

import com.commerceos.orders.application.OrderCancellationCouponPort;
import com.commerceos.shared.audit.ActorType;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Checkout-side implementation of the orders cancellation coupon release port. */
@Service
public class OrderCancellationCouponAdapter implements OrderCancellationCouponPort {
    private final CouponReservationPort couponReservationPort;

    public OrderCancellationCouponAdapter(CouponReservationPort couponReservationPort) {
        this.couponReservationPort =
                Objects.requireNonNull(couponReservationPort, "couponReservationPort must not be null");
    }

    @Override
    public void releaseUnusedCouponReservation(
            UUID tenantId, UUID couponRedemptionId, ActorType actorType, String actorId, String reason) {
        couponReservationPort.release(new CouponReservationPort.ReleaseCouponCommand(
                tenantId, couponRedemptionId, actorType, actorId, reason));
    }
}
