import { useState } from "react";
import type {
  CreateInvitationResult,
  GrantableExtraPermission,
  SystemRole,
} from "@commerceos/api-client";
import { Alert, Button, Checkbox, Dialog, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useStepUp } from "../../mfa/StepUpContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { createStaffInvitation } from "../api/staff-api";
import {
  GRANTABLE_EXTRA_OPTIONS,
  SYSTEM_ROLE_OPTIONS,
  roleRequiresMfa,
  validateInvitationEmail,
} from "../validation/staff-validation";

export interface InviteStaffDialogProps {
  readonly open: boolean;
  readonly onClose: () => void;
  readonly onInvited: (result: CreateInvitationResult) => void;
}

export function InviteStaffDialog({ open, onClose, onInvited }: InviteStaffDialogProps) {
  if (!open) return null;
  return <InviteStaffDialogContent onClose={onClose} onInvited={onInvited} />;
}

function InviteStaffDialogContent({ onClose, onInvited }: Omit<InviteStaffDialogProps, "open">) {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [email, setEmail] = useState("");
  const [systemRole, setSystemRole] = useState<SystemRole>("CATALOG");
  const [extraPermissions, setExtraPermissions] = useState<GrantableExtraPermission[]>([]);
  const [clientErrors, setClientErrors] = useState<Record<string, string>>({});
  const [serverErrors, setServerErrors] = useState<Record<string, string>>({});
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);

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

  async function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    setSubmitError(null);
    setServerErrors({});

    const emailErr = validateInvitationEmail(email);
    if (emailErr) {
      setClientErrors({ email: emailErr });
      return;
    }
    setClientErrors({});

    const payload = {
      email: email.trim().toLowerCase(),
      systemRole,
      ...(systemRole === "MANAGER" && extraPermissions.length > 0 ? { extraPermissions } : {}),
    };

    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setSaving(true);
    try {
      let created: CreateInvitationResult;
      try {
        created = await createStaffInvitation(apiClient, payload);
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const outcome = await requestStepUp({
            reason: `Confirm your identity to invite a ${systemRole} team member.`,
            requiredPermission: "STAFF_ADMIN",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!outcome.ok) {
            throw new Error(
              outcome.reason === "CANCELLED"
                ? "Step-up verification cancelled. No invitation was created."
                : "Step-up verification could not be completed. No invitation was created.",
              { cause: err },
            );
          }
          created = await createStaffInvitation(apiClient, payload);
        } else {
          throw err;
        }
      }
      if (!isScopeCurrent(scope)) return;
      onInvited(created);
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err)) {
        setServerErrors({ ...err.fieldErrors });
        setSubmitError(getMerchantErrorMessage(err));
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
      title="Invite staff member"
      description="Creates an expiring, single-use invitation bound to the invited email address. Fresh step-up MFA is required."
      className="max-w-lg"
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={saving}>
            Cancel
          </Button>
          <Button type="submit" form="invite-staff-form" variant="primary" loading={saving}>
            Send invitation
          </Button>
        </>
      }
    >
      <form
        id="invite-staff-form"
        onSubmit={(event) => void handleSubmit(event)}
        noValidate
        className="space-y-4"
      >
        {submitError ? (
          <Alert tone="danger" title="Could not create invitation">
            {submitError}
          </Alert>
        ) : null}

        <Field
          label="Work email"
          id="invite-staff-email"
          required
          error={clientErrors.email ?? serverErrors.email}
        >
          <Input
            type="email"
            value={email}
            onChange={(e) => {
              setEmail(e.target.value);
              setClientErrors({});
              setSubmitError(null);
            }}
            maxLength={320}
            autoComplete="off"
            placeholder="teammate@example.in"
          />
        </Field>

        <Field
          label="Role"
          id="invite-staff-role"
          required
          description={selectedRole?.summary}
          error={serverErrors.systemRole}
        >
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
              Optional extra permissions (Manager only)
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
          <Alert tone="info" title="Mandatory MFA enrollment">
            The invited user will be required to enroll an authenticator app before accessing this
            workspace.
          </Alert>
        ) : null}

        <Alert tone="neutral" title="Notification delivery note">
          Invitation records are stored with SHA-256 token digests only. Outbound email delivery
          verification remains externally pending (
          <span className="break-all font-mono text-xs">
            REAL_NOTIFICATION_SENDER_VERIFICATION_PENDING
          </span>
          ).
        </Alert>
      </form>
    </Dialog>
  );
}
