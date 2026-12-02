package com.commerceos.inventory.domain;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Pure domain validation, delta derivation, overflow defense, and canonical SHA-256 request
 * fingerprinting for manual inventory adjustments per BR-INV-06.
 */
public final class InventoryAdjustmentPolicy {

    private InventoryAdjustmentPolicy() {}

    public record ValidatedAdjustment(
            UUID inventoryId,
            InventoryAdjustmentReason reasonCode,
            InventoryAdjustmentBucket targetBucket,
            StockMovementDelta delta,
            String reason,
            String operationKey,
            String canonicalRequestHash) {}

    public static ValidatedAdjustment validateAndBuild(
            UUID inventoryId,
            InventoryAdjustmentReason reasonCode,
            Integer quantityDelta,
            InventoryAdjustmentBucket bucket,
            String reason,
            String operationKey) {
        List<FieldViolation> violations = new ArrayList<>();
        if (inventoryId == null) {
            violations.add(new FieldViolation("/inventoryId", "Inventory ID is required.", "REQUIRED"));
        }
        if (reasonCode == null) {
            violations.add(new FieldViolation("/reasonCode", "Adjustment reasonCode is required.", "REQUIRED"));
        }
        if (quantityDelta == null) {
            violations.add(new FieldViolation("/quantityDelta", "Quantity delta is required.", "REQUIRED"));
        } else if (quantityDelta == 0) {
            violations.add(
                    new FieldViolation("/quantityDelta", "Quantity delta must be non-zero.", "NON_ZERO_REQUIRED"));
        }
        String cleanReason = InventoryInputPolicy.normalizeScalar(
                reason, "/reason", "Reason", InventoryInputPolicy.MAX_REASON, true, violations);
        String cleanOperationKey = InventoryInputPolicy.normalizeScalar(
                operationKey,
                "/operationKey",
                "Operation key",
                InventoryInputPolicy.MAX_OPERATION_KEY,
                true,
                violations);

        InventoryAdjustmentBucket effectiveBucket = bucket == null ? InventoryAdjustmentBucket.ON_HAND : bucket;
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid inventory adjustment request.", violations);
        }

        StockMovementDelta delta = deriveDelta(reasonCode, quantityDelta, effectiveBucket, violations);
        if (!violations.isEmpty()) {
            throw CommerceOsException.validationFailed("Invalid inventory adjustment request.", violations);
        }

        String hash = computeCanonicalHash(
                inventoryId, reasonCode, effectiveBucket, delta.deltaOnHand(), delta.deltaQuarantine(), cleanReason);
        return new ValidatedAdjustment(
                inventoryId, reasonCode, effectiveBucket, delta, cleanReason, cleanOperationKey, hash);
    }

    private static StockMovementDelta deriveDelta(
            InventoryAdjustmentReason reasonCode,
            int quantityDelta,
            InventoryAdjustmentBucket bucket,
            List<FieldViolation> violations) {
        return switch (reasonCode) {
            case RESTOCK -> {
                if (bucket != InventoryAdjustmentBucket.ON_HAND) {
                    violations.add(new FieldViolation(
                            "/bucket", "RESTOCK only targets ON_HAND sellable stock.", "INVALID_BUCKET"));
                }
                if (quantityDelta <= 0) {
                    violations.add(new FieldViolation(
                            "/quantityDelta", "RESTOCK requires a positive quantityDelta.", "POSITIVE_REQUIRED"));
                }
                yield new StockMovementDelta(quantityDelta, 0, 0, 0);
            }
            case COUNT_CORRECTION -> {
                if (bucket != InventoryAdjustmentBucket.ON_HAND) {
                    violations.add(new FieldViolation(
                            "/bucket", "COUNT_CORRECTION only targets ON_HAND sellable stock.", "INVALID_BUCKET"));
                }
                yield new StockMovementDelta(quantityDelta, 0, 0, 0);
            }
            case DAMAGE_WRITE_OFF -> {
                if (quantityDelta >= 0) {
                    violations.add(new FieldViolation(
                            "/quantityDelta",
                            "DAMAGE_WRITE_OFF requires a negative quantityDelta.",
                            "NEGATIVE_REQUIRED"));
                }
                yield bucket == InventoryAdjustmentBucket.QUARANTINE
                        ? new StockMovementDelta(0, 0, 0, quantityDelta)
                        : new StockMovementDelta(quantityDelta, 0, 0, 0);
            }
            case QUARANTINE_MOVE -> {
                if (bucket != InventoryAdjustmentBucket.ON_HAND) {
                    violations.add(new FieldViolation(
                            "/bucket",
                            "QUARANTINE_MOVE transfers between ON_HAND and QUARANTINE via signed quantityDelta; omit bucket or use ON_HAND.",
                            "INVALID_BUCKET"));
                }
                try {
                    int quarantineDelta = Math.negateExact(quantityDelta);
                    yield new StockMovementDelta(quantityDelta, 0, 0, quarantineDelta);
                } catch (ArithmeticException ex) {
                    violations.add(new FieldViolation(
                            "/quantityDelta",
                            "Quantity delta is outside valid integer transfer bounds.",
                            "STOCK_OVERFLOW"));
                    yield StockMovementDelta.zero();
                }
            }
        };
    }

    private static String computeCanonicalHash(
            UUID inventoryId,
            InventoryAdjustmentReason reasonCode,
            InventoryAdjustmentBucket bucket,
            int deltaOnHand,
            int deltaQuarantine,
            String reason) {
        String canonical = inventoryId
                + "|"
                + reasonCode.name()
                + "|"
                + bucket.name()
                + "|"
                + deltaOnHand
                + "|"
                + deltaQuarantine
                + "|"
                + reason;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 MessageDigest unavailable", ex);
        }
    }
}
