package com.commerceos.platformops.internal.analytics;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * Supported analytics rollup and reporting timezones ({@code BR-DATA-03}: UTC storage with
 * explicit {@code UTC} and {@code Asia/Kolkata} merchant reporting rollups).
 */
public enum AnalyticsTimezone {
    UTC("UTC", ZoneOffset.UTC),
    ASIA_KOLKATA("Asia/Kolkata", ZoneId.of("Asia/Kolkata"));

    private final String zoneName;
    private final ZoneId zoneId;

    AnalyticsTimezone(String zoneName, ZoneId zoneId) {
        this.zoneName = zoneName;
        this.zoneId = zoneId;
    }

    public String zoneName() {
        return zoneName;
    }

    public ZoneId zoneId() {
        return zoneId;
    }

    public LocalDate dayOf(Instant instant) {
        Objects.requireNonNull(instant, "instant must not be null");
        return instant.atZone(zoneId).toLocalDate();
    }

    public Instant dayStartUtc(LocalDate metricDay) {
        Objects.requireNonNull(metricDay, "metricDay must not be null");
        return metricDay.atStartOfDay(zoneId).toInstant();
    }

    public Instant nextDayStartUtc(LocalDate metricDay) {
        Objects.requireNonNull(metricDay, "metricDay must not be null");
        return metricDay.plusDays(1).atStartOfDay(zoneId).toInstant();
    }

    public static AnalyticsTimezone fromZoneName(String raw) {
        if (raw == null || raw.isBlank()) {
            return UTC;
        }
        String normalized = raw.trim();
        if ("UTC".equalsIgnoreCase(normalized)) {
            return UTC;
        }
        if ("Asia/Kolkata".equalsIgnoreCase(normalized)) {
            return ASIA_KOLKATA;
        }
        throw CommerceOsException.of(
                ApiErrorCode.VALIDATION_FAILED,
                "Unsupported analytics timezone; allowed values are UTC and Asia/Kolkata.");
    }
}
