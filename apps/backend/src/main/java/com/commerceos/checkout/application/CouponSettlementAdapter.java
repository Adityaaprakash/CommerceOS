package com.commerceos.checkout.application;

import com.commerceos.checkout.application.CouponReservationPort.CouponReservationResult;
import com.commerceos.checkout.application.CouponReservationPort.RedeemCouponCommand;
import com.commerceos.checkout.application.CouponReservationPort.RedeemLateCaptureCommand;
import com.commerceos.orders.application.OrderCouponSettlementPort;
import com.commerceos.shared.audit.ActorType;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Checkout module adapter fulfilling {@link OrderCouponSettlementPort} for commercial order
 * confirmation and ADR-011 late-capture coupon recovery.
 */
@Service
public class CouponSettlementAdapter implements OrderCouponSettlementPort {

    private final CouponReservationPort couponReservationPort;

    public CouponSettlementAdapter(CouponReservationPort couponReservationPort) {
        this.couponReservationPort =
                Objects.requireNonNull(couponReservationPort, "couponReservationPort must not be null");
    }

    @Override
    public CouponSettlementOutcome settleForOrderConfirmation(
            UUID tenantId,
            UUID couponRedemptionId,
            UUID orderId,
            boolean allowLateCaptureRecovery,
            ActorType actorType,
            String actorId,
            String reason) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(couponRedemptionId, "couponRedemptionId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");

        CouponReservationResult res = allowLateCaptureRecovery
                ? couponReservationPort.redeemForLateCapture(
                        new RedeemLateCaptureCommand(tenantId, couponRedemptionId, orderId, actorType, actorId, reason))
                : couponReservationPort.redeem(
                        new RedeemCouponCommand(tenantId, couponRedemptionId, orderId, actorType, actorId, reason));

        boolean recoveredFromExpiry = allowLateCaptureRecovery && res.expiredAt() == null;
        return new CouponSettlementOutcome(
                res.reservationId(), res.overageFlag(), recoveredFromExpiry, res.idempotentReplay());
    }
}
