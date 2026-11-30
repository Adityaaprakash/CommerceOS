package com.commerceos.tenancy.internal.security;

import com.commerceos.shared.security.MerchantMfaRequirementPort;
import com.commerceos.tenancy.application.MembershipModels.MembershipStatus;
import com.commerceos.tenancy.application.MembershipModels.MerchantWorkspaceLookupRow;
import com.commerceos.tenancy.application.PermissionPolicy;
import com.commerceos.tenancy.internal.persistence.RbacJdbcRepository;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Evaluates whether a global merchant user holds any active workspace membership whose
 * role or explicit {@code extra_permissions} mandate MFA enrollment.
 */
@Component
public class MerchantMfaRequirementAdapter implements MerchantMfaRequirementPort {

    private final RbacJdbcRepository rbacRepository;

    public MerchantMfaRequirementAdapter(RbacJdbcRepository rbacRepository) {
        this.rbacRepository = Objects.requireNonNull(rbacRepository, "rbacRepository must not be null");
    }

    @Override
    public boolean requiresMandatoryMfa(UUID merchantUserId) {
        if (merchantUserId == null) {
            return false;
        }
        List<MerchantWorkspaceLookupRow> rows = rbacRepository.listMerchantMembershipsViaLookupFn(merchantUserId);
        for (MerchantWorkspaceLookupRow row : rows) {
            if (row.status() == MembershipStatus.ACTIVE
                    && PermissionPolicy.isMfaMandatory(row.systemRole(), row.extraPermissions())) {
                return true;
            }
        }
        return false;
    }
}
