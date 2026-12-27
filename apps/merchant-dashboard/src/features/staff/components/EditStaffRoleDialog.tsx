import { useState } from "react";
import { RefreshCw } from "lucide-react";
import type {
  GrantableExtraPermission,
  StaffMemberSummary,
  SystemRole,
} from "@commerceos/api-client";
import { Alert, Badge, Button, Checkbox, Dialog, Field, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useStepUp } from "../../mfa/StepUpContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { listStaffMembers, updateStaffMemberRole } from "../api/staff-api";
import {
  GRANTABLE_EXTRA_OPTIONS,
  SYSTEM_ROLE_OPTIONS,
  roleRequiresMfa,
} from "../validation/staff-validation";

export interface EditStaffRoleDialogProps {
  readonly member: StaffMemberSummary | null;
  readonly isSelf: boolean;
  readonly onClose: () => void;
  readonly onUpdated: (updated: StaffMemberSummary) => void;
}

export function EditStaffRoleDialog({
  member,
  isSelf,
  onClose,
  onUpdated,
}: EditStaffRoleDialogProps) {
  if (!member) return null;
  return (
    <EditStaffRoleDialogContent
      key={`${member.membershipId}-${member.version}`}
      member={member}
      isSelf={isSelf}
      onClose={onClose}
      onUpdated={onUpdated}
    />
  );
}

function toGrantable(list?: readonly string[]): GrantableExtraPermission[] {
  if (!list) return [];
  return list.filter(
    (item): item is GrantableExtraPermission =>
      item === "REFUND_INITIATE" || item === "FINANCE_EXPORT" || item === "THEME_PUBLISH",
  );
}

function EditStaffRoleDialogContent({
  member,
  isSelf,
  onClose,
  onUpdated,
}: {
  readonly member: StaffMemberSummary;
  readonly isSelf: boolean;
  readonly onClose: () => void;
  readonly onUpdated: (updated: StaffMemberSummary) => void;
}) {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [currentMember, setCurrentMember] = useState<StaffMemberSummary>(member);
  const [systemRole, setSystemRole] = useState<SystemRole>(member.systemRole ?? "CATALOG");
  const [extraPermissions, setExtraPermissions] = useState<GrantableExtraPermission[]>(() =>
    toGrantable(member.extraPermissions),
  );
  const [conflictDetected, setConflictDetected] = useState(false);
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [reloading, setReloading] = useState(false);

  const selectedRole = SYSTEM_ROLE_OPTIONS.find((item) => item.value === systemRole);
  const mfaMandatory = roleRequiresMfa(
    systemRole,
    systemRole === "MANAGER" ? extraPermissions : [],
  );

  function toggleExtra(perm: GrantableExtraPermission, checked: boolean) {
    setExtraPermissions((prev) =>
      checked ? (prev.includes(perm) ? prev : [...prev, perm]) : prev.filter((p) => p !== perm),
    );
    setSubmitError(null);
  }

  async function handleReloadLatest() {
    const scope = captureRequestScope();
    setReloading(true);
    setSubmitError(null);
    try {
      const list = await listStaffMembers(apiClient);
      if (!isScopeCurrent(scope)) return;
      const fresh = list.members?.find((m) => m.membershipId === currentMember.membershipId);
      if (!fresh) {
        setSubmitError("This membership could not be reloaded.");
        return;
      }
      setCurrentMember(fresh);
      setSystemRole(fresh.systemRole ?? "CATALOG");
      setExtraPermissions(toGrantable(fresh.extraPermissions));
      setConflictDetected(false);
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setSubmitError(getMerchantErrorMessage(err));
    } finally {
      if (isScopeCurrent(scope)) setReloading(false);
    }
  }

  async function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    if (!currentMember.membershipId) return;
    setSubmitError(null);

    const payload = {
      systemRole,
      extraPermissions: systemRole === "MANAGER" ? extraPermissions : [],
    };
    const version = currentMember.version ?? 1;

    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setSaving(true);
    try {
      let updated: StaffMemberSummary;
      try {
        updated = await updateStaffMemberRole(
          apiClient,
          currentMember.membershipId,
          version,
          payload,
        );
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const outcome = await requestStepUp({
            reason: `Confirm your identity to update role permissions for ${currentMember.displayName ?? "this staff member"}.`,
            requiredPermission: "STAFF_ADMIN",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!outcome.ok) {
            throw new Error(
              outcome.reason === "CANCELLED"
                ? "Step-up verification cancelled. No permission changes were saved."
                : "Step-up verification could not be completed. No permission changes were saved.",
              { cause: err },
            );
          }
          updated = await updateStaffMemberRole(
            apiClient,
            currentMember.membershipId,
            version,
            payload,
          );
        } else {
          throw err;
        }
      }
      if (!isScopeCurrent(scope)) return;
      onUpdated(updated);
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err)) {
        if (err.kind === "PRECONDITION_FAILED" || err.status === 412) {
          setConflictDetected(true);
          setSubmitError(
            "This membership changed elsewhere (stale version). Reload before saving role updates.",
          );
        } else if (err.code === "LAST_OWNER_CONFLICT") {
          setSubmitError(
            "Workspace must retain at least one active OWNER. Promote another staff member to OWNER before changing this role.",
          );
        } else {
          setSubmitError(getMerchantErrorMessage(err));
        }
      } else if (err instanceof Error && err.message.startsWith("Step-up verification")) {
        setSubmitError(err.message);
      } else {
        setSubmitError(getMerchantErrorMessage(err));
      }
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) setSaving(false);
    }
  }

  return (
    <Dialog
      open
      onClose={onClose}
      title="Edit role & permissions"
      description={`${currentMember.displayName ?? "Merchant staff"} · ${currentMember.emailMasked ?? "***"}`}
      className="max-w-lg"
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={saving}>
            Cancel
          </Button>
          <Button type="submit" form="edit-staff-role-form" variant="primary" loading={saving}>
            Save changes
          </Button>
        </>
      }
    >
      <form
        id="edit-staff-role-form"
        onSubmit={(event) => void handleSubmit(event)}
        noValidate
        className="space-y-4"
      >
        <div className="flex flex-wrap items-center gap-2">
          <Badge tone="neutral">Record v{currentMember.version ?? 1}</Badge>
          {isSelf ? <Badge tone="info">Your membership</Badge> : null}
        </div>

        {isSelf && systemRole !== "OWNER" ? (
          <Alert tone="warning" title="Self-demotion warning">
            Demoting yourself removes your Staff Admin access immediately after saving. The server
            blocks this if you are the last active OWNER.
          </Alert>
        ) : null}

        {conflictDetected ? (
          <Alert
            tone="warning"
            title="Membership version conflict"
            action={
              <Button
                variant="outline"
                size="sm"
                loading={reloading}
                onClick={() => void handleReloadLatest()}
              >
                <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
                Reload latest
              </Button>
            }
          >
            Another update changed this membership. Reload to inspect the latest version before
            retrying.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Could not update membership">
            {submitError}
          </Alert>
        ) : null}

        <Field label="Role" id="edit-staff-role" required description={selectedRole?.summary}>
          <Select
            value={systemRole}
            onChange={(e) => {
              const nextRole = e.target.value as SystemRole;
              setSystemRole(nextRole);
              if (nextRole !== "MANAGER") {
                setExtraPermissions([]);
              }
              setSubmitError(null);
            }}
          >
            {SYSTEM_ROLE_OPTIONS.map((role) => (
              <option key={role.value} value={role.value}>
                {role.label}
              </option>
            ))}
          </Select>
        </Field>

        {systemRole === "MANAGER" ? (
          <fieldset className="space-y-2 rounded-[6px] border border-border bg-surface-subtle p-3">
            <legend className="px-1 text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
              Explicit extra permissions (Manager only)
            </legend>
            {GRANTABLE_EXTRA_OPTIONS.map((opt) => (
              <Checkbox
                key={opt.value}
                checked={extraPermissions.includes(opt.value)}
                onChange={(e) => toggleExtra(opt.value, e.target.checked)}
                label={`${opt.label} (${opt.value})`}
                description={opt.description}
              />
            ))}
          </fieldset>
        ) : null}

        {mfaMandatory ? (
          <Alert tone="info" title="Mandatory MFA applies">
            This role or permission set requires an enrolled authenticator app on every workspace
            request.
          </Alert>
        ) : null}
      </form>
    </Dialog>
  );
}
