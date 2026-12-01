package com.commerceos.catalog.domain;

/**
 * Domain-neutral product tax classifications compatible with future Phase 5A tax_rules
 * without embedding unverified statutory tax percentages in product records.
 */
public enum ProductTaxClass {
    STANDARD,
    REDUCED,
    EXEMPT,
    ZERO_RATED
}
