package com.commerceos.orders.application;

import com.commerceos.shared.audit.ActorType;
import java.util.UUID;

/** Orders-owned outbound port for releasing an unused checkout coupon reservation. */
public interface OrderCancellationCouponPort {
    void releaseUnusedCouponReservation(
            UUID tenantId, UUID couponRedemptionId, ActorType actorType, String actorId, String reason);
}
