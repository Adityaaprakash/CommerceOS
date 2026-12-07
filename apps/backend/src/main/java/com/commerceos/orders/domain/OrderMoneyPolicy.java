package com.commerceos.orders.domain;

import com.commerceos.shared.money.Money;
import java.util.Objects;

/** Safe integer-paise bounds and checked arithmetic helpers for the {@code orders} module. */
public final class OrderMoneyPolicy {

    public static final long MAX_SAFE_PAISE = 9_007_199_254_740_991L;

    private OrderMoneyPolicy() {}

    public static long requireSafeNonNegative(long paise, String fieldName) {
        if (paise < 0L || paise > MAX_SAFE_PAISE) {
            throw new IllegalArgumentException(
                    fieldName + " must be between 0 and " + MAX_SAFE_PAISE + " paise, got " + paise);
        }
        return paise;
    }

    public static long checkedAdd(long a, long b, String fieldName) {
        long sum = Math.addExact(a, b);
        if (sum < 0L || sum > MAX_SAFE_PAISE) {
            throw new IllegalArgumentException(fieldName + " exceeds max safe paise bounds: " + sum);
        }
        return sum;
    }

    public static String requireInrCurrency(String currency) {
        Objects.requireNonNull(currency, "currency must not be null");
        if (!Money.INR.equals(currency)) {
            throw new IllegalArgumentException("Unsupported currency for orders: " + currency);
        }
        return currency;
    }
}
