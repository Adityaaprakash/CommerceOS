package com.commerceos.tenancy.application;

import com.commerceos.identity.application.MerchantIdentityLookupService;
import com.commerceos.identity.application.MerchantIdentityLookupService.MerchantIdentitySummary;
import com.commerceos.shared.audit.ActorType;
import com.commerceos.shared.audit.AuditRecorder;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.audit.PlatformAuditEntry;
import com.commerceos.shared.audit.TenantAuditEntry;
import com.commerceos.shared.entitlement.QuotaResource;
import com.commerceos.shared.entitlement.UsageQuotaPort;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.error.FieldViolation;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.AcceptInvitationResult;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MembershipModels.CreateInvitationResult;
import com.commerceos.tenancy.application.MembershipModels.InvitationStatus;
import com.commerceos.tenancy.application.MembershipModels.MembershipRecord;
import com.commerceos.tenancy.application.MembershipModels.MembershipStatus;
import com.commerceos.tenancy.application.MembershipModels.StaffInvitationLookupRow;
import com.commerceos.tenancy.application.MembershipModels.StaffInvitationRecord;
import com.commerceos.tenancy.application.MembershipModels.StaffInvitationSummary;
import com.commerceos.tenancy.application.MembershipModels.StaffMemberSummary;
import com.commerceos.tenancy.application.TenantModels.TenantRecord;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import com.commerceos.tenancy.internal.notification.StaffInvitationEmailPort;
import com.commerceos.tenancy.internal.notification.StaffInvitationEmailPort.StaffInvitationEmail;
import com.commerceos.tenancy.internal.persistence.RbacJdbcRepository;
import com.commerceos.tenancy.internal.persistence.TenancyJdbcRepository;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Orchestrates workspace staff administration, race-safe last-owner protection, optimistic ETag concurrency,
 * and expiring single-use staff invitations with dual tenant/platform audit trails.
 */
@Service
public class StaffAdministrationService {

    private static final Pattern BASIC_EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private final MerchantAuthorizationGuard authorizationGuard;
    private final TenancyJdbcRepository tenancyRepository;
    private final RbacJdbcRepository rbacRepository;
    private final TenantTransactionExecutor tenantTxExecutor;
    private final MerchantIdentityLookupService merchantIdentityLookup;
    private final StaffInvitationEmailPort invitationEmailPort;
    private final AuditRecorder auditRecorder;
    private final TenancyProperties properties;
    private final UsageQuotaPort usageQuotaPort;
    private final Clock clock;
    private final TransactionTemplate txTemplate;

    public StaffAdministrationService(
            MerchantAuthorizationGuard authorizationGuard,
            TenancyJdbcRepository tenancyRepository,
            RbacJdbcRepository rbacRepository,
            TenantTransactionExecutor tenantTxExecutor,
            MerchantIdentityLookupService merchantIdentityLookup,
            StaffInvitationEmailPort invitationEmailPort,
            AuditRecorder auditRecorder,
            TenancyProperties properties,
            UsageQuotaPort usageQuotaPort,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.tenancyRepository = Objects.requireNonNull(tenancyRepository, "tenancyRepository must not be null");
        this.rbacRepository = Objects.requireNonNull(rbacRepository, "rbacRepository must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
        this.merchantIdentityLookup =
                Objects.requireNonNull(merchantIdentityLookup, "merchantIdentityLookup must not be null");
        this.invitationEmailPort = Objects.requireNonNull(invitationEmailPort, "invitationEmailPort must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.usageQuotaPort = Objects.requireNonNull(usageQuotaPort, "usageQuotaPort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.txTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
    }

    public List<StaffMemberSummary> listStaff(AuthenticatedActor actor, UUID tenantId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.STAFF_ADMIN);
        List<MembershipRecord> records = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> rbacRepository.listTenantMemberships(tenantId));
        return records.stream().map(this::toStaffSummary).toList();
    }

    public StaffMemberSummary updateMemberRoleAndPermissions(
            AuthenticatedActor actor,
            UUID tenantId,
            UUID membershipId,
            SystemRole targetRole,
            List<String> rawExtraPermissions,
            long expectedVersion) {
        Objects.requireNonNull(membershipId, "membershipId must not be null");
        if (targetRole == null) {
            throw CommerceOsException.validationFailed(
                    "systemRole is required.",
                    List.of(new FieldViolation("/systemRole", "Role is required", "REQUIRED")));
        }
        Set<WorkspacePermission> extraPermissions =
                PermissionPolicy.parseAndValidateExtraPermissions(targetRole, rawExtraPermissions);
        AuthorizedMerchantWorkspace callerWorkspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STAFF_ADMIN);
        Instant now = clock.instant();

        MembershipRecord updated = executeWithDeferredRejection(() -> txTemplate.execute(status -> {
            TenantRecord tenant = lockActiveOrRestrictedTenant(tenantId);
            requireStaffAdminInsideLock(tenant.id(), callerWorkspace.merchantUserId());

            MembershipRecord target = rbacRepository
                    .lockMembershipById(tenant.id(), membershipId)
                    .orElseThrow(() -> CommerceOsException.notFound("Staff membership was not found."));
            if (target.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Membership ETag version mismatch; reload and retry.");
            }
            if (target.status() != MembershipStatus.ACTIVE) {
                throw CommerceOsException.conflict("Cannot modify role on an inactive or revoked membership.");
            }
            if (target.systemRole() == SystemRole.OWNER && targetRole != SystemRole.OWNER) {
                enforceNotLastOwner(
                        tenant.id(), callerWorkspace.merchantUserId(), target, "LAST_OWNER_DEMOTION_BLOCKED");
            }

            int rows = rbacRepository.updateMembershipRoleAndPermissions(
                    tenant.id(), membershipId, targetRole, extraPermissions, expectedVersion, now);
            if (rows != 1) {
                throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Concurrent modification detected.");
            }

            Map<String, Object> auditMeta = new LinkedHashMap<>();
            auditMeta.put("targetMerchantUserId", target.merchantUserId().toString());
            auditMeta.put("fromRole", target.systemRole().name());
            auditMeta.put("toRole", targetRole.name());
            auditMeta.put("extraPermissions", PermissionPolicy.toCanonicalSortedNames(extraPermissions));
            recordDualMerchantAudit(
                    tenant.id(),
                    callerWorkspace.merchantUserId(),
                    "STAFF_ROLE_UPDATED",
                    "membership:" + membershipId,
                    AuditResult.SUCCESS,
                    auditMeta,
                    now);

            return rbacRepository
                    .findMembershipByUserAndTenant(tenant.id(), target.merchantUserId())
                    .orElseThrow();
        }));
        return toStaffSummary(updated);
    }

    public StaffMemberSummary revokeMember(
            AuthenticatedActor actor, UUID tenantId, UUID membershipId, Long expectedVersion) {
        Objects.requireNonNull(membershipId, "membershipId must not be null");
        AuthorizedMerchantWorkspace callerWorkspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STAFF_ADMIN);
        Instant now = clock.instant();

        MembershipRecord revoked = executeWithDeferredRejection(() -> txTemplate.execute(status -> {
            TenantRecord tenant = lockActiveOrRestrictedTenant(tenantId);
            requireStaffAdminInsideLock(tenant.id(), callerWorkspace.merchantUserId());
            usageQuotaPort.releaseUnits(tenant.id(), QuotaResource.STAFF_SEATS, 0L);

            MembershipRecord target = rbacRepository
                    .lockMembershipById(tenant.id(), membershipId)
                    .orElseThrow(() -> CommerceOsException.notFound("Staff membership was not found."));
            if (expectedVersion != null && target.version() != expectedVersion) {
                throw CommerceOsException.of(
                        ApiErrorCode.PRECONDITION_FAILED, "Membership ETag version mismatch; reload and retry.");
            }
            if (target.status() == MembershipStatus.REVOKED) {
                throw CommerceOsException.conflict("Staff membership is already revoked.");
            }
            if (target.systemRole() == SystemRole.OWNER && target.status() == MembershipStatus.ACTIVE) {
                enforceNotLastOwner(
                        tenant.id(), callerWorkspace.merchantUserId(), target, "LAST_OWNER_REVOCATION_BLOCKED");
            }

            int rows = rbacRepository.revokeMembership(
                    tenant.id(), membershipId, callerWorkspace.merchantUserId(), target.version(), now);
            if (rows != 1) {
                throw CommerceOsException.of(ApiErrorCode.PRECONDITION_FAILED, "Concurrent modification detected.");
            }
            rbacRepository.expireStalePendingInvitationsForTenant(tenant.id(), now);
            usageQuotaPort.syncUsageBaseline(
                    tenant.id(),
                    QuotaResource.STAFF_SEATS,
                    (long) rbacRepository.countActiveMemberships(tenant.id())
                            + rbacRepository.countUnexpiredPendingInvitations(tenant.id(), now));

            recordDualMerchantAudit(
                    tenant.id(),
                    callerWorkspace.merchantUserId(),
                    "STAFF_MEMBERSHIP_REVOKED",
                    "membership:" + membershipId,
                    AuditResult.SUCCESS,
                    Map.of(
                            "targetMerchantUserId", target.merchantUserId().toString(),
                            "previousRole", target.systemRole().name()),
                    now);

            return rbacRepository
                    .findMembershipByUserAndTenant(tenant.id(), target.merchantUserId())
                    .orElseThrow();
        }));
        return toStaffSummary(revoked);
    }

    public List<StaffInvitationSummary> listInvitations(AuthenticatedActor actor, UUID tenantId) {
        authorizationGuard.requirePermission(actor, tenantId, WorkspacePermission.STAFF_ADMIN);
        List<StaffInvitationRecord> records = tenantTxExecutor.executeInTenantReadOnlyTransaction(
                tenantId, () -> rbacRepository.listTenantInvitations(tenantId));
        return records.stream()
                .map(StaffAdministrationService::toInvitationSummary)
                .toList();
    }

    public CreateInvitationResult createInvitation(
            AuthenticatedActor actor,
            UUID tenantId,
            String rawEmail,
            SystemRole targetRole,
            List<String> rawExtraPermissions) {
        String normalizedEmail = normalizeAndValidateEmail(rawEmail);
        if (targetRole == null) {
            throw CommerceOsException.validationFailed(
                    "systemRole is required.",
                    List.of(new FieldViolation("/systemRole", "Role is required", "REQUIRED")));
        }
        Set<WorkspacePermission> extraPermissions =
                PermissionPolicy.parseAndValidateExtraPermissions(targetRole, rawExtraPermissions);
        AuthorizedMerchantWorkspace callerWorkspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STAFF_ADMIN);

        String portalOrigin = normalizePortalOrigin(properties.merchantPortalOrigin());
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.staffInvitationTtl());
        String rawToken = generateOpaqueToken();
        String tokenHash = sha256Hex(rawToken);
        UUID invitationId = UUID.randomUUID();

        TenantRecord tenant = txTemplate.execute(status -> {
            TenantRecord lockedTenant = lockActiveOrRestrictedTenant(tenantId);
            requireStaffAdminInsideLock(lockedTenant.id(), callerWorkspace.merchantUserId());
            usageQuotaPort.releaseUnits(lockedTenant.id(), QuotaResource.STAFF_SEATS, 0L);
            rbacRepository.expireStalePendingInvitationsForTenant(lockedTenant.id(), now);

            Optional<MerchantIdentitySummary> existingMerchant = merchantIdentityLookup.findByEmail(normalizedEmail);
            if (existingMerchant.isPresent()) {
                Optional<MembershipRecord> existingMember = rbacRepository.findMembershipByUserAndTenant(
                        lockedTenant.id(), existingMerchant.get().userId());
                if (existingMember.isPresent()) {
                    if (existingMember.get().status() == MembershipStatus.ACTIVE) {
                        throw CommerceOsException.conflict("User is already an active member of this workspace.");
                    }
                    if (existingMember.get().status() == MembershipStatus.SUSPENDED) {
                        throw CommerceOsException.forbidden(
                                "Suspended workspace memberships cannot be invited without explicit reinstatement.");
                    }
                }
            }

            Optional<StaffInvitationRecord> existingInvite =
                    rbacRepository.lockPendingInvitationByEmail(lockedTenant.id(), normalizedEmail);
            if (existingInvite.isPresent()) {
                if (existingInvite.get().expiresAt().isAfter(now)) {
                    throw CommerceOsException.conflict("An active pending invitation already exists for this email.");
                }
                rbacRepository.markInvitationExpired(
                        lockedTenant.id(), existingInvite.get().id(), now);
            }

            usageQuotaPort.syncAndReserveUnits(
                    lockedTenant.id(),
                    QuotaResource.STAFF_SEATS,
                    () -> {
                        rbacRepository.expireStalePendingInvitationsForTenant(lockedTenant.id(), now);
                        return (long) rbacRepository.countActiveMemberships(lockedTenant.id())
                                + rbacRepository.countUnexpiredPendingInvitations(lockedTenant.id(), now);
                    },
                    1L);

            try {
                rbacRepository.insertInvitation(
                        invitationId,
                        lockedTenant.id(),
                        normalizedEmail,
                        targetRole,
                        extraPermissions,
                        callerWorkspace.merchantUserId(),
                        callerWorkspace.membershipId(),
                        tokenHash,
                        expiresAt,
                        now);
            } catch (DuplicateKeyException ex) {
                throw CommerceOsException.conflict("An active pending invitation already exists for this email.");
            }

            recordDualMerchantAudit(
                    lockedTenant.id(),
                    callerWorkspace.merchantUserId(),
                    "STAFF_INVITATION_CREATED",
                    "staff_invitation:" + invitationId,
                    AuditResult.SUCCESS,
                    Map.of(
                            "recipientMasked", maskEmail(normalizedEmail),
                            "role", targetRole.name(),
                            "extraPermissions", PermissionPolicy.toCanonicalSortedNames(extraPermissions),
                            "expiresAt", expiresAt.toString()),
                    now);
            return lockedTenant;
        });

        String acceptUrl = buildAcceptUrl(portalOrigin, rawToken);
        invitationEmailPort.dispatchInvitation(new StaffInvitationEmail(
                tenant.id(),
                tenant.slug(),
                tenant.name(),
                invitationId,
                normalizedEmail,
                targetRole,
                acceptUrl,
                rawToken,
                expiresAt,
                MDC.get("traceId")));

        return new CreateInvitationResult(
                invitationId,
                tenant.id(),
                maskEmail(normalizedEmail),
                targetRole,
                toSortedList(extraPermissions),
                InvitationStatus.PENDING,
                expiresAt);
    }

    public StaffInvitationSummary revokeInvitation(AuthenticatedActor actor, UUID tenantId, UUID invitationId) {
        Objects.requireNonNull(invitationId, "invitationId must not be null");
        AuthorizedMerchantWorkspace callerWorkspace =
                authorizationGuard.requireStepUpPermission(actor, tenantId, WorkspacePermission.STAFF_ADMIN);
        Instant now = clock.instant();

        StaffInvitationRecord updated = txTemplate.execute(status -> {
            TenantRecord tenant = lockActiveOrRestrictedTenant(tenantId);
            requireStaffAdminInsideLock(tenant.id(), callerWorkspace.merchantUserId());
            usageQuotaPort.releaseUnits(tenant.id(), QuotaResource.STAFF_SEATS, 0L);

            StaffInvitationRecord invitation = rbacRepository
                    .lockInvitationById(tenant.id(), invitationId)
                    .orElseThrow(() -> CommerceOsException.notFound("Staff invitation was not found."));
            if (invitation.status() != InvitationStatus.PENDING) {
                throw CommerceOsException.conflict("Only pending staff invitations may be revoked.");
            }
            int rows = rbacRepository.markInvitationRevoked(tenant.id(), invitationId, now);
            if (rows != 1) {
                throw CommerceOsException.conflict("Staff invitation is no longer pending.");
            }
            rbacRepository.expireStalePendingInvitationsForTenant(tenant.id(), now);
            usageQuotaPort.syncUsageBaseline(
                    tenant.id(),
                    QuotaResource.STAFF_SEATS,
                    (long) rbacRepository.countActiveMemberships(tenant.id())
                            + rbacRepository.countUnexpiredPendingInvitations(tenant.id(), now));
            recordDualMerchantAudit(
                    tenant.id(),
                    callerWorkspace.merchantUserId(),
                    "STAFF_INVITATION_REVOKED",
                    "staff_invitation:" + invitationId,
                    AuditResult.SUCCESS,
                    Map.of(
                            "recipientMasked", maskEmail(invitation.normalizedEmail()),
                            "role", invitation.systemRole().name()),
                    now);
            return rbacRepository.lockInvitationById(tenant.id(), invitationId).orElseThrow();
        });
        return toInvitationSummary(updated);
    }

    public AcceptInvitationResult acceptInvitation(
            AuthenticatedActor actor, String rawToken, UUID optionalExpectedTenantId) {
        MerchantIdentitySummary merchant = validateAcceptingMerchant(actor);
        String trimmedToken = normalizeToken(rawToken);
        String tokenHash = sha256Hex(trimmedToken);
        Instant now = clock.instant();

        StaffInvitationLookupRow lookup = rbacRepository
                .resolveStaffInvitationViaLookupFn(tokenHash)
                .orElseThrow(() -> CommerceOsException.notFound(
                        "Staff invitation was not found, expired, or has already been used."));

        if (optionalExpectedTenantId != null && !lookup.tenantId().equals(optionalExpectedTenantId)) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TENANT_SELECTION,
                    "X-Tenant-Id does not match the target invitation workspace.");
        }

        return executeWithDeferredRejection(() -> txTemplate.execute(status -> {
            TenantRecord tenant = lockActiveOrRestrictedTenant(lookup.tenantId());
            usageQuotaPort.releaseUnits(tenant.id(), QuotaResource.STAFF_SEATS, 0L);
            StaffInvitationRecord invitation = rbacRepository
                    .lockInvitationById(tenant.id(), lookup.invitationId())
                    .orElseThrow(() -> CommerceOsException.conflict("Staff invitation is no longer available."));
            if (invitation.status() != InvitationStatus.PENDING) {
                throw CommerceOsException.conflict("Staff invitation has already been accepted or revoked.");
            }
            if (!invitation.expiresAt().isAfter(now)) {
                throw new DeferredAuditRejectionException(
                        CommerceOsException.conflict("Staff invitation has expired."),
                        () -> markInvitationExpiredOutOfBand(tenant.id(), invitation.id(), merchant.userId(), now));
            }
            if (!invitation.normalizedEmail().equals(merchant.normalizedEmail())) {
                throw new DeferredAuditRejectionException(
                        CommerceOsException.forbidden(
                                "Authenticated merchant email does not match this staff invitation."),
                        () -> recordDeniedEmailMismatchOutOfBand(tenant.id(), invitation.id(), merchant.userId()));
            }

            int activeBeforeAccept = rbacRepository.countActiveMemberships(tenant.id());
            int pendingBeforeAccept = rbacRepository.countUnexpiredPendingInvitations(tenant.id(), now);
            AtomicReference<UUID> membershipIdRef = new AtomicReference<>();
            usageQuotaPort.ensureDowngradeSafeAcceptSeat(tenant.id(), activeBeforeAccept, pendingBeforeAccept, () -> {
                UUID createdMembershipId = upsertAcceptedMembership(tenant.id(), merchant.userId(), invitation, now);
                membershipIdRef.set(createdMembershipId);
                int rows =
                        rbacRepository.markInvitationAccepted(tenant.id(), invitation.id(), createdMembershipId, now);
                if (rows != 1) {
                    throw CommerceOsException.conflict("Staff invitation was already consumed concurrently.");
                }
                rbacRepository.expireStalePendingInvitationsForTenant(tenant.id(), now);
                return (long) rbacRepository.countActiveMemberships(tenant.id())
                        + rbacRepository.countUnexpiredPendingInvitations(tenant.id(), now);
            });
            UUID membershipId = membershipIdRef.get();

            recordDualMerchantAudit(
                    tenant.id(),
                    merchant.userId(),
                    "STAFF_INVITATION_ACCEPTED",
                    "staff_invitation:" + invitation.id(),
                    AuditResult.SUCCESS,
                    Map.of(
                            "membershipId", membershipId.toString(),
                            "role", invitation.systemRole().name(),
                            "extraPermissions", PermissionPolicy.toCanonicalSortedNames(invitation.extraPermissions())),
                    now);

            boolean mfaMandatory =
                    PermissionPolicy.isMfaMandatory(invitation.systemRole(), invitation.extraPermissions());
            Set<WorkspacePermission> effective = PermissionPolicy.evaluateEffectivePermissions(
                    MembershipStatus.ACTIVE, invitation.systemRole(), invitation.extraPermissions());
            return new AcceptInvitationResult(
                    tenant.id(),
                    membershipId,
                    invitation.systemRole(),
                    toSortedList(invitation.extraPermissions()),
                    toSortedList(effective),
                    mfaMandatory && !merchant.mfaEnabled());
        }));
    }

    private MerchantIdentitySummary validateAcceptingMerchant(AuthenticatedActor actor) {
        if (actor == null) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (actor.audience() != AuthAudience.MERCHANT) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUDIENCE_MISMATCH, "Merchant session is required to accept an invitation.");
        }
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_VERIFICATION_REQUIRED, "Complete MFA verification before accepting invitation.");
        }
        if (actor.authState() == AuthSessionState.MFA_ENROLL_REQUIRED) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED, "Complete MFA enrollment before accepting invitation.");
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
        if (!merchant.emailVerified()) {
            throw CommerceOsException.forbidden(
                    "Verified merchant email is required before accepting a staff invitation.");
        }
        return merchant;
    }

    private UUID upsertAcceptedMembership(
            UUID tenantId, UUID merchantUserId, StaffInvitationRecord invitation, Instant now) {
        Optional<MembershipRecord> existingOpt = rbacRepository.lockMembershipByUserAndTenant(tenantId, merchantUserId);
        if (existingOpt.isPresent()) {
            MembershipRecord existing = existingOpt.get();
            if (existing.status() == MembershipStatus.ACTIVE) {
                throw CommerceOsException.conflict("Merchant user is already an active member of this workspace.");
            }
            if (existing.status() == MembershipStatus.SUSPENDED) {
                throw CommerceOsException.forbidden(
                        "Suspended workspace membership cannot be reactivated through an invitation.");
            }
            int updated = rbacRepository.reactivateMembership(
                    tenantId,
                    existing.id(),
                    invitation.systemRole(),
                    invitation.extraPermissions(),
                    invitation.invitedBy(),
                    now);
            if (updated != 1) {
                throw CommerceOsException.conflict("Unable to reactivate existing membership concurrently.");
            }
            return existing.id();
        }
        UUID membershipId = UUID.randomUUID();
        rbacRepository.insertMembership(
                membershipId,
                tenantId,
                merchantUserId,
                invitation.systemRole(),
                invitation.extraPermissions(),
                MembershipStatus.ACTIVE,
                invitation.invitedBy(),
                now);
        return membershipId;
    }

    private TenantRecord lockActiveOrRestrictedTenant(UUID tenantId) {
        TenantRecord tenant = tenancyRepository
                .lockTenantById(tenantId)
                .orElseThrow(() ->
                        CommerceOsException.of(ApiErrorCode.MEMBERSHIP_REQUIRED, "Workspace tenant was not found."));
        if (tenant.status() == TenantStatus.ARCHIVED) {
            throw CommerceOsException.forbidden("Workspace tenant has been archived.");
        }
        if (tenant.status() != TenantStatus.ACTIVE && tenant.status() != TenantStatus.RESTRICTED) {
            throw CommerceOsException.of(ApiErrorCode.TENANT_SUSPENDED, "Workspace tenant is currently suspended.");
        }
        return tenant;
    }

    private void requireStaffAdminInsideLock(UUID tenantId, UUID actorUserId) {
        MembershipRecord caller = rbacRepository
                .findMembershipByUserAndTenant(tenantId, actorUserId)
                .filter(m -> m.status() == MembershipStatus.ACTIVE)
                .orElseThrow(() -> CommerceOsException.of(
                        ApiErrorCode.MEMBERSHIP_REQUIRED, "Active workspace membership is required."));
        if (!PermissionPolicy.hasPermission(
                caller.status(), caller.systemRole(), caller.extraPermissions(), WorkspacePermission.STAFF_ADMIN)) {
            throw CommerceOsException.forbidden("Missing required workspace permission: STAFF_ADMIN");
        }
    }

    private void enforceNotLastOwner(UUID tenantId, UUID actorUserId, MembershipRecord target, String auditAction) {
        int activeOwners = rbacRepository.countActiveOwners(tenantId);
        if (activeOwners <= 1) {
            Map<String, Object> meta = Map.of(
                    "targetMembershipId", target.id().toString(),
                    "targetMerchantUserId", target.merchantUserId().toString());
            throw new DeferredAuditRejectionException(
                    CommerceOsException.of(
                            ApiErrorCode.LAST_OWNER_CONFLICT, "Workspace must retain at least one active OWNER."),
                    () -> tenantTxExecutor.executeInNewTenantTransactionWithoutResult(
                            tenantId,
                            () -> recordDualMerchantAudit(
                                    tenantId,
                                    actorUserId,
                                    auditAction,
                                    "membership:" + target.id(),
                                    AuditResult.DENIED,
                                    meta,
                                    clock.instant())));
        }
    }

    private static <T> T executeWithDeferredRejection(java.util.function.Supplier<T> supplier) {
        try {
            return supplier.get();
        } catch (DeferredAuditRejectionException signal) {
            signal.afterRollback().run();
            throw signal.exception();
        }
    }

    private static final class DeferredAuditRejectionException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final CommerceOsException exception;
        private final transient Runnable afterRollback;

        DeferredAuditRejectionException(CommerceOsException exception, Runnable afterRollback) {
            this.exception = exception;
            this.afterRollback = afterRollback;
        }

        CommerceOsException exception() {
            return exception;
        }

        Runnable afterRollback() {
            return afterRollback;
        }
    }

    private void markInvitationExpiredOutOfBand(UUID tenantId, UUID invitationId, UUID actorUserId, Instant now) {
        tenantTxExecutor.executeInNewTenantTransactionWithoutResult(tenantId, () -> {
            rbacRepository.markInvitationExpired(tenantId, invitationId, now);
            recordDualMerchantAudit(
                    tenantId,
                    actorUserId,
                    "STAFF_INVITATION_EXPIRED",
                    "staff_invitation:" + invitationId,
                    AuditResult.FAILURE,
                    Map.of("reason", "expired"),
                    now);
        });
    }

    private void recordDeniedEmailMismatchOutOfBand(UUID tenantId, UUID invitationId, UUID actorUserId) {
        tenantTxExecutor.executeInNewTenantTransactionWithoutResult(
                tenantId,
                () -> recordDualMerchantAudit(
                        tenantId,
                        actorUserId,
                        "STAFF_INVITATION_EMAIL_MISMATCH",
                        "staff_invitation:" + invitationId,
                        AuditResult.DENIED,
                        Map.of("reason", "email_mismatch"),
                        clock.instant()));
    }

    private void recordDualMerchantAudit(
            UUID tenantId,
            UUID actorUserId,
            String action,
            String resource,
            AuditResult result,
            Map<String, Object> metadata,
            Instant occurredAt) {
        String traceId = MDC.get("traceId");
        String actorId = actorUserId.toString();
        auditRecorder.recordTenant(new TenantAuditEntry(
                tenantId,
                actorId,
                ActorType.MERCHANT_USER,
                null,
                action,
                resource,
                result,
                metadata,
                occurredAt,
                traceId));
        auditRecorder.recordPlatform(new PlatformAuditEntry(
                actorId, ActorType.MERCHANT_USER, action, resource, tenantId, result, metadata, occurredAt, traceId));
    }

    private StaffMemberSummary toStaffSummary(MembershipRecord record) {
        Optional<MerchantIdentitySummary> identity = merchantIdentityLookup.findByUserId(record.merchantUserId());
        String maskedEmail = identity.map(MerchantIdentitySummary::maskedEmail).orElse("***");
        String displayName = identity.map(MerchantIdentitySummary::displayName).orElse("Merchant Staff");
        Set<WorkspacePermission> effective = PermissionPolicy.evaluateEffectivePermissions(
                record.status(), record.systemRole(), record.extraPermissions());
        return new StaffMemberSummary(
                record.id(),
                record.merchantUserId(),
                maskedEmail,
                displayName,
                record.systemRole(),
                toSortedList(record.extraPermissions()),
                toSortedList(effective),
                record.status(),
                record.version(),
                record.createdAt(),
                record.updatedAt());
    }

    private static StaffInvitationSummary toInvitationSummary(StaffInvitationRecord record) {
        return new StaffInvitationSummary(
                record.id(),
                maskEmail(record.normalizedEmail()),
                record.systemRole(),
                toSortedList(record.extraPermissions()),
                record.status(),
                record.expiresAt(),
                record.createdAt());
    }

    private static List<WorkspacePermission> toSortedList(Set<WorkspacePermission> permissions) {
        return permissions.stream().sorted(Comparator.comparing(Enum::name)).toList();
    }

    private static String normalizeAndValidateEmail(String rawEmail) {
        if (rawEmail == null || rawEmail.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "email is required.", List.of(new FieldViolation("/email", "Email is required", "REQUIRED")));
        }
        String normalized = rawEmail.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > 320
                || !BASIC_EMAIL_PATTERN.matcher(normalized).matches()) {
            throw CommerceOsException.validationFailed(
                    "email format is invalid.",
                    List.of(new FieldViolation("/email", "Invalid email address format", "INVALID_EMAIL")));
        }
        return normalized;
    }

    private static String normalizeToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw CommerceOsException.validationFailed(
                    "Invitation token is required.",
                    List.of(new FieldViolation("/token", "Invitation token is required", "REQUIRED")));
        }
        String trimmed = rawToken.trim();
        if (trimmed.length() > 512) {
            throw CommerceOsException.validationFailed(
                    "Invitation token exceeds maximum length.",
                    List.of(new FieldViolation("/token", "Invalid token length", "INVALID_LENGTH")));
        }
        return trimmed;
    }

    private static String normalizePortalOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            throw CommerceOsException.of(
                    ApiErrorCode.AUTH_INFRASTRUCTURE_UNAVAILABLE, "Merchant portal origin is not configured.");
        }
        String trimmed = origin.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String buildAcceptUrl(String portalOrigin, String rawToken) {
        return portalOrigin + "/staff/invitations/accept?token=" + URLEncoder.encode(rawToken, StandardCharsets.UTF_8);
    }

    private static String generateOpaqueToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String maskEmail(String normalizedEmail) {
        int atIdx = normalizedEmail.indexOf('@');
        if (atIdx <= 1) {
            return "***";
        }
        return normalizedEmail.charAt(0) + "***" + normalizedEmail.substring(atIdx);
    }
}
