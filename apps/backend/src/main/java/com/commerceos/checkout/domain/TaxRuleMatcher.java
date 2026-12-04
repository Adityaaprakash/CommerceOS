package com.commerceos.checkout.domain;

import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic India GST tax-rule selector enforcing explicit specificity precedence:
 * longest matching HSN prefix (8-digit &gt; 6-digit &gt; 4-digit &gt; generic tax-class default),
 * exact effective interval {@code [effectiveFrom, effectiveTo)}, and inclusive price-band matching.
 */
public final class TaxRuleMatcher {

    private TaxRuleMatcher() {}

    public static TaxRule matchRule(
            List<TaxRule> candidateRules,
            ProductTaxClass taxClass,
            String productHsnCode,
            long unitPricePaise,
            Instant asOf) {
        Objects.requireNonNull(candidateRules, "candidateRules must not be null");
        Objects.requireNonNull(asOf, "asOf must not be null");
        if (taxClass == null) {
            throw CommerceOsException.of(
                    ApiErrorCode.TAX_CONFIGURATION_MISSING,
                    "Product taxClass is required for REGULAR GST tax calculation.");
        }

        List<TaxRule> matches = new ArrayList<>();
        int maxSpecificity = -1;
        for (TaxRule rule : candidateRules) {
            if (rule.taxClass() != taxClass) {
                continue;
            }
            if (!rule.isEffectiveAt(asOf) || !rule.matchesUnitPrice(unitPricePaise)) {
                continue;
            }
            if (!rule.matchesHsn(productHsnCode)) {
                continue;
            }
            int specificity = rule.hsnSpecificity();
            if (specificity > maxSpecificity) {
                maxSpecificity = specificity;
                matches.clear();
                matches.add(rule);
            } else if (specificity == maxSpecificity) {
                matches.add(rule);
            }
        }

        if (matches.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TAX_CONFIGURATION_MISSING,
                    "No active effective GST tax rule matched taxClass=" + taxClass.name() + ".");
        }
        if (matches.size() > 1) {
            throw CommerceOsException.conflict("Ambiguous active tax rules matched taxClass=" + taxClass.name() + ".");
        }
        return matches.getFirst();
    }
}
