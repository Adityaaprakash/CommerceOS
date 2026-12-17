package com.commerceos.platformops.internal.exports;

import java.util.Locale;

/**
 * Authoritative merchant CSV export categories specified in {@code FEATURE_SPECIFICATION.md}
 * ({@code ME-12}: formula-safe sales, inventory, and tax CSV exports).
 */
public enum ExportJobType {
    SALES(true, "sales"),
    INVENTORY(false, "inventory"),
    TAX(true, "tax");

    private final boolean requiresDateRange;
    private final String fileSlug;

    ExportJobType(boolean requiresDateRange, String fileSlug) {
        this.requiresDateRange = requiresDateRange;
        this.fileSlug = fileSlug;
    }

    public boolean requiresDateRange() {
        return requiresDateRange;
    }

    public String fileSlug() {
        return fileSlug;
    }

    public static ExportJobType fromParam(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Export type is required; supported types: SALES, INVENTORY, TAX.");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (ExportJobType candidate : values()) {
            if (candidate.name().equals(normalized)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException(
                "Unsupported export type '" + raw.trim() + "'; supported types: SALES, INVENTORY, TAX.");
    }
}
