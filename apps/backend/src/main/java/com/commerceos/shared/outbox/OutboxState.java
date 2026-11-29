package com.commerceos.shared.outbox;

public enum OutboxState {
    PENDING,
    PROCESSING,
    FAILED,
    PUBLISHED,
    DEAD_LETTER
}
