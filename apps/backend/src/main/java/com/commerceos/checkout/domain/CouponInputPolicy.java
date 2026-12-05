package com.commerceos.checkout.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.money.Money;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Deterministic normalization, validation, lifecycle transition, and cap-reduction rules for {@link Coupon}
 * and {@link PromotionRule} configurations.
 */
public final class CouponInputPolicy {

    public static final int MIN_CODE_LENGTH = 3;
    public static final int MAX_CODE_LENGTH = 32;
    public static final int MAX_NAME_LENGTH = 120;
    public static final int MAX_DESCRIPTION_LENGTH = 500;
    public static final int MAX_RULES_PER_COUPON = 200;
    public static final int MAX_RATE_BPS = 10_000;
    public static final long MAX_SAFE_PAISE = PricingMoneyArithmetic.MAX_SAFE_PAISE;
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z0-9][A-Z0-9_-]{2,31}$");

    private CouponInputPolicy() {}

    public record NormalizedRuleInput(PromotionRuleType ruleType, UUID productId, UUID collectionId) {}

    public static String normalizeRequiredCode(String rawCode, String pointer, List<FieldViolation> violations) {
        if (rawCode == null || rawCode.isBlank()) {
            violations.add(new FieldViolation(pointer, "Coupon code is required.", "REQUIRED"));
            return null;
        }
        String trimmed = rawCode.trim();
        if (trimmed.length() < MIN_CODE_LENGTH || trimmed.length() > MAX_CODE_LENGTH) {
            violations.add(new FieldViolation(
                    pointer,
                    "Coupon code must be between " + MIN_CODE_LENGTH + " and " + MAX_CODE_LENGTH + " characters.",
                    "INVALID_COUPON_CODE"));
            return null;
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (!CODE_PATTERN.matcher(upper).matches()) {
            violations.add(new FieldViolation(
                    pointer,
                    "Coupon code must start with A-Z or 0-9 and contain only ASCII A-Z, 0-9, '-', or '_'.",
                    "INVALID_COUPON_CODE"));
            return null;
        }
        return upper;
    }

    public static String normalizeOptionalCodeFilter(String rawCode, String pointer, List<FieldViolation> violations) {
        if (rawCode == null || rawCode.isBlank()) {
            return null;
        }
        String upper = rawCode.trim().toUpperCase(Locale.ROOT);
        if (upper.length() > MAX_CODE_LENGTH || !upper.matches("^[A-Z0-9_-]+$")) {
            violations.add(new FieldViolation(pointer, "Invalid coupon code filter.", "INVALID_COUPON_CODE"));
            return null;
        }
        return upper;
    }

    public static String normalizeName(String rawName, String pointer, List<FieldViolation> violations) {
        if (rawName == null || rawName.isBlank()) {
            violations.add(new FieldViolation(pointer, "Coupon name is required.", "REQUIRED"));
            return null;
        }
        String trimmed = rawName.trim();
        if (trimmed.length() > MAX_NAME_LENGTH) {
            violations.add(new FieldViolation(
                    pointer, "Coupon name must not exceed " + MAX_NAME_LENGTH + " characters.", "TOO_LONG"));
            return null;
        }
        return trimmed;
    }

    public static String normalizeDescription(String rawDesc, String pointer, List<FieldViolation> violations) {
        if (rawDesc == null || rawDesc.isBlank()) {
            return null;
        }
        String trimmed = rawDesc.trim();
        if (trimmed.length() > MAX_DESCRIPTION_LENGTH) {
            violations.add(new FieldViolation(
                    pointer, "Description must not exceed " + MAX_DESCRIPTION_LENGTH + " characters.", "TOO_LONG"));
            return null;
        }
        return trimmed;
    }

    public static void validateCouponConfiguration(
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
            List<NormalizedRuleInput> rules,
            CouponStatus status,
            List<FieldViolation> violations) {
        if (discountType == null) {
            violations.add(new FieldViolation("/discountType", "Discount type is required.", "REQUIRED"));
        } else {
            validateDiscountConfig(discountType, discountAmountPaise, discountRateBps, maxDiscountPaise, violations);
        }
        validateCurrencyAndBounds(minSubtotalPaise, currency, usageCap, perCustomerCap, violations);
        validateSchedule(validFrom, validUntil, violations);
        validateRules(appliesToAll, rules, violations);
        if (status == null) {
            violations.add(new FieldViolation("/status", "Coupon status is required.", "REQUIRED"));
        }
    }

    private static void validateDiscountConfig(
            CouponDiscountType discountType,
            Long discountAmountPaise,
            Integer discountRateBps,
            Long maxDiscountPaise,
            List<FieldViolation> violations) {
        switch (discountType) {
            case FREE_SHIPPING ->
                validateFreeShippingDiscount(discountAmountPaise, discountRateBps, maxDiscountPaise, violations);
            case FIXED -> validateFixedDiscount(discountAmountPaise, discountRateBps, maxDiscountPaise, violations);
            case PERCENTAGE ->
                validatePercentageDiscount(discountAmountPaise, discountRateBps, maxDiscountPaise, violations);
        }
    }

    private static void validateFixedDiscount(
            Long discountAmountPaise, Integer discountRateBps, Long maxDiscountPaise, List<FieldViolation> violations) {
        if (discountAmountPaise == null || discountAmountPaise <= 0L || discountAmountPaise > MAX_SAFE_PAISE) {
            violations.add(new FieldViolation(
                    "/discountAmountPaise",
                    "Fixed discount must be between 1 and " + MAX_SAFE_PAISE + " paise.",
                    "INVALID_DISCOUNT_AMOUNT"));
        }
        if (discountRateBps != null) {
            violations.add(new FieldViolation(
                    "/discountRateBps", "discountRateBps must be omitted for FIXED coupons.", "INVALID_CONFIG"));
        }
        if (maxDiscountPaise != null) {
            violations.add(new FieldViolation(
                    "/maxDiscountPaise", "maxDiscountPaise applies only to PERCENTAGE coupons.", "INVALID_CONFIG"));
        }
    }

    private static void validateFreeShippingDiscount(
            Long discountAmountPaise, Integer discountRateBps, Long maxDiscountPaise, List<FieldViolation> violations) {
        if (discountAmountPaise != null || discountRateBps != null || maxDiscountPaise != null) {
            violations.add(new FieldViolation(
                    "/discountType",
                    "FREE_SHIPPING coupons must not define a merchandise discount amount or rate.",
                    "INVALID_CONFIG"));
        }
    }

    private static void validatePercentageDiscount(
            Long discountAmountPaise, Integer discountRateBps, Long maxDiscountPaise, List<FieldViolation> violations) {
        if (discountRateBps == null || discountRateBps < 1 || discountRateBps > MAX_RATE_BPS) {
            violations.add(new FieldViolation(
                    "/discountRateBps",
                    "Percentage discount rate must be between 1 and 10000 basis points.",
                    "INVALID_DISCOUNT_RATE"));
        }
        if (discountAmountPaise != null) {
            violations.add(new FieldViolation(
                    "/discountAmountPaise",
                    "discountAmountPaise must be omitted for PERCENTAGE coupons.",
                    "INVALID_CONFIG"));
        }
        if (maxDiscountPaise != null && (maxDiscountPaise <= 0L || maxDiscountPaise > MAX_SAFE_PAISE)) {
            violations.add(new FieldViolation(
                    "/maxDiscountPaise",
                    "maxDiscountPaise must be between 1 and " + MAX_SAFE_PAISE + " paise.",
                    "INVALID_DISCOUNT_CAP"));
        }
    }

    private static void validateCurrencyAndBounds(
            Long minSubtotalPaise,
            String currency,
            Integer usageCap,
            Integer perCustomerCap,
            List<FieldViolation> violations) {
        if (currency != null && !Money.INR.equals(currency.trim().toUpperCase(Locale.ROOT))) {
            violations.add(
                    new FieldViolation("/currency", "Only INR currency is supported in v1.", "UNSUPPORTED_CURRENCY"));
        }
        if (minSubtotalPaise != null && (minSubtotalPaise < 0L || minSubtotalPaise > MAX_SAFE_PAISE)) {
            violations.add(new FieldViolation(
                    "/minSubtotalPaise",
                    "minSubtotalPaise must be between 0 and " + MAX_SAFE_PAISE + " paise.",
                    "INVALID_MIN_SUBTOTAL"));
        }
        if (usageCap != null && usageCap < 1) {
            violations.add(new FieldViolation("/usageCap", "usageCap must be at least 1.", "INVALID_USAGE_CAP"));
        }
        if (perCustomerCap != null && perCustomerCap < 1) {
            violations.add(
                    new FieldViolation("/perCustomerCap", "perCustomerCap must be at least 1.", "INVALID_USAGE_CAP"));
        }
    }

    private static void validateSchedule(Instant validFrom, Instant validUntil, List<FieldViolation> violations) {
        if (validFrom == null) {
            violations.add(new FieldViolation("/validFrom", "validFrom timestamp is required.", "REQUIRED"));
            return;
        }
        if (validUntil != null && !validUntil.isAfter(validFrom)) {
            violations.add(new FieldViolation(
                    "/validUntil", "validUntil must be strictly after validFrom.", "INVALID_VALIDITY_WINDOW"));
        }
    }

    private static void validateRules(
            boolean appliesToAll, List<NormalizedRuleInput> rules, List<FieldViolation> violations) {
        List<NormalizedRuleInput> list = rules == null ? List.of() : rules;
        if (list.size() > MAX_RULES_PER_COUPON) {
            violations.add(new FieldViolation(
                    "/rules",
                    "Coupons may configure at most " + MAX_RULES_PER_COUPON + " scope rules.",
                    "TOO_MANY_RULES"));
            return;
        }
        Set<UUID> includeProducts = new LinkedHashSet<>();
        Set<UUID> excludeProducts = new LinkedHashSet<>();
        Set<UUID> includeCollections = new LinkedHashSet<>();
        Set<UUID> excludeCollections = new LinkedHashSet<>();
        for (int i = 0; i < list.size(); i++) {
            NormalizedRuleInput r = list.get(i);
            String ptr = "/rules/" + i;
            validateSingleRule(
                    r, ptr, includeProducts, excludeProducts, includeCollections, excludeCollections, violations);
        }
        if (!appliesToAll && includeProducts.isEmpty() && includeCollections.isEmpty()) {
            violations.add(new FieldViolation(
                    "/rules",
                    "Scoped coupons (appliesToAll=false) require at least one INCLUDE_PRODUCT or INCLUDE_COLLECTION rule.",
                    "MISSING_INCLUDE_SCOPE"));
        }
    }

    private static void validateSingleRule(
            NormalizedRuleInput rule,
            String pointer,
            Set<UUID> includeProducts,
            Set<UUID> excludeProducts,
            Set<UUID> includeCollections,
            Set<UUID> excludeCollections,
            List<FieldViolation> violations) {
        if (rule == null || rule.ruleType() == null) {
            violations.add(new FieldViolation(pointer, "Rule type is required.", "REQUIRED"));
            return;
        }
        switch (rule.ruleType()) {
            case INCLUDE_PRODUCT ->
                registerTarget(
                        rule.productId(),
                        rule.collectionId(),
                        pointer,
                        includeProducts,
                        excludeProducts,
                        true,
                        violations);
            case EXCLUDE_PRODUCT ->
                registerTarget(
                        rule.productId(),
                        rule.collectionId(),
                        pointer,
                        excludeProducts,
                        includeProducts,
                        true,
                        violations);
            case INCLUDE_COLLECTION ->
                registerTarget(
                        rule.collectionId(),
                        rule.productId(),
                        pointer,
                        includeCollections,
                        excludeCollections,
                        false,
                        violations);
            case EXCLUDE_COLLECTION ->
                registerTarget(
                        rule.collectionId(),
                        rule.productId(),
                        pointer,
                        excludeCollections,
                        includeCollections,
                        false,
                        violations);
        }
    }

    private static void registerTarget(
            UUID requiredId,
            UUID forbiddenOtherId,
            String pointer,
            Set<UUID> targetSet,
            Set<UUID> oppositeSet,
            boolean productTarget,
            List<FieldViolation> violations) {
        String reqField = productTarget ? "/productId" : "/collectionId";
        String otherField = productTarget ? "/collectionId" : "/productId";
        if (requiredId == null) {
            violations.add(new FieldViolation(pointer + reqField, "Target ID is required.", "REQUIRED"));
            return;
        }
        if (forbiddenOtherId != null) {
            violations.add(
                    new FieldViolation(pointer + otherField, "Unexpected target ID for rule type.", "INVALID_RULE"));
            return;
        }
        if (!targetSet.add(requiredId)) {
            violations.add(
                    new FieldViolation(pointer + reqField, "Duplicate target in coupon rules.", "DUPLICATE_RULE"));
            return;
        }
        if (oppositeSet.contains(requiredId)) {
            violations.add(new FieldViolation(
                    pointer + reqField, "Target cannot be both included and excluded.", "CONFLICTING_RULE"));
        }
    }

    public static void assertLifecycleAndCapUpdateAllowed(
            Coupon current,
            CouponStatus targetStatus,
            Integer newUsageCap,
            Integer newPerCustomerCap,
            long globalCommitted,
            int maxPerCustomerCommitted) {
        Objects.requireNonNull(current, "current must not be null");
        Objects.requireNonNull(targetStatus, "targetStatus must not be null");
        if (current.status() == CouponStatus.ARCHIVED) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TRANSITION, "Archived coupons are immutable historical records.");
        }
        if (newUsageCap != null && newUsageCap.longValue() < globalCommitted) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "Global usageCap (" + newUsageCap + ") cannot be reduced below already committed usage ("
                            + globalCommitted + ").");
        }
        if (newPerCustomerCap != null && newPerCustomerCap < maxPerCustomerCommitted) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT,
                    "perCustomerCap (" + newPerCustomerCap + ") cannot be reduced below existing customer usage ("
                            + maxPerCustomerCommitted + ").");
        }
    }
}
