package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.commerceos.catalog.domain.ProductTaxClass;
import com.commerceos.checkout.application.CheckoutAncillaryTaxService;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.PlaceOfSupplyOutcome;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.StateTaxComponentType;
import com.commerceos.checkout.domain.PlaceOfSupplyPolicy.SupplyType;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;
import com.commerceos.checkout.domain.TaxRule;
import com.commerceos.checkout.domain.TaxRuleStatus;
import com.commerceos.checkout.internal.persistence.TaxRuleJdbcRepository;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.TenantModels.GstRegistrationType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CheckoutAncillaryTaxServiceUnitTests {
    @Test
    void merchantSelectedRatesRespectPlaceAndInclusivePricing() {
        var repository = mock(TaxRuleJdbcRepository.class);
        var service = new CheckoutAncillaryTaxService(repository);
        var merchandise = mock(PricingResult.class);
        UUID tenant = UUID.randomUUID();
        UUID ruleId = UUID.randomUUID();
        Instant now = Instant.parse("2025-01-01T00:00:00Z");
        var rule = new TaxRule(
                ruleId,
                tenant,
                ProductTaxClass.STANDARD,
                null,
                0,
                null,
                1800,
                now.minusSeconds(60),
                null,
                TaxRuleStatus.ACTIVE,
                3,
                now,
                now);
        when(merchandise.tenantId()).thenReturn(tenant);
        when(merchandise.calculatedAt()).thenReturn(now);
        when(merchandise.gstRegistrationType()).thenReturn(GstRegistrationType.REGULAR);
        when(merchandise.placeOfSupply())
                .thenReturn(new PlaceOfSupplyOutcome(
                        SupplyType.INTRA_STATE, StateTaxComponentType.SGST, "29", "29", true, false));
        when(repository.findById(tenant, ruleId)).thenReturn(Optional.of(rule));
        assertThatThrownBy(() -> service.calculate(merchandise, 10000, null)).isInstanceOf(CommerceOsException.class);
        var exclusive = service.calculate(merchandise, 10000, ruleId);
        assertThat(exclusive.calculation().taxBreakdown().cgst().amountMinor()).isEqualTo(900);
        assertThat(exclusive.calculation().taxBreakdown().sgst().amountMinor()).isEqualTo(900);
        assertThat(exclusive.calculation().finalPayable().amountMinor()).isEqualTo(11800);
        assertThat(exclusive.rule().version()).isEqualTo(3);
        when(merchandise.taxInclusivePricing()).thenReturn(true);
        var inclusive = service.calculate(merchandise, 11800, ruleId);
        assertThat(inclusive.calculation().taxableAmount().amountMinor()).isEqualTo(10000);
        assertThat(inclusive.calculation().finalPayable().amountMinor()).isEqualTo(11800);
        when(merchandise.placeOfSupply())
                .thenReturn(new PlaceOfSupplyOutcome(
                        SupplyType.INTER_STATE, StateTaxComponentType.NONE, "29", "27", true, false));
        assertThat(service.calculate(merchandise, 11800, ruleId)
                        .calculation()
                        .taxBreakdown()
                        .igst()
                        .amountMinor())
                .isEqualTo(1800);
        assertThat(service.calculate(merchandise, 0, null)
                        .calculation()
                        .taxBreakdown()
                        .totalTax()
                        .amountMinor())
                .isZero();
        when(merchandise.placeOfSupply())
                .thenReturn(new PlaceOfSupplyOutcome(
                        SupplyType.INTRA_STATE, StateTaxComponentType.UTGST, "04", "04", true, false));
        assertThat(service.calculate(merchandise, 11800, ruleId)
                        .calculation()
                        .taxBreakdown()
                        .utgst()
                        .amountMinor())
                .isEqualTo(900);
        when(merchandise.taxInclusivePricing()).thenReturn(false);
        assertThat(service.calculate(merchandise, 3, ruleId)
                        .calculation()
                        .taxBreakdown()
                        .totalTax()
                        .amountMinor())
                .isEqualTo(1);
        when(merchandise.gstRegistrationType()).thenReturn(GstRegistrationType.UNREGISTERED);
        assertThat(service.calculate(merchandise, 10000, null)
                        .calculation()
                        .finalPayable()
                        .amountMinor())
                .isEqualTo(10000);
        when(merchandise.gstRegistrationType()).thenReturn(GstRegistrationType.COMPOSITION);
        assertThat(service.calculate(merchandise, 10000, null)
                        .calculation()
                        .taxBreakdown()
                        .totalTax()
                        .amountMinor())
                .isZero();
        assertThatThrownBy(() -> service.calculate(
                        merchandise, com.commerceos.checkout.domain.PricingMoneyArithmetic.MAX_SAFE_PAISE + 1, null))
                .isInstanceOf(CommerceOsException.class);
    }
}
