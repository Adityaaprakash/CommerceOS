package com.commerceos.checkout.domain;

import com.commerceos.catalog.domain.CatalogInputPolicy;
import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Validation, normalization, overlap detection, and lifecycle transition rules for {@link TaxRule}.
 */
public final class TaxRuleInputPolicy {

    public static final int MIN_RATE_BPS = 0;
    public static final int MAX_RATE_BPS = 10_000;
    public static final long MAX_SAFE_PAISE = PricingMoneyArithmetic.MAX_SAFE_PAISE;

    private TaxRuleInputPolicy() {}

    public static String normalizeHsnOrNull(String rawHsn, String pointer, List<FieldViolation> violations) {
        return CatalogInputPolicy.normalizeHsnCode(rawHsn, pointer, violations);
    }

    public static void validateRuleFields(
            ProductTaxClass taxClass,
            String hsnCode,
            long minUnitPricePaise,
            Long maxUnitPricePaise,
            int gstRateBps,
            Instant effectiveFrom,
            Instant effectiveTo,
            TaxRuleStatus status,
            List<FieldViolation> violations) {
        if (taxClass == null) {
            violations.add(new FieldViolation("/taxClass", "Tax class is required.", "REQUIRED"));
        }
        validatePriceBand(minUnitPricePaise, maxUnitPricePaise, violations);
        validateRate(taxClass, gstRateBps, violations);
        validateEffectivePeriod(effectiveFrom, effectiveTo, violations);
        if (status == null) {
            violations.add(new FieldViolation("/status", "Tax rule status is required.", "REQUIRED"));
        }
    }

    private static void validatePriceBand(
            long minUnitPricePaise, Long maxUnitPricePaise, List<FieldViolation> violations) {
        if (minUnitPricePaise < 0L || minUnitPricePaise > MAX_SAFE_PAISE) {
            violations.add(new FieldViolation(
                    "/minUnitPricePaise",
                    "Minimum unit price must be between 0 and " + MAX_SAFE_PAISE + " paise.",
                    "INVALID_PRICE_BAND"));
        }
        if (maxUnitPricePaise != null) {
            if (maxUnitPricePaise < 0L || maxUnitPricePaise > MAX_SAFE_PAISE) {
                violations.add(new FieldViolation(
                        "/maxUnitPricePaise",
                        "Maximum unit price must be between 0 and " + MAX_SAFE_PAISE + " paise.",
                        "INVALID_PRICE_BAND"));
            } else if (maxUnitPricePaise < minUnitPricePaise) {
                violations.add(new FieldViolation(
                        "/maxUnitPricePaise",
                        "Maximum unit price must be greater than or equal to minimum unit price.",
                        "INVALID_PRICE_BAND"));
            }
        }
    }

    private static void validateRate(ProductTaxClass taxClass, int gstRateBps, List<FieldViolation> violations) {
        if (gstRateBps < MIN_RATE_BPS || gstRateBps > MAX_RATE_BPS) {
            violations.add(new FieldViolation(
                    "/gstRateBps",
                    "GST rate in basis points must be between " + MIN_RATE_BPS + " and " + MAX_RATE_BPS + ".",
                    "INVALID_TAX_RATE"));
        } else if ((taxClass == ProductTaxClass.EXEMPT || taxClass == ProductTaxClass.ZERO_RATED) && gstRateBps != 0) {
            violations.add(new FieldViolation(
                    "/gstRateBps",
                    "EXEMPT and ZERO_RATED tax rules must have gstRateBps equal to 0.",
                    "ZERO_RATE_CLASS_MISMATCH"));
        }
    }

    private static void validateEffectivePeriod(
            Instant effectiveFrom, Instant effectiveTo, List<FieldViolation> violations) {
        if (effectiveFrom == null) {
            violations.add(new FieldViolation("/effectiveFrom", "Effective start timestamp is required.", "REQUIRED"));
        } else if (effectiveTo != null && !effectiveTo.isAfter(effectiveFrom)) {
            violations.add(new FieldViolation(
                    "/effectiveTo", "Effective end timestamp must be strictly after effectiveFrom.", "INVALID_PERIOD"));
        }
    }

    public static void assertMutableTransitionAllowed(TaxRule current, TaxRule candidate, Instant now) {
        Objects.requireNonNull(current, "current must not be null");
        Objects.requireNonNull(candidate, "candidate must not be null");
        Objects.requireNonNull(now, "now must not be null");

        if (current.status() == TaxRuleStatus.ARCHIVED) {
            throw CommerceOsException.of(
                    com.commerceos.shared.error.ApiErrorCode.INVALID_TRANSITION,
                    "Archived tax rules are immutable historical records.");
        }
        if (current.status() == TaxRuleStatus.DRAFT) {
            return;
        }
        if (candidate.status() == TaxRuleStatus.DRAFT) {
            throw CommerceOsException.of(
                    com.commerceos.shared.error.ApiErrorCode.INVALID_TRANSITION,
                    "Active tax rule cannot revert to DRAFT.");
        }
        if (!current.effectiveFrom().isAfter(now)) {
            assertImmutableTermsUnchanged(current, candidate);
            assertEffectiveEndNotRetroactive(current, candidate, now);
        }
    }

    private static void assertEffectiveEndNotRetroactive(TaxRule current, TaxRule candidate, Instant now) {
        if (Objects.equals(current.effectiveTo(), candidate.effectiveTo())) {
            return;
        }
        if (current.effectiveTo() != null && !current.effectiveTo().isAfter(now)) {
            throw CommerceOsException.of(
                    com.commerceos.shared.error.ApiErrorCode.INVALID_TRANSITION,
                    "Expired active tax rules cannot reopen or alter effectiveTo; archive the rule instead.");
        }
        if (candidate.effectiveTo() == null) {
            return;
        }
        if (!candidate.effectiveTo().isAfter(current.effectiveFrom())
                || candidate.effectiveTo().isBefore(now)) {
            throw CommerceOsException.validationFailed(
                    "Effective end timestamp cannot be placed in the past for an active tax rule.",
                    List.of(new FieldViolation(
                            "/effectiveTo",
                            "effectiveTo must be at or after the current time and after effectiveFrom.",
                            "INVALID_EFFECTIVE_TO")));
        }
    }

    private static void assertImmutableTermsUnchanged(TaxRule current, TaxRule candidate) {
        boolean unchanged = current.taxClass() == candidate.taxClass()
                && Objects.equals(current.hsnCode(), candidate.hsnCode())
                && current.minUnitPricePaise() == candidate.minUnitPricePaise()
                && Objects.equals(current.maxUnitPricePaise(), candidate.maxUnitPricePaise())
                && current.gstRateBps() == candidate.gstRateBps()
                && current.effectiveFrom().equals(candidate.effectiveFrom());
        if (!unchanged) {
            throw CommerceOsException.of(
                    com.commerceos.shared.error.ApiErrorCode.INVALID_TRANSITION,
                    "Already-effective tax rules cannot alter rate, HSN, price band, or effectiveFrom; end-date or archive and create a new rule.");
        }
    }

    public static boolean rulesOverlap(TaxRule a, TaxRule b) {
        if (a.taxClass() != b.taxClass()) {
            return false;
        }
        if (!Objects.equals(a.hsnCode(), b.hsnCode())) {
            return false;
        }
        return priceBandsOverlap(a, b) && effectivePeriodsOverlap(a, b);
    }

    private static boolean priceBandsOverlap(TaxRule a, TaxRule b) {
        long aMax = a.maxUnitPricePaise() != null ? a.maxUnitPricePaise() : Long.MAX_VALUE;
        long bMax = b.maxUnitPricePaise() != null ? b.maxUnitPricePaise() : Long.MAX_VALUE;
        return a.minUnitPricePaise() <= bMax && b.minUnitPricePaise() <= aMax;
    }

    private static boolean effectivePeriodsOverlap(TaxRule a, TaxRule b) {
        Instant aEnd = a.effectiveTo() != null ? a.effectiveTo() : Instant.MAX;
        Instant bEnd = b.effectiveTo() != null ? b.effectiveTo() : Instant.MAX;
        return a.effectiveFrom().isBefore(bEnd) && b.effectiveFrom().isBefore(aEnd);
    }

    public static String bucketLockKey(java.util.UUID tenantId, ProductTaxClass taxClass, String hsnCode) {
        return tenantId + "|" + taxClass.name() + "|" + (hsnCode == null ? "" : hsnCode);
    }
}
