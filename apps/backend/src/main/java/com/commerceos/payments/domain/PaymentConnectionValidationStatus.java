package com.commerceos.payments.domain;

/**
 * Provider credential healthcheck verification state for a merchant payment connection.
 */
public enum PaymentConnectionValidationStatus {
    UNVERIFIED,
    VERIFIED,
    INVALID
}
