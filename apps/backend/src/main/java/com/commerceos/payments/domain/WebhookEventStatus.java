package com.commerceos.payments.domain;

/**
 * Processing lifecycle states for durable {@code webhook_events} inbox entries.
 */
public enum WebhookEventStatus {
    RECEIVED,
    PROCESSING,
    PROCESSED,
    FAILED,
    IGNORED;

    public boolean isTerminal() {
        return this == PROCESSED || this == FAILED || this == IGNORED;
    }
}
