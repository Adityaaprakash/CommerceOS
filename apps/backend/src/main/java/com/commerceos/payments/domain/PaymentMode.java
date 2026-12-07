package com.commerceos.payments.domain;

/**
 * Isolated gateway credential execution mode preventing TEST/LIVE cross-routing.
 */
public enum PaymentMode {
    TEST,
    LIVE
}
