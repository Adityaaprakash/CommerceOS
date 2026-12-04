package com.commerceos.checkout.domain;

/**
 * Typed relational promotion scope rule types enforced with composite tenant-scoped foreign keys.
 */
public enum PromotionRuleType {
    INCLUDE_PRODUCT,
    EXCLUDE_PRODUCT,
    INCLUDE_COLLECTION,
    EXCLUDE_COLLECTION
}
