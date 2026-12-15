package com.commerceos.platformops.internal.notification;

/**
 * Outcome certainty persisted on {@code notification_logs} so expired worker leases and
 * ambiguous provider timeouts never blindly trigger duplicate email sends.
 */
public enum NotificationOutcomeCertainty {
    NONE,
    KNOWN_NOT_ACCEPTED,
    AMBIGUOUS,
    CONFIRMED_ACCEPTED
}
