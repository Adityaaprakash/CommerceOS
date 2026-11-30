package com.commerceos.tenancy.application;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.util.List;
import java.util.Locale;

/**
 * Fixed v1 merchant workspace roles per ADR-007 and FEATURE_SPECIFICATION.md Section 5.
 */
public enum SystemRole {
    OWNER,
    MANAGER,
    CATALOG,
    FULFILMENT,
    FINANCE;

    public static SystemRole parseStrict(String raw) {
        if (raw == null || raw.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "SystemRole is required.", List.of(new FieldViolation("/systemRole", "Required", "REQUIRED")));
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        try {
            return SystemRole.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.validationFailed(
                    "Unknown system role.", List.of(new FieldViolation("/systemRole", "Unsupported role", "INVALID")));
        }
    }
}
