package com.commerceos.platformops.application;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Exhaustive bounded scopes for temporary dual-control platform support grants.
 * Wildcard scopes ({@code *}, {@code ALL}) are strictly rejected.
 */
public enum SupportScope {
    SUPPORT_TENANT_READ,
    SUPPORT_ORDER_INSPECT,
    SUPPORT_OUTBOX_REPLAY,
    SUPPORT_WEBHOOK_INSPECT,
    SUPPORT_AUDIT_READ,
    SUPPORT_DOMAIN_DIAGNOSE;

    public static Set<SupportScope> parseAndValidateScopes(List<String> rawScopes) {
        if (rawScopes == null || rawScopes.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_SUPPORT_SCOPE,
                    "At least one explicit support scope is required.",
                    List.of(new FieldViolation("/scopes", "At least one scope is required", "REQUIRED")));
        }
        EnumSet<SupportScope> result = EnumSet.noneOf(SupportScope.class);
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < rawScopes.size(); i++) {
            String raw = rawScopes.get(i);
            String pointer = "/scopes/" + i;
            if (raw == null || raw.isBlank()) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_SUPPORT_SCOPE,
                        "Support scope must not be blank.",
                        List.of(new FieldViolation(pointer, "Scope must not be blank", "INVALID_SUPPORT_SCOPE")));
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            if ("*".equals(normalized) || "ALL".equals(normalized)) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_SUPPORT_SCOPE,
                        "Wildcard support scopes are strictly prohibited.",
                        List.of(new FieldViolation(pointer, "Wildcard scope is prohibited", "WILDCARD_PROHIBITED")));
            }
            if (!seen.add(normalized)) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_SUPPORT_SCOPE,
                        "Duplicate support scope is invalid.",
                        List.of(new FieldViolation(pointer, "Duplicate scope: " + normalized, "DUPLICATE")));
            }
            try {
                result.add(SupportScope.valueOf(normalized));
            } catch (IllegalArgumentException ex) {
                throw CommerceOsException.of(
                        ApiErrorCode.INVALID_SUPPORT_SCOPE,
                        "Unknown support scope: " + normalized,
                        List.of(new FieldViolation(pointer, "Unknown scope: " + normalized, "INVALID_SUPPORT_SCOPE")));
            }
        }
        return Collections.unmodifiableSet(result);
    }

    public static List<String> toCanonicalSortedNames(Set<SupportScope> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return List.of();
        }
        List<String> names = new ArrayList<>(scopes.size());
        for (SupportScope scope : scopes) {
            names.add(scope.name());
        }
        Collections.sort(names);
        return Collections.unmodifiableList(names);
    }
}
