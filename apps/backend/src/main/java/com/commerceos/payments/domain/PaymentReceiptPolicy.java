package com.commerceos.payments.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Generates deterministic, PII-free Razorpay-compatible receipt / {@code local_operation_key} values
 * strictly bounded to 40 ASCII characters ({@code rcp_<36-hex>}).
 */
public final class PaymentReceiptPolicy {

    public static final int MAX_RAZORPAY_RECEIPT_LENGTH = 40;
    private static final String PREFIX = "rcp_";

    private PaymentReceiptPolicy() {}

    public static String deriveLocalOperationKey(UUID tenantId, UUID orderId, int attemptNumber) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(orderId, "orderId must not be null");
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be >= 1");
        }
        String input = "commerceos-pay-rcp-v1|" + tenantId + "|" + orderId + "|" + attemptNumber;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest);
            String receipt = PREFIX + hex.substring(0, MAX_RAZORPAY_RECEIPT_LENGTH - PREFIX.length());
            if (receipt.length() != MAX_RAZORPAY_RECEIPT_LENGTH) {
                throw new IllegalStateException("Receipt length mismatch");
            }
            return receipt;
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
