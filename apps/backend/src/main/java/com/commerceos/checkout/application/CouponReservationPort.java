package com.commerceos.checkout.application;

import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponRedemptionState;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.money.Money;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Authoritative transactional port exported by {@code checkout} for atomic coupon capacity
 * reservation, consumption ({@code RESERVED -> REDEEMED}), explicit release ({@code RESERVED -> RELEASED}),
 * and lookup by future cart/checkout/order orchestration.
 *
 * <p>Global lock protocol: {@code tenants (FOR SHARE) -> customers (FOR SHARE/UPDATE) -> coupons (FOR UPDATE)
 * -> coupon_counters (GLOBAL then CUSTOMER FOR UPDATE) -> coupon_redemptions (id ASC FOR UPDATE)}.
 * Callers requiring an identical catalog/pricing/coupon snapshot across multiple reads (e.g. Phase 5D
 * quote generation or Phase 6A order creation) should wrap execution in a {@code REPEATABLE READ}
 * compatible outer transaction rather than relying on standalone {@code READ COMMITTED}.
 */
public interface CouponReservationPort {

    CouponReservationResult reserve(ReserveCouponCommand command);

    CouponReservationResult redeem(RedeemCouponCommand command);

    CouponReservationResult redeemForLateCapture(RedeemLateCaptureCommand command);

    CouponReservationResult release(ReleaseCouponCommand command);

    Optional<CouponReservationResult> findById(UUID tenantId, UUID reservationId);

    Optional<CouponReservationResult> findByOperationKey(UUID tenantId, String operationKey);

    record ReserveCouponCommand(
            UUID tenantId,
            String operationKey,
            String couponCode,
            UUID customerId,
            UUID orderId,
            Integer ttlMinutesOverride,
            PricingCommand pricingCommand,
            ActorType actorType,
            String actorId,
            String reason) {}

    record RedeemCouponCommand(
            UUID tenantId, UUID reservationId, UUID orderId, ActorType actorType, String actorId, String reason) {}

    record RedeemLateCaptureCommand(
            UUID tenantId, UUID reservationId, UUID orderId, ActorType actorType, String actorId, String reason) {}

    record ReleaseCouponCommand(
            UUID tenantId, UUID reservationId, ActorType actorType, String actorId, String reason) {}

    record CouponReservationResult(
            UUID reservationId,
            UUID tenantId,
            UUID couponId,
            String normalizedCode,
            long couponVersion,
            CouponDiscountType discountType,
            UUID customerId,
            UUID orderId,
            String operationKey,
            Money eligibleBasis,
            Money discountAmount,
            CouponRedemptionState state,
            boolean overageFlag,
            Instant reservedAt,
            Instant expiresAt,
            Instant redeemedAt,
            Instant releasedAt,
            Instant expiredAt,
            String releaseReason,
            boolean idempotentReplay,
            PricingResult pricingResult) {}
}
