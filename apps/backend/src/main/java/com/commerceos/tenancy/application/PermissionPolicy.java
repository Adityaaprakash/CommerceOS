package com.commerceos.tenancy.application;

import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.tenancy.application.MembershipModels.MembershipStatus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Authoritative deny-by-default RBAC permission evaluation and role-dependent mandatory MFA policy
 * implementing FEATURE_SPECIFICATION.md Section 5, SECURITY_ARCHITECTURE.md Section 3, and ADR-007.
 */
public final class PermissionPolicy {

    private static final Map<SystemRole, Set<WorkspacePermission>> BASELINE_MATRIX = buildBaselineMatrix();

    private PermissionPolicy() {}

    public static Set<WorkspacePermission> baselinePermissions(SystemRole role) {
        Objects.requireNonNull(role, "role must not be null");
        return BASELINE_MATRIX.get(role);
    }

    public static Set<WorkspacePermission> parseAndValidateExtraPermissions(
            SystemRole role, List<String> rawExtraPermissions) {
        Objects.requireNonNull(role, "role must not be null");
        if (rawExtraPermissions == null || rawExtraPermissions.isEmpty()) {
            return Collections.emptySet();
        }
        if (role != SystemRole.MANAGER) {
            throw CommerceOsException.validationFailed(
                    "Extra permissions may only be assigned to MANAGER memberships.",
                    List.of(new FieldViolation(
                            "/extraPermissions",
                            "Extra permissions are prohibited for role " + role.name(),
                            "ROLE_EXTRA_PERMISSIONS_PROHIBITED")));
        }

        EnumSet<WorkspacePermission> validated = EnumSet.noneOf(WorkspacePermission.class);
        Set<String> seenTokens = new LinkedHashSet<>();
        for (int i = 0; i < rawExtraPermissions.size(); i++) {
            String raw = rawExtraPermissions.get(i);
            String pointer = "/extraPermissions/" + i;
            if (raw == null || raw.isBlank()) {
                throw CommerceOsException.validationFailed(
                        "Blank extra permission entry is invalid.",
                        List.of(new FieldViolation(pointer, "Permission must not be blank", "INVALID_PERMISSION")));
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            if (!seenTokens.add(normalized)) {
                throw CommerceOsException.validationFailed(
                        "Duplicate extra permission is invalid.",
                        List.of(new FieldViolation(pointer, "Duplicate permission: " + normalized, "DUPLICATE")));
            }
            final WorkspacePermission perm;
            try {
                perm = WorkspacePermission.valueOf(normalized);
            } catch (IllegalArgumentException ex) {
                throw CommerceOsException.validationFailed(
                        "Unknown workspace permission.",
                        List.of(new FieldViolation(
                                pointer, "Unknown permission: " + normalized, "UNKNOWN_PERMISSION")));
            }
            if (!WorkspacePermission.GRANTABLE_EXTRA_PERMISSIONS.contains(perm)) {
                throw CommerceOsException.validationFailed(
                        "Permission cannot be granted as an extra override.",
                        List.of(new FieldViolation(
                                pointer, "Permission not grantable: " + perm.name(), "PERMISSION_NOT_GRANTABLE")));
            }
            validated.add(perm);
        }
        return Collections.unmodifiableSet(validated);
    }

    public static List<String> toCanonicalSortedNames(Set<WorkspacePermission> extraPermissions) {
        if (extraPermissions == null || extraPermissions.isEmpty()) {
            return List.of();
        }
        List<String> names = new ArrayList<>(extraPermissions.size());
        for (WorkspacePermission perm : extraPermissions) {
            names.add(perm.name());
        }
        Collections.sort(names);
        return Collections.unmodifiableList(names);
    }

    public static Set<WorkspacePermission> parsePersistedExtraPermissions(
            SystemRole role, List<String> persistedNames) {
        if (persistedNames == null || persistedNames.isEmpty()) {
            return Collections.emptySet();
        }
        if (role != SystemRole.MANAGER) {
            throw new IllegalStateException("Corrupted persisted extra_permissions for non-MANAGER role " + role);
        }
        EnumSet<WorkspacePermission> result = EnumSet.noneOf(WorkspacePermission.class);
        for (String name : persistedNames) {
            WorkspacePermission perm = WorkspacePermission.valueOf(name);
            if (!WorkspacePermission.GRANTABLE_EXTRA_PERMISSIONS.contains(perm)) {
                throw new IllegalStateException("Corrupted non-grantable persisted extra_permission " + name);
            }
            result.add(perm);
        }
        return Collections.unmodifiableSet(result);
    }

    public static Set<WorkspacePermission> evaluateEffectivePermissions(
            MembershipStatus status, SystemRole role, Set<WorkspacePermission> extraPermissions) {
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(role, "role must not be null");
        if (status != MembershipStatus.ACTIVE) {
            return Collections.emptySet();
        }
        EnumSet<WorkspacePermission> effective = EnumSet.copyOf(baselinePermissions(role));
        if (extraPermissions != null && !extraPermissions.isEmpty()) {
            if (role != SystemRole.MANAGER) {
                throw CommerceOsException.validationFailed(
                        "Extra permissions are prohibited for non-MANAGER roles.",
                        List.of(new FieldViolation(
                                "/extraPermissions", "Not permitted for role", "ROLE_EXTRA_PERMISSIONS_PROHIBITED")));
            }
            for (WorkspacePermission perm : extraPermissions) {
                if (!WorkspacePermission.GRANTABLE_EXTRA_PERMISSIONS.contains(perm)) {
                    throw CommerceOsException.validationFailed(
                            "Invalid extra permission override.",
                            List.of(new FieldViolation(
                                    "/extraPermissions", "Permission not grantable", "PERMISSION_NOT_GRANTABLE")));
                }
                effective.add(perm);
            }
        }
        return Collections.unmodifiableSet(effective);
    }

    public static boolean hasPermission(
            MembershipStatus status,
            SystemRole role,
            Set<WorkspacePermission> extraPermissions,
            WorkspacePermission required) {
        Objects.requireNonNull(required, "required permission must not be null");
        return evaluateEffectivePermissions(status, role, extraPermissions).contains(required);
    }

    public static boolean isMfaMandatory(SystemRole role, Set<WorkspacePermission> extraPermissions) {
        Objects.requireNonNull(role, "role must not be null");
        if (role == SystemRole.OWNER || role == SystemRole.FINANCE) {
            return true;
        }
        if (role == SystemRole.MANAGER && extraPermissions != null) {
            return extraPermissions.contains(WorkspacePermission.REFUND_INITIATE)
                    || extraPermissions.contains(WorkspacePermission.FINANCE_EXPORT);
        }
        return false;
    }

    private static Map<SystemRole, Set<WorkspacePermission>> buildBaselineMatrix() {
        EnumMap<SystemRole, Set<WorkspacePermission>> matrix = new EnumMap<>(SystemRole.class);
        matrix.put(SystemRole.OWNER, Collections.unmodifiableSet(EnumSet.allOf(WorkspacePermission.class)));
        matrix.put(
                SystemRole.MANAGER,
                Collections.unmodifiableSet(EnumSet.of(
                        WorkspacePermission.CATALOG_READ,
                        WorkspacePermission.CATALOG_WRITE,
                        WorkspacePermission.INVENTORY_MANAGE,
                        WorkspacePermission.INVENTORY_FULFILMENT_ADJUST,
                        WorkspacePermission.CUSTOMER_VIEW,
                        WorkspacePermission.PRIVACY_MANAGE,
                        WorkspacePermission.COUPON_MANAGE,
                        WorkspacePermission.ORDER_VIEW,
                        WorkspacePermission.ORDER_FULFILMENT_VIEW,
                        WorkspacePermission.ORDER_FULFIL_SHIP,
                        WorkspacePermission.ORDER_CANCEL_APPROVE,
                        WorkspacePermission.AUDIT_VIEW_SCOPED)));
        matrix.put(
                SystemRole.CATALOG,
                Collections.unmodifiableSet(
                        EnumSet.of(WorkspacePermission.CATALOG_READ, WorkspacePermission.CATALOG_WRITE)));
        matrix.put(
                SystemRole.FULFILMENT,
                Collections.unmodifiableSet(EnumSet.of(
                        WorkspacePermission.CATALOG_READ,
                        WorkspacePermission.INVENTORY_FULFILMENT_ADJUST,
                        WorkspacePermission.ORDER_FULFILMENT_VIEW,
                        WorkspacePermission.ORDER_FULFIL_SHIP)));
        matrix.put(
                SystemRole.FINANCE,
                Collections.unmodifiableSet(EnumSet.of(
                        WorkspacePermission.CATALOG_READ,
                        WorkspacePermission.ORDER_VIEW,
                        WorkspacePermission.ORDER_FULFILMENT_VIEW,
                        WorkspacePermission.REFUND_INITIATE,
                        WorkspacePermission.FINANCE_EXPORT,
                        WorkspacePermission.AUDIT_VIEW_SCOPED)));
        return Collections.unmodifiableMap(matrix);
    }
}
