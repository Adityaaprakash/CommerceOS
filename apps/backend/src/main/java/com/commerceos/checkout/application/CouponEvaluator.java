package com.commerceos.checkout.application;

import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.shared.money.Money;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Public read-only promotion evaluation contracts exported by {@code checkout :: application}
 * for future Phase 5C carts and Phase 5D checkout quotes. Read-only evaluation never consumes
 * coupon usage counters.
 */
public interface CouponEvaluator {

    CouponEvaluationResult evaluate(CouponEvaluationCommand command);

    default CouponEvaluationResult evaluateSingleCodeSelection(
            List<String> rawCouponCodes, CouponEvaluationCommand command) {
        if (rawCouponCodes != null && rawCouponCodes.size() > 1) {
            throw com.commerceos.shared.error.CommerceOsException.of(
                    com.commerceos.shared.error.ApiErrorCode.COUPON_INVALID,
                    "Only one coupon may be applied per order in v1.");
        }
        return evaluate(command);
    }

    record CouponProbeContext(String actorKey, HttpServletRequest httpRequest) {}

    record CouponEvaluationCommand(
            UUID tenantId,
            String couponCode,
            UUID customerId,
            PricingCommand pricingCommand,
            Instant effectiveAsOf,
            CouponProbeContext probeContext) {}

    record CouponEvaluationResult(
            UUID couponId,
            String normalizedCode,
            long couponVersion,
            CouponDiscountType discountType,
            Money eligibleBasis,
            Money discountAmount,
            List<String> eligibleLineIds,
            List<String> excludedLineIds,
            Integer globalRemainingCapacity,
            Integer customerRemainingCapacity,
            PricingResult pricingResult) {}
}
