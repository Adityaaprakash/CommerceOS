package com.commerceos.platformops.internal.notification;

/**
 * Durable lifecycle states for a logical notification record in {@code public.notification_logs}.
 */
public enum NotificationStatus {
    PENDING,
    PROCESSING,
    RETRY_PENDING,
    AMBIGUOUS,
    ACCEPTED,
    DEV_NOOP,
    FAILED,
    DEAD_LETTER,
    SKIPPED;

    public boolean isTerminalNoResend() {
        return this == ACCEPTED || this == DEV_NOOP || this == SKIPPED;
    }
}
