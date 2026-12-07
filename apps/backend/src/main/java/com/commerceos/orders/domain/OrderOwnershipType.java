package com.commerceos.orders.domain;

/** Distinguishes account-owned, opaque-guest-owned, and anonymized order subjects. */
public enum OrderOwnershipType {
    ACCOUNT,
    GUEST,
    ANONYMIZED
}
