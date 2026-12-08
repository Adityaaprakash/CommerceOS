package com.commerceos.orders.application;

import com.commerceos.shared.audit.ActorType;
import java.util.UUID;

/**
 * Internal SPI exported by {@code orders} and implemented by {@code checkout} so order
 * confirmation can finalize or perform ADR-011 late-capture settlement of coupon redemptions without
 * creating a circular dependency between {@code orders} and {@code checkout}.
 */
public interface OrderCouponSettlementPort {

    CouponSettlementOutcome settleForOrderConfirmation(
            UUID tenantId,
            UUID couponRedemptionId,
            UUID orderId,
            boolean allowLateCaptureRecovery,
            ActorType actorType,
            String actorId,
            String reason);

    record CouponSettlementOutcome(
            UUID redemptionId, boolean overageApplied, boolean recoveredFromExpiry, boolean idempotentReplay) {}
}
