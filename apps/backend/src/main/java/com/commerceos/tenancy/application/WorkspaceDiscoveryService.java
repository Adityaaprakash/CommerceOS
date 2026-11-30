package com.commerceos.tenancy.application;

import com.commerceos.identity.application.MerchantIdentityLookupService;
import com.commerceos.identity.application.MerchantIdentityLookupService.MerchantIdentitySummary;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.tenancy.application.MembershipModels.MembershipStatus;
import com.commerceos.tenancy.application.MembershipModels.MerchantWorkspaceLookupRow;
import com.commerceos.tenancy.application.MembershipModels.MerchantWorkspaceSummary;
import com.commerceos.tenancy.internal.persistence.RbacJdbcRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Discovers authorized merchant workspaces through the privilege-narrowed
 * {@code SECURITY DEFINER public.list_merchant_memberships(uuid)} function without exposing
 * unauthorized tenants or incomplete-MFA merchant accounts.
 */
@Service
public class WorkspaceDiscoveryService {

    private final RbacJdbcRepository rbacRepository;
    private final MerchantIdentityLookupService merchantIdentityLookup;

    public WorkspaceDiscoveryService(
            RbacJdbcRepository rbacRepository, MerchantIdentityLookupService merchantIdentityLookup) {
        this.rbacRepository = Objects.requireNonNull(rbacRepository, "rbacRepository must not be null");
        this.merchantIdentityLookup =
                Objects.requireNonNull(merchantIdentityLookup, "merchantIdentityLookup must not be null");
    }

    public List<MerchantWorkspaceSummary> listAuthorizedWorkspaces(AuthenticatedActor actor) {
        if (actor == null) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (actor.audience() != AuthAudience.MERCHANT) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Only merchant sessions may discover workspaces.");
        }
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_VERIFICATION_REQUIRED, "Complete MFA verification before listing workspaces.");
        }
        if (actor.authState() == AuthSessionState.MFA_ENROLL_REQUIRED) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED,
                    "Multi-factor authentication enrollment is required before accessing workspaces.");
        }
        if (!actor.isFullyAuthenticated()) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authenticated session is required.");
        }

        MerchantIdentitySummary merchant = merchantIdentityLookup
                .findByUserId(actor.userId())
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.AUTHENTICATION_REQUIRED, "Merchant account is unavailable."));
        if (!merchant.active()) {
            throw CommerceOsException.forbidden("Merchant account is deactivated.");
        }

        List<MerchantWorkspaceLookupRow> rows = rbacRepository.listMerchantMembershipsViaLookupFn(merchant.userId());
        List<MerchantWorkspaceSummary> result = new ArrayList<>(rows.size());
        for (MerchantWorkspaceLookupRow row : rows) {
            if (row.status() != MembershipStatus.ACTIVE) {
                continue;
            }
            boolean mfaMandatory = PermissionPolicy.isMfaMandatory(row.systemRole(), row.extraPermissions());
            if (mfaMandatory && (!merchant.mfaEnabled() || !actor.mfaEnabled())) {
                throw CommerceOsException.of(
                        ApiErrorCode.MFA_ENROLL_REQUIRED,
                        "Multi-factor authentication enrollment is required for your workspace role.");
            }
            Set<WorkspacePermission> effective = PermissionPolicy.evaluateEffectivePermissions(
                    row.status(), row.systemRole(), row.extraPermissions());
            List<WorkspacePermission> sortedExtra = row.extraPermissions().stream()
                    .sorted(Comparator.comparing(Enum::name))
                    .toList();
            List<WorkspacePermission> sortedEffective =
                    effective.stream().sorted(Comparator.comparing(Enum::name)).toList();
            result.add(new MerchantWorkspaceSummary(
                    row.tenantId(),
                    row.slug(),
                    row.name(),
                    row.systemRole(),
                    sortedExtra,
                    sortedEffective,
                    mfaMandatory));
        }
        return List.copyOf(result);
    }
}
