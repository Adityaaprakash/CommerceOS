package com.commerceos.checkout.domain;

/**
 * Lifecycle states for tenant-scoped GST tax rules.
 * Archived rules are preserved for historical order and invoice auditability.
 */
public enum TaxRuleStatus {
    DRAFT,
    ACTIVE,
    ARCHIVED
}
