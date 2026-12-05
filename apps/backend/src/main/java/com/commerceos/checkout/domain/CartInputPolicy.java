package com.commerceos.checkout.domain;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Pure domain validation, opaque guest token generation, and checked quantity/cart-size bounds.
 */
public final class CartInputPolicy {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int GUEST_TOKEN_BYTES = 32;
    private static final Pattern GUEST_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{32,128}$");

    private CartInputPolicy() {}

    public static String generateOpaqueGuestToken() {
        byte[] bytes = new byte[GUEST_TOKEN_BYTES];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static boolean isPlausibleGuestToken(String rawToken) {
        return rawToken != null && GUEST_TOKEN_PATTERN.matcher(rawToken).matches();
    }

    public static int validateQuantity(Integer rawQty, String pointer, int maxPerLine) {
        if (rawQty == null) {
            throw CommerceOsException.validationFailed(
                    "Quantity is required.", List.of(new FieldViolation(pointer, "Quantity is required.", "REQUIRED")));
        }
        if (rawQty < 1 || rawQty > maxPerLine) {
            throw CommerceOsException.validationFailed(
                    "Quantity must be between 1 and " + maxPerLine + ".",
                    List.of(new FieldViolation(
                            pointer, "Quantity must be between 1 and " + maxPerLine + ".", "INVALID_QUANTITY")));
        }
        return rawQty;
    }

    public static int checkedAddQuantity(int existingQty, int addQty, String pointer, int maxPerLine) {
        int updated;
        try {
            updated = Math.addExact(existingQty, addQty);
        } catch (ArithmeticException ex) {
            throw CommerceOsException.validationFailed(
                    "Line quantity exceeds maximum permitted bounds.",
                    List.of(new FieldViolation(pointer, "Quantity overflow.", "MAX_QUANTITY_EXCEEDED")));
        }
        if (updated < 1 || updated > maxPerLine) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Total line quantity cannot exceed " + maxPerLine + " units.");
        }
        return updated;
    }

    public static void validateCartBounds(int totalLines, int totalUnits, int maxLines, int maxUnits) {
        if (totalLines > maxLines) {
            throw CommerceOsException.of(
                    ApiErrorCode.CONFLICT, "Cart cannot exceed " + maxLines + " distinct configured lines.");
        }
        if (totalUnits > maxUnits) {
            throw CommerceOsException.of(ApiErrorCode.CONFLICT, "Cart cannot exceed " + maxUnits + " total units.");
        }
    }
}
