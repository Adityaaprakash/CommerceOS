import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { MailPlus, RefreshCw, Shield, UserMinus } from "lucide-react";
import { Link } from "react-router";
import type { StaffInvitationSummary, StaffMemberSummary } from "@commerceos/api-client";
import { Alert, Badge, Button, EmptyState, ErrorState, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantAuth } from "../../auth/MerchantAuthContext";
import { useStepUp } from "../../mfa/StepUpContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  listStaffInvitations,
  listStaffMembers,
  revokeStaffInvitation,
  revokeStaffMember,
} from "../api/staff-api";
import { EditStaffRoleDialog } from "../components/EditStaffRoleDialog";
import { InviteStaffDialog } from "../components/InviteStaffDialog";
import {
  PERMISSION_GROUPS,
  formatInvitationStatus,
  formatIstTimestamp,
  formatMembershipStatus,
  formatRoleLabel,
} from "../validation/staff-validation";

export function StaffPage() {
  const { apiClient } = useMerchantRuntime();
  const { identity } = useMerchantAuth();
  const { requestStepUp } = useStepUp();
  const queryClient = useQueryClient();
  const {
    activeTenantId,
    activeWorkspace,
    refreshWorkspaces,
    captureRequestScope,
    isScopeCurrent,
    beginPendingMutation,
  } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const currentUserId = identity?.userId ?? "";

  const [inviteOpen, setInviteOpen] = useState(false);
  const [editingMember, setEditingMember] = useState<StaffMemberSummary | null>(null);
  const [revokingMember, setRevokingMember] = useState<StaffMemberSummary | null>(null);
  const [revokingInvitation, setRevokingInvitation] = useState<StaffInvitationSummary | null>(null);
  const [mutating, setMutating] = useState(false);
  const [showMatrix, setShowMatrix] = useState(false);
  const [banner, setBanner] = useState<{
    readonly tenantId: string;
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
  } | null>(null);
  const scopedBanner = banner && banner.tenantId === tenantId ? banner : null;

  const staffQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).staff(), "members"] as const,
    queryFn: ({ signal }) => listStaffMembers(apiClient, signal),
    enabled: Boolean(tenantId),
  });

  const invitationsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).staff(), "invitations"] as const,
    queryFn: ({ signal }) => listStaffInvitations(apiClient, signal),
    enabled: Boolean(tenantId),
  });

  function invalidateStaff() {
    void queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).staff(),
    });
    void queryClient.invalidateQueries({
      queryKey: merchantQueryKeys.tenant(tenantId).audit(),
    });
  }

  async function handleConfirmRevokeMember() {
    if (!revokingMember?.membershipId) return;
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setMutating(true);
    setBanner(null);
    try {
      const targetId = revokingMember.membershipId;
      const version = revokingMember.version ?? 1;
      try {
        await revokeStaffMember(apiClient, targetId, version);
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const outcome = await requestStepUp({
            reason: `Confirm your identity to revoke workspace access for ${revokingMember.displayName ?? "this member"}.`,
            requiredPermission: "STAFF_ADMIN",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!outcome.ok) {
            setRevokingMember(null);
            setBanner({
              tenantId,
              tone: "info",
              title: "Revocation cancelled",
              message: "Step-up verification was cancelled. Membership remains active.",
            });
            return;
          }
          await revokeStaffMember(apiClient, targetId, version);
        } else {
          throw err;
        }
      }
      if (!isScopeCurrent(scope)) return;
      const wasSelf = revokingMember.merchantUserId === currentUserId;
      setRevokingMember(null);
      setBanner({
        tenantId,
        tone: "success",
        title: "Staff membership revoked",
        message: "Access is revoked immediately on subsequent API requests.",
      });
      invalidateStaff();
      if (wasSelf) {
        void refreshWorkspaces();
      }
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setRevokingMember(null);
      const isLastOwner = isMerchantApiError(err) && err.code === "LAST_OWNER_CONFLICT";
      setBanner({
        tenantId,
        tone: "danger",
        title: isLastOwner ? "Cannot revoke last active OWNER" : "Could not revoke membership",
        message: isLastOwner
          ? "Workspace must retain at least one active OWNER. Invite or promote another OWNER first."
          : getMerchantErrorMessage(err),
      });
      invalidateStaff();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) setMutating(false);
    }
  }

  async function handleConfirmRevokeInvitation() {
    if (!revokingInvitation?.invitationId) return;
    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setMutating(true);
    setBanner(null);
    try {
      const targetId = revokingInvitation.invitationId;
      try {
        await revokeStaffInvitation(apiClient, targetId);
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const outcome = await requestStepUp({
            reason: `Confirm your identity to revoke the pending invitation for ${revokingInvitation.emailMasked ?? "this email"}.`,
            requiredPermission: "STAFF_ADMIN",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!outcome.ok) {
            setRevokingInvitation(null);
            setBanner({
              tenantId,
              tone: "info",
              title: "Invitation revocation cancelled",
              message: "Step-up verification was cancelled. Invitation remains pending.",
            });
            return;
          }
          await revokeStaffInvitation(apiClient, targetId);
        } else {
          throw err;
        }
      }
      if (!isScopeCurrent(scope)) return;
      setRevokingInvitation(null);
      setBanner({
        tenantId,
        tone: "success",
        title: "Invitation revoked",
        message: "The single-use invitation link can no longer be accepted.",
      });
      invalidateStaff();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setRevokingInvitation(null);
      setBanner({
        tenantId,
        tone: "danger",
        title: "Could not revoke invitation",
        message: getMerchantErrorMessage(err),
      });
      invalidateStaff();
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) setMutating(false);
    }
  }

  const members = staffQuery.data?.members ?? [];
  const invitations = invitationsQuery.data?.invitations ?? [];
  const activePerms = new Set(activeWorkspace?.effectivePermissions ?? []);

  return (
    <div className="space-y-6">
      <PageHeader
        title="Staff & permissions"
        description="Manage workspace team members, fixed RBAC roles, explicit Manager grants, and expiring single-use invitations."
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Staff" }]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Link
              to="/audit"
              className="inline-flex min-h-9 items-center rounded-[6px] border border-border bg-surface px-3 text-sm font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            >
              View audit log
            </Link>
            <Button variant="primary" size="sm" onClick={() => setInviteOpen(true)}>
              <MailPlus className="h-4 w-4" aria-hidden="true" />
              Invite staff
            </Button>
          </div>
        }
      />

      {scopedBanner ? (
        <Alert tone={scopedBanner.tone} title={scopedBanner.title}>
          {scopedBanner.message}
        </Alert>
      ) : null}

      <Alert tone="info" title="RBAC & entitlement boundary">
        Privileged changes require fresh step-up MFA and are recorded in the immutable audit log.
        Active members and pending invitations count against your plan&apos;s staff seat limit when
        sending or accepting invitations, and existing session permissions are revalidated live from
        PostgreSQL on every API call.
      </Alert>

      <SurfaceCard
        title="Team members"
        description="Active and revoked memberships in this workspace. Raw emails, credentials, and session IDs are never exposed."
        headerAction={
          <Button
            variant="outline"
            size="sm"
            onClick={() => void staffQuery.refetch()}
            disabled={staffQuery.isFetching}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Refresh
          </Button>
        }
      >
        {staffQuery.isLoading ? (
          <div className="space-y-3">
            <Skeleton className="h-10 w-full" />
            <Skeleton className="h-10 w-full" />
          </div>
        ) : staffQuery.isError ? (
          <ErrorState
            title="Could not load staff memberships"
            description={getMerchantErrorMessage(staffQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void staffQuery.refetch()}>
                Retry
              </Button>
            }
          />
        ) : members.length === 0 ? (
          <EmptyState
            title="No staff members found"
            description="Invite teammates to grant role-scoped workspace access."
          />
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full min-w-[680px] border-collapse text-left text-sm">
              <thead>
                <tr className="border-b border-border text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
                  <th scope="col" className="py-2.5 pr-4">
                    Member
                  </th>
                  <th scope="col" className="py-2.5 pr-4">
                    Role &amp; grants
                  </th>
                  <th scope="col" className="py-2.5 pr-4">
                    Status
                  </th>
                  <th scope="col" className="py-2.5 pr-4">
                    Updated
                  </th>
                  <th scope="col" className="py-2.5 text-right">
                    Actions
                  </th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {members.map((member) => {
                  const statusMeta = formatMembershipStatus(member.status);
                  const isSelf = member.merchantUserId === currentUserId;
                  const isActive = member.status === "ACTIVE";
                  return (
                    <tr key={member.membershipId} className="align-top">
                      <td className="py-3 pr-4">
                        <div className="font-medium text-ink">
                          {member.displayName ?? "Merchant staff"}
                          {isSelf ? (
                            <span className="ml-2 inline-block align-middle">
                              <Badge tone="info">You</Badge>
                            </span>
                          ) : null}
                        </div>
                        <div className="break-all font-mono text-xs text-ink-muted">
                          {member.emailMasked ?? "***"}
                        </div>
                      </td>
                      <td className="py-3 pr-4">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <Badge tone={member.systemRole === "OWNER" ? "warning" : "neutral"}>
                            {formatRoleLabel(member.systemRole)}
                          </Badge>
                          {(member.extraPermissions ?? []).map((perm) => (
                            <Badge key={perm} tone="info">
                              {perm}
                            </Badge>
                          ))}
                        </div>
                        <div className="mt-1 text-xs text-ink-muted">
                          {member.effectivePermissions?.length ?? 0} effective permission(s) · v
                          {member.version ?? 1}
                        </div>
                      </td>
                      <td className="py-3 pr-4">
                        <Badge tone={statusMeta.tone}>{statusMeta.label}</Badge>
                      </td>
                      <td className="py-3 pr-4 text-xs text-ink-muted">
                        {formatIstTimestamp(member.updatedAt)}
                      </td>
                      <td className="py-3 text-right">
                        {isActive ? (
                          <div className="flex flex-wrap justify-end gap-2">
                            <Button
                              variant="outline"
                              size="sm"
                              onClick={() => setEditingMember(member)}
                              disabled={mutating}
                            >
                              <Shield className="h-3.5 w-3.5" aria-hidden="true" />
                              Edit role
                            </Button>
                            <Button
                              variant="outline"
                              size="sm"
                              onClick={() => setRevokingMember(member)}
                              disabled={mutating}
                            >
                              <UserMinus className="h-3.5 w-3.5" aria-hidden="true" />
                              Revoke
                            </Button>
                          </div>
                        ) : (
                          <span className="text-xs text-ink-muted">No actions</span>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </SurfaceCard>

      <SurfaceCard
        title="Invitations"
        description="Single-use expiring invitations (masked emails only; raw tokens are never stored or displayed). Resending requires revoking an active pending invite and sending a new one."
        headerAction={
          <Button
            variant="outline"
            size="sm"
            onClick={() => void invitationsQuery.refetch()}
            disabled={invitationsQuery.isFetching}
          >
            <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
            Refresh
          </Button>
        }
      >
        {invitationsQuery.isLoading ? (
          <div className="space-y-3">
            <Skeleton className="h-10 w-full" />
          </div>
        ) : invitationsQuery.isError ? (
          <ErrorState
            title="Could not load staff invitations"
            description={getMerchantErrorMessage(invitationsQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void invitationsQuery.refetch()}>
                Retry
              </Button>
            }
          />
        ) : invitations.length === 0 ? (
          <EmptyState
            title="No staff invitations"
            description="Pending, accepted, expired, and revoked invitations will appear here."
          />
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full min-w-[640px] border-collapse text-left text-sm">
              <thead>
                <tr className="border-b border-border text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
                  <th scope="col" className="py-2.5 pr-4">
                    Recipient (masked)
                  </th>
                  <th scope="col" className="py-2.5 pr-4">
                    Role &amp; grants
                  </th>
                  <th scope="col" className="py-2.5 pr-4">
                    Status
                  </th>
                  <th scope="col" className="py-2.5 pr-4">
                    Expires
                  </th>
                  <th scope="col" className="py-2.5 text-right">
                    Actions
                  </th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {invitations.map((inv) => {
                  const statusMeta = formatInvitationStatus(inv.status);
                  const canRevoke = inv.status === "PENDING";
                  return (
                    <tr key={inv.invitationId} className="align-top">
                      <td className="break-all py-3 pr-4 font-mono text-xs text-ink">
                        {inv.emailMasked ?? "***"}
                      </td>
                      <td className="py-3 pr-4">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <Badge tone="neutral">{formatRoleLabel(inv.systemRole)}</Badge>
                          {(inv.extraPermissions ?? []).map((perm) => (
                            <Badge key={perm} tone="info">
                              {perm}
                            </Badge>
                          ))}
                        </div>
                      </td>
                      <td className="py-3 pr-4">
                        <Badge tone={statusMeta.tone}>{statusMeta.label}</Badge>
                      </td>
                      <td className="py-3 pr-4 text-xs text-ink-muted">
                        {formatIstTimestamp(inv.expiresAt)}
                      </td>
                      <td className="py-3 text-right">
                        {canRevoke ? (
                          <Button
                            variant="outline"
                            size="sm"
                            onClick={() => setRevokingInvitation(inv)}
                            disabled={mutating}
                          >
                            Revoke
                          </Button>
                        ) : (
                          <span className="text-xs text-ink-muted">No actions</span>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </SurfaceCard>

      <SurfaceCard
        title="Your effective permissions"
        description="Read-only summary of canonical permission identifiers granted to your current role."
        headerAction={
          <Button
            variant="outline"
            size="sm"
            aria-expanded={showMatrix}
            onClick={() => setShowMatrix((prev) => !prev)}
          >
            {showMatrix ? "Hide summary" : "Show summary"}
          </Button>
        }
      >
        {showMatrix ? (
          <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
            {PERMISSION_GROUPS.map((group) => (
              <div
                key={group.title}
                className="rounded-[6px] border border-border bg-surface-subtle p-4"
              >
                <h3 className="text-sm font-semibold text-ink">{group.title}</h3>
                <ul className="mt-2 space-y-1.5">
                  {group.permissions.map((perm) => (
                    <li key={perm} className="flex items-center justify-between gap-2 text-xs">
                      <span className="break-all font-mono text-ink">{perm}</span>
                      <Badge tone={activePerms.has(perm) ? "success" : "neutral"}>
                        {activePerms.has(perm) ? "Granted" : "Not granted"}
                      </Badge>
                    </li>
                  ))}
                </ul>
              </div>
            ))}
          </div>
        ) : (
          <p className="text-sm text-ink-muted">
            Current role: <strong>{formatRoleLabel(activeWorkspace?.systemRole)}</strong> (
            {activePerms.size} effective permission identifier(s)).
          </p>
        )}
      </SurfaceCard>

      <InviteStaffDialog
        open={inviteOpen}
        onClose={() => setInviteOpen(false)}
        onInvited={(created) => {
          setInviteOpen(false);
          setBanner({
            tenantId,
            tone: "success",
            title: "Staff invitation created",
            message: `Invitation created for ${created.emailMasked ?? "recipient"} as ${formatRoleLabel(created.systemRole)}. Expires ${formatIstTimestamp(created.expiresAt)}.`,
          });
          invalidateStaff();
        }}
      />

      <EditStaffRoleDialog
        member={editingMember}
        isSelf={editingMember?.merchantUserId === currentUserId}
        onClose={() => setEditingMember(null)}
        onUpdated={(updated) => {
          setEditingMember(null);
          const wasSelf = updated.merchantUserId === currentUserId;
          setBanner({
            tenantId,
            tone: "success",
            title: "Staff role updated",
            message: `${updated.displayName ?? "Staff member"} is now ${formatRoleLabel(updated.systemRole)} (v${updated.version ?? 1}).`,
          });
          invalidateStaff();
          if (wasSelf) {
            void refreshWorkspaces();
          }
        }}
      />

      <ConfirmDialog
        open={Boolean(revokingMember)}
        onClose={() => setRevokingMember(null)}
        onConfirm={() => void handleConfirmRevokeMember()}
        title={`Revoke access for ${revokingMember?.displayName ?? "staff member"}?`}
        description="Revoking immediately terminates workspace authorization on subsequent requests. The server blocks revoking the last active OWNER. Step-up MFA is required."
        confirmLabel="Revoke membership"
        destructive
        loading={mutating}
      />

      <ConfirmDialog
        open={Boolean(revokingInvitation)}
        onClose={() => setRevokingInvitation(null)}
        onConfirm={() => void handleConfirmRevokeInvitation()}
        title="Revoke pending staff invitation?"
        description={`The invitation sent to ${revokingInvitation?.emailMasked ?? "this email"} will be invalidated permanently. Step-up MFA is required.`}
        confirmLabel="Revoke invitation"
        destructive
        loading={mutating}
      />
    </div>
  );
}
