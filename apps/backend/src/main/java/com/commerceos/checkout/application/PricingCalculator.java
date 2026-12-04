package com.commerceos.checkout.application;

import com.commerceos.checkout.application.PricingModels.PricingCommand;
import com.commerceos.checkout.domain.PricingDomainModels.PricingResult;

/**
 * Authoritative public contract for deterministic server-side product, add-on, discount, and
 * India GST pricing calculations consumed by future promotions (5B), carts (5C), quotes (5D),
 * and checkout order creation (6A).
 */
public interface PricingCalculator {

    PricingResult calculate(PricingCommand command);
}
