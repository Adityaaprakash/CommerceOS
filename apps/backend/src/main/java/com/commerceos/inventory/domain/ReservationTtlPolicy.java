package com.commerceos.inventory.domain;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.util.List;

/**
 * Enforces BR-INV-03 reservation hold duration bounds (15m default, merchant-configurable 5..30m).
 */
public final class ReservationTtlPolicy {

    public static final int DEFAULT_TTL_MINUTES = 15;
    public static final int MIN_TTL_MINUTES = 5;
    public static final int MAX_TTL_MINUTES = 30;

    private ReservationTtlPolicy() {}

    public static int resolveTtlMinutes(Integer configuredMinutes) {
        if (configuredMinutes == null) {
            return DEFAULT_TTL_MINUTES;
        }
        return validateTtlMinutes(configuredMinutes, "/reservationTtlMinutes");
    }

    public static int validateTtlMinutes(int ttlMinutes, String pointer) {
        if (ttlMinutes < MIN_TTL_MINUTES || ttlMinutes > MAX_TTL_MINUTES) {
            throw CommerceOsException.validationFailed(
                    "Reservation hold TTL must be between " + MIN_TTL_MINUTES + " and " + MAX_TTL_MINUTES + " minutes.",
                    List.of(new FieldViolation(
                            pointer,
                            "Reservation hold TTL must be between 5 and 30 minutes.",
                            "INVALID_RESERVATION_TTL")));
        }
        return ttlMinutes;
    }
}
