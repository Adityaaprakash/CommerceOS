package com.commerceos.tenancy.application;

import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Immutable Phase 2C RBAC membership, workspace, and staff invitation models.
 */
public final class MembershipModels {

    private MembershipModels() {}

    public enum MembershipStatus {
        ACTIVE,
        SUSPENDED,
        REVOKED
    }

    public enum InvitationStatus {
        PENDING,
        ACCEPTED,
        REVOKED,
        EXPIRED
    }

    public record MembershipRecord(
            UUID id,
            UUID tenantId,
            UUID merchantUserId,
            SystemRole systemRole,
            Set<WorkspacePermission> extraPermissions,
            MembershipStatus status,
            UUID invitedBy,
            UUID revokedBy,
            Instant revokedAt,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    public record MerchantWorkspaceLookupRow(
            UUID tenantId,
            String slug,
            String name,
            SystemRole systemRole,
            Set<WorkspacePermission> extraPermissions,
            MembershipStatus status) {}

    public record AuthorizedMerchantWorkspace(
            UUID tenantId,
            UUID merchantUserId,
            UUID membershipId,
            SystemRole systemRole,
            Set<WorkspacePermission> extraPermissions,
            Set<WorkspacePermission> effectivePermissions,
            boolean mfaMandatory,
            TenantStatus tenantStatus) {}

    public record StaffInvitationRecord(
            UUID id,
            UUID tenantId,
            String normalizedEmail,
            SystemRole systemRole,
            Set<WorkspacePermission> extraPermissions,
            UUID invitedBy,
            UUID invitedByMembershipId,
            UUID acceptedByMembershipId,
            String tokenHash,
            InvitationStatus status,
            Instant expiresAt,
            Instant acceptedAt,
            Instant revokedAt,
            Instant createdAt,
            Instant updatedAt) {}

    public record StaffInvitationLookupRow(
            UUID tenantId, UUID invitationId, String normalizedEmail, SystemRole systemRole, Instant expiresAt) {}

    public record MerchantWorkspaceSummary(
            UUID tenantId,
            String slug,
            String name,
            SystemRole systemRole,
            List<WorkspacePermission> extraPermissions,
            List<WorkspacePermission> effectivePermissions,
            boolean mfaMandatory) {}

    public record StaffMemberSummary(
            UUID membershipId,
            UUID merchantUserId,
            String emailMasked,
            String displayName,
            SystemRole systemRole,
            List<WorkspacePermission> extraPermissions,
            List<WorkspacePermission> effectivePermissions,
            MembershipStatus status,
            long version,
            Instant createdAt,
            Instant updatedAt) {}

    public record StaffInvitationSummary(
            UUID invitationId,
            String emailMasked,
            SystemRole systemRole,
            List<WorkspacePermission> extraPermissions,
            InvitationStatus status,
            Instant expiresAt,
            Instant createdAt) {}

    public record CreateInvitationResult(
            UUID invitationId,
            UUID tenantId,
            String emailMasked,
            SystemRole systemRole,
            List<WorkspacePermission> extraPermissions,
            InvitationStatus status,
            Instant expiresAt) {}

    public record AcceptInvitationResult(
            UUID tenantId,
            UUID membershipId,
            SystemRole systemRole,
            List<WorkspacePermission> extraPermissions,
            List<WorkspacePermission> effectivePermissions,
            boolean mfaEnrollmentRequired) {}
}
