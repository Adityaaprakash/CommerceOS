package com.commerceos.tenancy.application;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * Canonical workspace permission identifiers derived from FEATURE_SPECIFICATION.md Section 5.
 * Only {@link #GRANTABLE_EXTRA_PERMISSIONS} may be added explicitly to {@link SystemRole#MANAGER}.
 */
public enum WorkspacePermission {
    STORE_SETTINGS_MANAGE,
    TAX_MANAGE,
    INTEGRATIONS_MANAGE,
    BILLING_MANAGE,
    STAFF_ADMIN,
    CATALOG_READ,
    CATALOG_WRITE,
    INVENTORY_MANAGE,
    INVENTORY_FULFILMENT_ADJUST,
    CUSTOMER_VIEW,
    PRIVACY_MANAGE,
    COUPON_MANAGE,
    ORDER_VIEW,
    ORDER_FULFILMENT_VIEW,
    ORDER_FULFIL_SHIP,
    ORDER_CANCEL_APPROVE,
    REFUND_INITIATE,
    FINANCE_EXPORT,
    THEME_PUBLISH,
    AUDIT_VIEW_FULL,
    AUDIT_VIEW_SCOPED;

    /**
     * Exact three capabilities grantable via {@code extra_permissions} on {@link SystemRole#MANAGER} (ADR-007).
     */
    public static final Set<WorkspacePermission> GRANTABLE_EXTRA_PERMISSIONS =
            Collections.unmodifiableSet(EnumSet.of(REFUND_INITIATE, FINANCE_EXPORT, THEME_PUBLISH));
}
