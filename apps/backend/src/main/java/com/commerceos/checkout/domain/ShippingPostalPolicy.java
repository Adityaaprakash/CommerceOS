package com.commerceos.checkout.domain;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Canonical, bounded exact-PIN matching for merchant-configured zones. */
public final class ShippingPostalPolicy {
    private static final Pattern PIN = Pattern.compile("^[1-9][0-9]{5}$");

    private ShippingPostalPolicy() {}

    public static Set<String> validate(Set<String> pins) {
        if (pins == null || pins.isEmpty() || pins.size() > 1000) {
            throw new IllegalArgumentException("A zone must contain between 1 and 1000 PINs.");
        }
        for (String pin : pins) {
            if (pin == null || !PIN.matcher(pin).matches()) {
                throw new IllegalArgumentException("Invalid Indian postal code.");
            }
        }
        return Set.copyOf(pins);
    }

    public static boolean overlaps(Set<String> first, Set<String> second) {
        Set<String> intersection = new HashSet<>(validate(first));
        intersection.retainAll(validate(second));
        return !intersection.isEmpty();
    }
}
