package com.commerceos.tenancy.application;

import com.commerceos.identity.application.MerchantIdentityLookupService;
import com.commerceos.identity.application.MerchantIdentityLookupService.MerchantIdentitySummary;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.StepUpVerifier;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MembershipModels.MembershipRecord;
import com.commerceos.tenancy.application.MembershipModels.MembershipStatus;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.internal.persistence.RbacJdbcRepository;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Authoritative RBAC, tenant-lifecycle, and role-dependent mandatory MFA guard for merchant workspace operations.
 * Always revalidates membership, status, effective permissions, and MFA enrollment live from PostgreSQL.
 */
@Service
public class MerchantAuthorizationGuard {

    private final TenancyJdbcRepository tenancyRepository;
    private final RbacJdbcRepository rbacRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MerchantIdentityLookupService merchantIdentityLookup;
    private final AuditRecorder auditRecorder;
    private final StepUpVerifier stepUpVerifier;
    private final Clock clock;

    public MerchantAuthorizationGuard(
            TenancyJdbcRepository tenancyRepository,
            RbacJdbcRepository rbacRepository,
            TenantTransactionExecutor tenantTxExecutor,
            MerchantIdentityLookupService merchantIdentityLookup,
            AuditRecorder auditRecorder,
            StepUpVerifier stepUpVerifier,
            Clock clock) {
        this.tenancyRepository = Objects.requireNonNull(tenancyRepository, "tenancyRepository must not be null");
        this.rbacRepository = Objects.requireNonNull(rbacRepository, "rbacRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.merchantIdentityLookup =
                Objects.requireNonNull(merchantIdentityLookup, "merchantIdentityLookup must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.stepUpVerifier = Objects.requireNonNull(stepUpVerifier, "stepUpVerifier must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public AuthorizedMerchantWorkspace authorizeWorkspaceAccess(AuthenticatedActor actor, UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        MerchantIdentitySummary merchant = validateMerchantActor(actor);

        Optional<TenantRecord> tenantOpt = tenancyRepository.findTenantById(tenantId);
        if (tenantOpt.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.MEMBERSHIP_REQUIRED, "Active membership in the requested workspace is required.");
        }
        TenantRecord tenant = tenantOpt.get();

        Optional<MembershipRecord> membershipOpt = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> rbacRepository.findMembershipByUserAndTenant(tenantId, merchant.userId()));
        if (membershipOpt.isEmpty() || membershipOpt.get().status() != MembershipStatus.ACTIVE) {
            recordDeniedAudit(
                    tenantId,
                    merchant.userId(),
                    "WORKSPACE_ACCESS_DENIED",
                    "tenant:" + tenantId,
                    Map.of("reason", "membership_missing_or_inactive"));
            throw CommerceOsException.of(
                    ApiErrorCode.MEMBERSHIP_REQUIRED, "Active membership in the requested workspace is required.");
        }

        MembershipRecord membership = membershipOpt.get();
        validateTenantLifecycle(tenant, merchant.userId());

        boolean mfaMandatory = PermissionPolicy.isMfaMandatory(membership.systemRole(), membership.extraPermissions());
        if (mfaMandatory && (!merchant.mfaEnabled() || !actor.mfaEnabled())) {
            recordDeniedAudit(
                    tenantId,
                    merchant.userId(),
                    "WORKSPACE_MFA_ENROLL_REQUIRED",
                    "membership:" + membership.id(),
                    Map.of("role", membership.systemRole().name()));
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED,
                    "Multi-factor authentication enrollment is required for your workspace role.");
        }

        Set<WorkspacePermission> effective = PermissionPolicy.evaluateEffectivePermissions(
                membership.status(), membership.systemRole(), membership.extraPermissions());
        return new AuthorizedMerchantWorkspace(
                tenantId,
                merchant.userId(),
                membership.id(),
                membership.systemRole(),
                membership.extraPermissions(),
                effective,
                mfaMandatory,
                tenant.status());
    }

    public AuthorizedMerchantWorkspace requirePermission(
            AuthenticatedActor actor, UUID tenantId, WorkspacePermission requiredPermission) {
        Objects.requireNonNull(requiredPermission, "requiredPermission must not be null");
        return requireAnyPermission(actor, tenantId, Set.of(requiredPermission));
    }

    public AuthorizedMerchantWorkspace requireAnyPermission(
            AuthenticatedActor actor, UUID tenantId, Set<WorkspacePermission> allowedPermissions) {
        if (allowedPermissions == null || allowedPermissions.isEmpty()) {
            throw new IllegalArgumentException("allowedPermissions must not be empty");
        }
        AuthorizedMerchantWorkspace workspace = authorizeWorkspaceAccess(actor, tenantId);
        boolean permitted = allowedPermissions.stream()
                .anyMatch(p -> workspace.effectivePermissions().contains(p));
        if (!permitted) {
            recordDeniedAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "WORKSPACE_PERMISSION_DENIED",
                    "membership:" + workspace.membershipId(),
                    Map.of(
                            "requiredPermissions",
                            allowedPermissions.stream()
                                    .map(WorkspacePermission::name)
                                    .sorted()
                                    .toList(),
                            "role",
                            workspace.systemRole().name()));
            throw CommerceOsException.forbidden("Missing required workspace permission.");
        }
        return workspace;
    }

    /**
     * Re-verifies tenant lifecycle and live membership permission inside an already-open transaction
     * (with {@code tenant} locked) to close authorization-to-mutation race windows.
     */
    public TenantRecord requireAuthorizedActiveOrRestrictedInTransaction(
            UUID tenantId, UUID merchantUserId, WorkspacePermission requiredPermission) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(merchantUserId, "merchantUserId must not be null");
        Objects.requireNonNull(requiredPermission, "requiredPermission must not be null");

        TenantRecord tenant = tenancyRepository
                .lockTenantForAuthorization(tenantId)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.MEMBERSHIP_REQUIRED, "Workspace tenant was not found."));
        if (tenant.status() == TenantStatus.ARCHIVED) {
            throw CommerceOsException.forbidden("Workspace tenant has been archived.");
        }
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.of(ApiErrorCode.TENANT_SUSPENDED, "Workspace tenant is currently suspended.");
        }

        MembershipRecord membership = rbacRepository
                .findMembershipByUserAndTenant(tenantId, merchantUserId)
                .filter(m -> m.status() == MembershipStatus.ACTIVE)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.MEMBERSHIP_REQUIRED, "Active workspace membership is required."));
        if (!PermissionPolicy.hasPermission(
                membership.status(), membership.systemRole(), membership.extraPermissions(), requiredPermission)) {
            throw CommerceOsException.forbidden("Missing required workspace permission: " + requiredPermission.name());
        }
        return tenant;
    }

    public AuthorizedMerchantWorkspace requireStepUpPermission(
            AuthenticatedActor actor, UUID tenantId, WorkspacePermission requiredPermission) {
        AuthorizedMerchantWorkspace workspace = requirePermission(actor, tenantId, requiredPermission);
        try {
            stepUpVerifier.requireFreshStepUp(actor, AuthAudience.MERCHANT);
        } catch (CommerceOsException ex) {
            recordDeniedAudit(
                    tenantId,
                    workspace.merchantUserId(),
                    "WORKSPACE_STEP_UP_DENIED",
                    "membership:" + workspace.membershipId(),
                    Map.of(
                            "requiredPermission", requiredPermission.name(),
                            "errorCode", ex.errorCode().name()));
            throw ex;
        }
        return workspace;
    }

    public void recordDeniedAudit(
            UUID tenantId, UUID actorUserId, String action, String resource, Map<String, Object> metadata) {
        Map<String, Object> safeMeta = metadata == null ? Map.of() : new LinkedHashMap<>(metadata);
        tenantTxExecutor.executeInNewTenantTransactionWithoutResult(
                tenantId,
                () -> auditRecorder.recordTenant(new TenantAuditEntry(
                        tenantId,
                        actorUserId != null ? actorUserId.toString() : null,
                        ActorType.MERCHANT_USER,
                        null,
                        action,
                        resource,
                        AuditResult.DENIED,
                        safeMeta,
                        clock.instant(),
                        MDC.get("traceId"))));
    }

    private MerchantIdentitySummary validateMerchantActor(AuthenticatedActor actor) {
        if (actor == null) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (actor.audience() != AuthAudience.MERCHANT) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Merchant session is required for workspace access.");
        }
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_VERIFICATION_REQUIRED, "Complete MFA challenge before accessing workspace.");
        }
        if (actor.authState() == AuthSessionState.MFA_ENROLL_REQUIRED) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED,
                    "Multi-factor authentication enrollment is required before accessing workspace.");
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
        return merchant;
    }

    private void validateTenantLifecycle(TenantRecord tenant, UUID merchantUserId) {
        TenantStatus status = tenant.status();
        if (status == TenantStatus.ACTIVE || status == TenantStatus.RESTRICTED) {
            return;
        }
        recordDeniedAudit(
                tenant.id(),
                merchantUserId,
                "WORKSPACE_LIFECYCLE_DENIED",
                "tenant:" + tenant.id(),
                Map.of("tenantStatus", status.name()));
        if (status == TenantStatus.ARCHIVED) {
            throw CommerceOsException.forbidden("Workspace tenant has been archived.");
        }
        throw CommerceOsException.of(ApiErrorCode.TENANT_SUSPENDED, "Workspace tenant is currently suspended.");
    }
}
