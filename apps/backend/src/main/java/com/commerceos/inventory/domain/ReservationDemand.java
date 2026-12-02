package com.commerceos.inventory.domain;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Pure domain demand aggregation, checked integer arithmetic, canonical idempotency request
 * hashing, and deterministic stock movement operation-key derivation.
 */
public final class ReservationDemand {

    public static final int MAX_DEMAND_ITEMS = 100;
    public static final int MAX_LINE_QUANTITY = 1_000_000;

    private ReservationDemand() {}

    public record RawInventoryDemand(
            UUID inventoryId, UUID variantId, int quantity, UUID orderItemId, UUID orderItemAddonId) {}

    public record AggregatedDemandItem(
            UUID inventoryId, UUID variantId, int totalQuantity, UUID orderItemId, UUID orderItemAddonId) {}

    public record CanonicalDirectLine(
            UUID variantId, UUID effectiveLocationId, int quantity, UUID orderItemId, UUID orderItemAddonId) {}

    public record CanonicalAddonSelection(UUID addonId, String inputValue) {}

    public record CanonicalConfiguredLine(
            UUID productId,
            UUID variantId,
            UUID effectiveLocationId,
            int quantity,
            boolean requirePublishedProduct,
            UUID orderItemId,
            List<CanonicalAddonSelection> selections) {}

    public static int multiplyQuantitySafely(int lineQuantity, int perUnitComponentQuantity, String pointer) {
        if (lineQuantity <= 0 || perUnitComponentQuantity <= 0) {
            throw CommerceOsException.validationFailed(
                    "Reservation demand quantity must be positive.",
                    List.of(new FieldViolation(pointer, "Quantity must be >= 1.", "OUT_OF_RANGE")));
        }
        try {
            return Math.multiplyExact(lineQuantity, perUnitComponentQuantity);
        } catch (ArithmeticException ex) {
            throw CommerceOsException.validationFailed(
                    "Reservation component quantity overflows 32-bit integer bounds.",
                    List.of(new FieldViolation(pointer, "Component quantity overflow.", "STOCK_OVERFLOW")));
        }
    }

    public static List<AggregatedDemandItem> aggregate(List<RawInventoryDemand> rawDemands) {
        if (rawDemands == null || rawDemands.isEmpty()) {
            throw CommerceOsException.validationFailed(
                    "At least one stock reservation demand line is required.",
                    List.of(new FieldViolation("/demands", "Reservation demand list cannot be empty.", "REQUIRED")));
        }
        if (rawDemands.size() > MAX_DEMAND_ITEMS) {
            throw CommerceOsException.validationFailed(
                    "Reservation request exceeds maximum allowed lines.",
                    List.of(new FieldViolation(
                            "/demands", "At most " + MAX_DEMAND_ITEMS + " demand entries are allowed.", "MAX_ITEMS")));
        }

        Map<UUID, AggregatedDemandItem> byInventory = new LinkedHashMap<>();
        List<FieldViolation> violations = new ArrayList<>();
        for (int i = 0; i < rawDemands.size(); i++) {
            mergeDemandEntry(byInventory, rawDemands.get(i), "/demands/" + i, violations);
        }
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid stock reservation demand.", violations);
        }
        return byInventory.values().stream()
                .sorted(Comparator.comparing(a -> a.inventoryId().toString()))
                .toList();
    }

    private static void mergeDemandEntry(
            Map<UUID, AggregatedDemandItem> byInventory,
            RawInventoryDemand entry,
            String ptr,
            List<FieldViolation> violations) {
        if (!isValidDemandEntry(entry, ptr, violations)) {
            return;
        }
        AggregatedDemandItem existing = byInventory.get(entry.inventoryId());
        if (existing == null) {
            if (entry.quantity() > MAX_LINE_QUANTITY) {
                violations.add(new FieldViolation(
                        ptr + "/quantity", "Quantity exceeds single-request bound.", "OUT_OF_RANGE"));
                return;
            }
            byInventory.put(
                    entry.inventoryId(),
                    new AggregatedDemandItem(
                            entry.inventoryId(),
                            entry.variantId(),
                            entry.quantity(),
                            entry.orderItemId(),
                            entry.orderItemAddonId()));
            return;
        }
        int combined = checkedAddQuantity(existing.totalQuantity(), entry.quantity(), ptr + "/quantity");
        byInventory.put(
                entry.inventoryId(),
                new AggregatedDemandItem(
                        existing.inventoryId(),
                        existing.variantId() != null ? existing.variantId() : entry.variantId(),
                        combined,
                        Objects.equals(existing.orderItemId(), entry.orderItemId()) ? existing.orderItemId() : null,
                        Objects.equals(existing.orderItemAddonId(), entry.orderItemAddonId())
                                ? existing.orderItemAddonId()
                                : null));
    }

    private static boolean isValidDemandEntry(RawInventoryDemand entry, String ptr, List<FieldViolation> violations) {
        if (entry == null || entry.inventoryId() == null) {
            violations.add(new FieldViolation(ptr + "/inventoryId", "Inventory ID is required.", "REQUIRED"));
            return false;
        }
        if (entry.quantity() <= 0) {
            violations.add(new FieldViolation(ptr + "/quantity", "Quantity must be >= 1.", "OUT_OF_RANGE"));
            return false;
        }
        if (entry.orderItemAddonId() != null && entry.orderItemId() == null) {
            violations.add(new FieldViolation(
                    ptr + "/orderItemId",
                    "orderItemId is required when orderItemAddonId is supplied.",
                    "INVALID_CORRELATION"));
            return false;
        }
        return true;
    }

    public static String computeCanonicalRequestHash(UUID orderId, List<AggregatedDemandItem> aggregated) {
        Map<String, Integer> sortedQuantities = new TreeMap<>();
        for (AggregatedDemandItem item : aggregated) {
            sortedQuantities.put(item.inventoryId().toString(), item.totalQuantity());
        }
        StringBuilder canonical = new StringBuilder();
        appendLengthPrefixed(canonical, orderId == null ? "" : orderId.toString());
        appendLengthPrefixed(canonical, Integer.toString(sortedQuantities.size()));
        sortedQuantities.forEach((invId, qty) -> {
            appendLengthPrefixed(canonical, invId);
            appendLengthPrefixed(canonical, Integer.toString(qty));
        });
        return sha256Hex(canonical.toString());
    }

    /**
     * Computes an immutable SHA-256 request hash strictly from canonicalized command inputs so
     * idempotent replays remain stable across subsequent product archival, variant/add-on edits,
     * active stock location swaps, or tenant TTL updates.
     */
    public static String computeCanonicalCommandHash(
            UUID orderId, List<CanonicalDirectLine> directLines, List<CanonicalConfiguredLine> configuredLines) {
        List<String> encodedDirect = new ArrayList<>(directLines == null ? 0 : directLines.size());
        if (directLines != null) {
            for (CanonicalDirectLine line : directLines) {
                encodedDirect.add(encodeDirectLine(line));
            }
        }
        encodedDirect.sort(String::compareTo);

        List<String> encodedConfigured = new ArrayList<>(configuredLines == null ? 0 : configuredLines.size());
        if (configuredLines != null) {
            for (CanonicalConfiguredLine cfg : configuredLines) {
                encodedConfigured.add(encodeConfiguredLine(cfg));
            }
        }
        encodedConfigured.sort(String::compareTo);

        StringBuilder canonical = new StringBuilder();
        appendLengthPrefixed(canonical, "v2");
        appendLengthPrefixed(canonical, uuidOrEmpty(orderId));
        appendLengthPrefixed(canonical, Integer.toString(encodedDirect.size()));
        for (String line : encodedDirect) {
            appendLengthPrefixed(canonical, line);
        }
        appendLengthPrefixed(canonical, Integer.toString(encodedConfigured.size()));
        for (String line : encodedConfigured) {
            appendLengthPrefixed(canonical, line);
        }
        return sha256Hex(canonical.toString());
    }

    private static String encodeDirectLine(CanonicalDirectLine line) {
        StringBuilder sb = new StringBuilder();
        appendLengthPrefixed(sb, uuidOrEmpty(line.variantId()));
        appendLengthPrefixed(sb, uuidOrEmpty(line.effectiveLocationId()));
        appendLengthPrefixed(sb, Integer.toString(line.quantity()));
        appendLengthPrefixed(sb, uuidOrEmpty(line.orderItemId()));
        appendLengthPrefixed(sb, uuidOrEmpty(line.orderItemAddonId()));
        return sb.toString();
    }

    private static String encodeConfiguredLine(CanonicalConfiguredLine cfg) {
        List<String> sortedSelections =
                new ArrayList<>(cfg.selections() == null ? 0 : cfg.selections().size());
        if (cfg.selections() != null) {
            for (CanonicalAddonSelection sel : cfg.selections()) {
                String normVal = sel.inputValue() == null
                        ? ""
                        : Normalizer.normalize(sel.inputValue().trim(), Normalizer.Form.NFC);
                StringBuilder selBuf = new StringBuilder();
                appendLengthPrefixed(selBuf, uuidOrEmpty(sel.addonId()));
                appendLengthPrefixed(selBuf, normVal);
                sortedSelections.add(selBuf.toString());
            }
        }
        sortedSelections.sort(String::compareTo);

        StringBuilder sb = new StringBuilder();
        appendLengthPrefixed(sb, uuidOrEmpty(cfg.productId()));
        appendLengthPrefixed(sb, uuidOrEmpty(cfg.variantId()));
        appendLengthPrefixed(sb, uuidOrEmpty(cfg.effectiveLocationId()));
        appendLengthPrefixed(sb, Integer.toString(cfg.quantity()));
        appendLengthPrefixed(sb, Boolean.toString(cfg.requirePublishedProduct()));
        appendLengthPrefixed(sb, uuidOrEmpty(cfg.orderItemId()));
        appendLengthPrefixed(sb, Integer.toString(sortedSelections.size()));
        for (String sel : sortedSelections) {
            appendLengthPrefixed(sb, sel);
        }
        return sb.toString();
    }

    private static String uuidOrEmpty(UUID id) {
        return id == null ? "" : id.toString();
    }

    public static String deriveLineOperationKey(UUID reservationId, UUID inventoryId) {
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        Objects.requireNonNull(inventoryId, "inventoryId must not be null");
        return reservationId + ":" + inventoryId;
    }

    public static String deriveMovementOperationKey(UUID reservationId, UUID inventoryId, String actionTag) {
        Objects.requireNonNull(reservationId, "reservationId must not be null");
        Objects.requireNonNull(inventoryId, "inventoryId must not be null");
        if (actionTag == null || actionTag.isBlank()) {
            throw new IllegalArgumentException("actionTag must not be blank");
        }
        return "resv:" + reservationId + ":" + inventoryId + ":" + actionTag.trim();
    }

    private static int checkedAddQuantity(int left, int right, String pointer) {
        try {
            int sum = Math.addExact(left, right);
            if (sum > MAX_LINE_QUANTITY) {
                throw CommerceOsException.validationFailed(
                        "Aggregated stock demand exceeds allowed maximum.",
                        List.of(new FieldViolation(pointer, "Aggregated quantity exceeds limit.", "OUT_OF_RANGE")));
            }
            return sum;
        } catch (ArithmeticException ex) {
            throw CommerceOsException.validationFailed(
                    "Aggregated stock demand overflows 32-bit integer bounds.",
                    List.of(new FieldViolation(pointer, "Aggregated quantity overflow.", "STOCK_OVERFLOW")));
        }
    }

    private static void appendLengthPrefixed(StringBuilder out, String value) {
        out.append(value.length()).append(':').append(value).append('|');
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
