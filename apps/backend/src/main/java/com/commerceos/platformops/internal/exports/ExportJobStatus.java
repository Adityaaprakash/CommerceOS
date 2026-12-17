package com.commerceos.platformops.internal.exports;

import java.util.Locale;

/**
 * Durable lifecycle states for {@code public.export_jobs}.
 */
public enum ExportJobStatus {
    PENDING,
    PROCESSING,
    RETRY_PENDING,
    READY,
    FAILED,
    EXPIRED;

    public boolean isTerminal() {
        return this == READY || this == FAILED || this == EXPIRED;
    }

    public static ExportJobStatus fromParam(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Export status must not be blank.");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (ExportJobStatus status : values()) {
            if (status.name().equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("Unsupported export status '" + raw.trim() + "'.");
    }
}
