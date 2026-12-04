package com.commerceos.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.tenancy.application.MembershipModels.MembershipStatus;
import com.commerceos.tenancy.application.PermissionPolicy;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class RbacPermissionMatrixUnitTests {

    private static final Map<SystemRole, Set<WorkspacePermission>> EXPECTED_MATRIX = expectedSection5Matrix();

    static Stream<Arguments> rolePermissionCombinations() {
        Stream.Builder<Arguments> builder = Stream.builder();
        for (SystemRole role : SystemRole.values()) {
            Set<WorkspacePermission> expectedForRole = EXPECTED_MATRIX.get(role);
            for (WorkspacePermission permission : WorkspacePermission.values()) {
                builder.add(Arguments.of(role, permission, expectedForRole.contains(permission)));
            }
        }
        return builder.build();
    }

    @ParameterizedTest(name = "{0} -> {1} = {2}")
    @MethodSource("rolePermissionCombinations")
    void baselineRolePermissionMatrixMatchesSpecificationSection5(
            SystemRole role, WorkspacePermission permission, boolean expectedAllowed) {
        assertThat(PermissionPolicy.hasPermission(MembershipStatus.ACTIVE, role, Set.of(), permission))
                .isEqualTo(expectedAllowed);
        assertThat(PermissionPolicy.hasPermission(MembershipStatus.SUSPENDED, role, Set.of(), permission))
                .isFalse();
        assertThat(PermissionPolicy.hasPermission(MembershipStatus.REVOKED, role, Set.of(), permission))
                .isFalse();
    }

    @Test
    void managerAllowsOnlyThreeSpecificExtraPermissionsAndRejectsAllOthers() {
        Set<WorkspacePermission> parsed = PermissionPolicy.parseAndValidateExtraPermissions(
                SystemRole.MANAGER, List.of("THEME_PUBLISH", "refund_initiate", "finance_export"));
        assertThat(parsed)
                .containsExactlyInAnyOrder(
                        WorkspacePermission.REFUND_INITIATE,
                        WorkspacePermission.FINANCE_EXPORT,
                        WorkspacePermission.THEME_PUBLISH);

        assertThat(PermissionPolicy.hasPermission(
                        MembershipStatus.ACTIVE, SystemRole.MANAGER, parsed, WorkspacePermission.REFUND_INITIATE))
                .isTrue();
        assertThat(PermissionPolicy.hasPermission(
                        MembershipStatus.ACTIVE, SystemRole.MANAGER, parsed, WorkspacePermission.FINANCE_EXPORT))
                .isTrue();
        assertThat(PermissionPolicy.hasPermission(
                        MembershipStatus.ACTIVE, SystemRole.MANAGER, parsed, WorkspacePermission.THEME_PUBLISH))
                .isTrue();
        assertThat(PermissionPolicy.hasPermission(
                        MembershipStatus.ACTIVE, SystemRole.MANAGER, parsed, WorkspacePermission.STAFF_ADMIN))
                .isFalse();

        // Non-grantable baseline/admin permissions rejected on MANAGER extra_permissions.
        for (String forbidden : List.of(
                "STAFF_ADMIN", "BILLING_MANAGE", "TAX_MANAGE", "AUDIT_VIEW_FULL", "CUSTOMER_VIEW", "PRIVACY_MANAGE")) {
            assertThatThrownBy(() ->
                            PermissionPolicy.parseAndValidateExtraPermissions(SystemRole.MANAGER, List.of(forbidden)))
                    .isInstanceOf(CommerceOsException.class)
                    .extracting(ex -> ((CommerceOsException) ex).errorCode())
                    .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
        }

        // Extra permissions prohibited on OWNER, CATALOG, FULFILMENT, FINANCE.
        for (SystemRole nonManager :
                List.of(SystemRole.OWNER, SystemRole.CATALOG, SystemRole.FULFILMENT, SystemRole.FINANCE)) {
            assertThatThrownBy(() ->
                            PermissionPolicy.parseAndValidateExtraPermissions(nonManager, List.of("REFUND_INITIATE")))
                    .isInstanceOf(CommerceOsException.class)
                    .extracting(ex -> ((CommerceOsException) ex).errorCode())
                    .isEqualTo(ApiErrorCode.VALIDATION_FAILED);
        }

        // Duplicate, blank, and unknown permissions fail validation cleanly.
        assertThatThrownBy(() -> PermissionPolicy.parseAndValidateExtraPermissions(
                        SystemRole.MANAGER, List.of("THEME_PUBLISH", "THEME_PUBLISH")))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> PermissionPolicy.parseAndValidateExtraPermissions(SystemRole.MANAGER, List.of(" ")))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() ->
                        PermissionPolicy.parseAndValidateExtraPermissions(SystemRole.MANAGER, List.of("SUPERUSER")))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void roleDependentMandatoryMfaMatchesSecurityArchitecture() {
        assertThat(PermissionPolicy.isMfaMandatory(SystemRole.OWNER, Set.of())).isTrue();
        assertThat(PermissionPolicy.isMfaMandatory(SystemRole.FINANCE, Set.of()))
                .isTrue();
        assertThat(PermissionPolicy.isMfaMandatory(SystemRole.CATALOG, Set.of()))
                .isFalse();
        assertThat(PermissionPolicy.isMfaMandatory(SystemRole.FULFILMENT, Set.of()))
                .isFalse();

        assertThat(PermissionPolicy.isMfaMandatory(SystemRole.MANAGER, Set.of()))
                .isFalse();
        assertThat(PermissionPolicy.isMfaMandatory(SystemRole.MANAGER, Set.of(WorkspacePermission.THEME_PUBLISH)))
                .isFalse();
        assertThat(PermissionPolicy.isMfaMandatory(SystemRole.MANAGER, Set.of(WorkspacePermission.REFUND_INITIATE)))
                .isTrue();
        assertThat(PermissionPolicy.isMfaMandatory(SystemRole.MANAGER, Set.of(WorkspacePermission.FINANCE_EXPORT)))
                .isTrue();
    }

    private static Map<SystemRole, Set<WorkspacePermission>> expectedSection5Matrix() {
        Map<SystemRole, Set<WorkspacePermission>> expected = new EnumMap<>(SystemRole.class);
        expected.put(SystemRole.OWNER, EnumSet.allOf(WorkspacePermission.class));
        expected.put(
                SystemRole.MANAGER,
                EnumSet.of(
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
                        WorkspacePermission.AUDIT_VIEW_SCOPED));
        expected.put(
                SystemRole.CATALOG, EnumSet.of(WorkspacePermission.CATALOG_READ, WorkspacePermission.CATALOG_WRITE));
        expected.put(
                SystemRole.FULFILMENT,
                EnumSet.of(
                        WorkspacePermission.CATALOG_READ,
                        WorkspacePermission.INVENTORY_FULFILMENT_ADJUST,
                        WorkspacePermission.ORDER_FULFILMENT_VIEW,
                        WorkspacePermission.ORDER_FULFIL_SHIP));
        expected.put(
                SystemRole.FINANCE,
                EnumSet.of(
                        WorkspacePermission.CATALOG_READ,
                        WorkspacePermission.ORDER_VIEW,
                        WorkspacePermission.ORDER_FULFILMENT_VIEW,
                        WorkspacePermission.REFUND_INITIATE,
                        WorkspacePermission.FINANCE_EXPORT,
                        WorkspacePermission.AUDIT_VIEW_SCOPED));
        return expected;
    }
}
