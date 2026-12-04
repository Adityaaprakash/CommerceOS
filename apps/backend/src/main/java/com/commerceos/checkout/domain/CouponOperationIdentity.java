package com.commerceos.checkout.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Deterministic SHA-256 request canonicalization and customer-key derivation for idempotent coupon
 * reservations without exposing raw customer identifiers in counters or logs.
 */
public final class CouponOperationIdentity {

    private static final HexFormat HEX = HexFormat.of();

    private CouponOperationIdentity() {}

    public record CanonicalAddonFingerprint(UUID addonId, String value) {}

    public record CanonicalLineFingerprint(
            String lineId,
            UUID productId,
            UUID variantId,
            int quantity,
            long lineDiscountPaise,
            List<CanonicalAddonFingerprint> addons) {

        public CanonicalLineFingerprint {
            addons = addons == null ? List.of() : List.copyOf(addons);
        }

        public CanonicalLineFingerprint(
                String lineId, UUID productId, UUID variantId, int quantity, long lineDiscountPaise) {
            this(lineId, productId, variantId, quantity, lineDiscountPaise, List.of());
        }
    }

    public static String verifiedCustomerKey(UUID customerId) {
        Objects.requireNonNull(customerId, "customerId must not be null");
        return "cust:" + customerId;
    }

    public static String computeReservationRequestHash(
            UUID tenantId, String normalizedCode, UUID customerId, UUID orderId, List<CanonicalLineFingerprint> lines) {
        return sha256Hex(canonicalReservationPayload(
                tenantId, normalizedCode, customerId, null, orderId, null, null, null, lines));
    }

    public static String canonicalReservationPayload(
            UUID tenantId,
            String normalizedCode,
            UUID customerId,
            String ownerScope,
            UUID orderId,
            String pricingMode,
            UUID destinationAddressId,
            String destinationStateCode,
            List<CanonicalLineFingerprint> lines) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(normalizedCode, "normalizedCode must not be null");
        StringBuilder sb = new StringBuilder(320);
        sb.append("coupon-reserve|t:")
                .append(tenantId)
                .append("|code:")
                .append(normalizedCode.length())
                .append(':')
                .append(normalizedCode)
                .append("|cust:")
                .append(customerId == null ? "guest" : customerId.toString())
                .append("|own:")
                .append(ownerScope == null ? "" : ownerScope.length() + ":" + ownerScope)
                .append("|ord:")
                .append(orderId == null ? "none" : orderId.toString())
                .append("|mode:")
                .append(pricingMode == null ? "" : pricingMode)
                .append("|daddr:")
                .append(destinationAddressId == null ? "none" : destinationAddressId.toString())
                .append("|dstate:")
                .append(destinationStateCode == null ? "" : destinationStateCode.trim());
        if (lines != null) {
            List<CanonicalLineFingerprint> sorted = lines.stream()
                    .sorted(Comparator.comparing(CanonicalLineFingerprint::lineId))
                    .toList();
            for (CanonicalLineFingerprint line : sorted) {
                appendCanonicalLine(sb, line);
            }
        }
        return sb.toString();
    }

    private static void appendCanonicalLine(StringBuilder sb, CanonicalLineFingerprint line) {
        sb.append("|l:")
                .append(line.lineId().length())
                .append(':')
                .append(line.lineId())
                .append(',')
                .append(line.productId())
                .append(',')
                .append(line.variantId())
                .append(',')
                .append(line.quantity())
                .append(',')
                .append(line.lineDiscountPaise());
        List<CanonicalAddonFingerprint> sortedAddons = line.addons().stream()
                .sorted(Comparator.comparing(a -> a.addonId().toString() + ":" + (a.value() == null ? "" : a.value())))
                .toList();
        for (CanonicalAddonFingerprint addon : sortedAddons) {
            String val = addon.value() == null ? "" : addon.value();
            sb.append("|a:")
                    .append(addon.addonId())
                    .append(',')
                    .append(val.length())
                    .append(':')
                    .append(val);
        }
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
