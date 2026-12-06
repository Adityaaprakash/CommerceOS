package com.commerceos.checkout.application;

import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.domain.PricingDomainModels.AncillaryChargeTaxResult;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.PricingDomainModels.TaxRuleSnapshot;
import com.commerceos.checkout.domain.PurePricingEngine;
import com.commerceos.checkout.internal.persistence.TaxRuleJdbcRepository;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.money.Money;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Resolves merchant-selected ancillary rules in the caller's checkout snapshot. */
@Service
public class CheckoutAncillaryTaxService {
    private final TaxRuleJdbcRepository rules;

    public CheckoutAncillaryTaxService(TaxRuleJdbcRepository rules) {
        this.rules = Objects.requireNonNull(rules);
    }

    public record ChargeTax(AncillaryChargeTaxResult calculation, TaxRuleSnapshot rule) {}

    public ChargeTax calculate(PricingResult merchandise, long chargePaise, UUID ruleId) {
        TaxRuleSnapshot snapshot = null;
        ProductTaxClass taxClass = ProductTaxClass.ZERO_RATED;
        int rate = 0;
        if (merchandise.gstRegistrationType() == GstRegistrationType.REGULAR && chargePaise > 0) {
            if (ruleId == null) {
                throw CommerceOsException.of(
                        ApiErrorCode.TAX_CONFIGURATION_MISSING, "An ancillary charge tax rule must be configured.");
            }
            var rule = rules.findById(merchandise.tenantId(), ruleId)
                    .filter(r -> r.isEffectiveAt(merchandise.calculatedAt()) && r.matchesUnitPrice(chargePaise))
                    .orElseThrow(() -> CommerceOsException.of(
                            ApiErrorCode.TAX_CONFIGURATION_MISSING,
                            "The ancillary charge tax rule is unavailable or does not cover the charge."));
            snapshot = new TaxRuleSnapshot(
                    rule.id(),
                    rule.version(),
                    rule.taxClass(),
                    rule.hsnCode(),
                    rule.gstRateBps(),
                    rule.effectiveFrom(),
                    rule.effectiveTo());
            rate = rule.gstRateBps();
            taxClass = rule.taxClass();
        }
        return new ChargeTax(
                PurePricingEngine.calculateAncillaryChargeTax(
                        Money.inr(chargePaise),
                        merchandise.taxInclusivePricing(),
                        rate,
                        merchandise.placeOfSupply(),
                        merchandise.gstRegistrationType(),
                        taxClass),
                snapshot);
    }
}
