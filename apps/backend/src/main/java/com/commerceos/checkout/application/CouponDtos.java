package com.commerceos.checkout.application;

import com.commerceos.checkout.domain.CouponDiscountType;
import com.commerceos.checkout.domain.CouponStatus;
import com.commerceos.checkout.domain.PromotionRuleType;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * OpenAPI 3.1 DTO contracts for tenant-scoped merchant coupons and promotion rules under
 * {@code /api/v1/merchant/coupons}.
 */
public final class CouponDtos {

    private CouponDtos() {}

    @Schema(description = "Relational product or collection inclusion/exclusion scope rule.")
    public record PromotionRuleDto(
            @NotNull(message = "ruleType is required.") PromotionRuleType ruleType,
            UUID productId,
            UUID collectionId) {}

    @Schema(description = "Authoritative server-tracked usage counters for a coupon.")
    public record CouponUsageSummaryResponse(
            int reservedCount, int redeemedCount, int overageRedeemedCount, Integer remainingOrdinaryCapacity) {}

    @Schema(description = "Tenant-scoped coupon definition, promotion rules, and counter summary.")
    public record CouponResponse(
            UUID id,
            UUID tenantId,
            String normalizedCode,
            String name,
            String description,
            CouponDiscountType discountType,
            Long discountAmountPaise,
            Integer discountRateBps,
            Long maxDiscountPaise,
            Long minSubtotalPaise,
            String currency,
            Instant validFrom,
            Instant validUntil,
            Integer usageCap,
            Integer perCustomerCap,
            boolean appliesToAll,
            boolean verifiedCustomerRequired,
            CouponStatus status,
            long version,
            List<PromotionRuleDto> rules,
            CouponUsageSummaryResponse usageSummary,
            Instant createdAt,
            Instant updatedAt) {}

    @Schema(description = "Cursor-paginated merchant coupon response.")
    public record CouponPageResponse(List<CouponResponse> items, String nextCursor, boolean hasMore) {}

    @Schema(description = "Create a tenant-scoped coupon definition and promotion rules.")
    public record CreateCouponRequest(
            @NotBlank(message = "code is required.")
            @Size(min = 3, max = 32, message = "code must be between 3 and 32 characters.")
            String code,

            @NotBlank(message = "name is required.") @Size(max = 120, message = "name must not exceed 120 characters.")
            String name,

            @Size(max = 500, message = "description must not exceed 500 characters.")
            String description,

            @NotNull(message = "discountType is required.") CouponDiscountType discountType,
            Long discountAmountPaise,
            Integer discountRateBps,
            Long maxDiscountPaise,
            Long minSubtotalPaise,
            String currency,

            @NotNull(message = "validFrom is required.") Instant validFrom,
            Instant validUntil,
            Integer usageCap,
            Integer perCustomerCap,
            Boolean appliesToAll,
            Boolean verifiedCustomerRequired,
            CouponStatus status,

            @Valid List<PromotionRuleDto> rules) {}

    @Schema(description = "Partial update request for a coupon definition (requires If-Match ETag).")
    public record UpdateCouponRequest(
            @Size(min = 3, max = 32, message = "code must be between 3 and 32 characters.")
            String code,

            @Size(max = 120, message = "name must not exceed 120 characters.")
            String name,

            @Size(max = 500, message = "description must not exceed 500 characters.")
            String description,

            Boolean clearDescription,
            CouponDiscountType discountType,
            Long discountAmountPaise,
            Integer discountRateBps,
            Long maxDiscountPaise,
            Boolean clearMaxDiscount,
            Long minSubtotalPaise,
            Boolean clearMinSubtotal,
            Instant validFrom,
            Instant validUntil,
            Boolean clearValidUntil,
            Integer usageCap,
            Boolean clearUsageCap,
            Integer perCustomerCap,
            Boolean clearPerCustomerCap,
            Boolean appliesToAll,
            Boolean verifiedCustomerRequired,
            CouponStatus status,

            @Valid List<PromotionRuleDto> rules) {}
}
