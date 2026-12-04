package com.commerceos.checkout.domain;

import com.commerceos.catalog.domain.ProductTaxClass;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped India GST tax rule entity matching {@code public.tax_rules}.
 */
public record TaxRule(
        UUID id,
        UUID tenantId,
        ProductTaxClass taxClass,
        String hsnCode,
        long minUnitPricePaise,
        Long maxUnitPricePaise,
        int gstRateBps,
        Instant effectiveFrom,
        Instant effectiveTo,
        TaxRuleStatus status,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    public TaxRule {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(taxClass, "taxClass must not be null");
        Objects.requireNonNull(effectiveFrom, "effectiveFrom must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public boolean isEffectiveAt(Instant asOf) {
        Objects.requireNonNull(asOf, "asOf must not be null");
        return status == TaxRuleStatus.ACTIVE
                && !asOf.isBefore(effectiveFrom)
                && (effectiveTo == null || asOf.isBefore(effectiveTo));
    }

    public boolean matchesUnitPrice(long unitPricePaise) {
        return unitPricePaise >= minUnitPricePaise
                && (maxUnitPricePaise == null || unitPricePaise <= maxUnitPricePaise);
    }

    public boolean matchesHsn(String productHsnCode) {
        if (hsnCode == null) {
            return true;
        }
        return productHsnCode != null && productHsnCode.startsWith(hsnCode);
    }

    public int hsnSpecificity() {
        return hsnCode == null ? 0 : hsnCode.length();
    }
}
