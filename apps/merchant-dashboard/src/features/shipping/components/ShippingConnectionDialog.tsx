import { useState } from "react";
import { Eye, EyeOff, RefreshCw } from "lucide-react";
import type { ShippingConnectionView, ShippingMode } from "@commerceos/api-client";
import { Alert, Badge, Button, Checkbox, Dialog, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useStepUp } from "../../mfa/StepUpContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { configureOrRotateShippingConnection, getShippingConnection } from "../api/shipping-api";
import {
  formatShippingModeLabel,
  type ShippingConnectionFormState,
  validateShippingConnectionForm,
} from "../validation/shipping-validation";

export interface ShippingConnectionDialogProps {
  readonly open: boolean;
  readonly mode: ShippingMode;
  readonly existingConnection: ShippingConnectionView | null;
  readonly onClose: () => void;
  readonly onSaved: (saved: ShippingConnectionView, action: "configured" | "rotated") => void;
}

export function ShippingConnectionDialog({
  open,
  mode,
  existingConnection,
  onClose,
  onSaved,
}: ShippingConnectionDialogProps) {
  if (!open) return null;
  return (
    <ShippingConnectionDialogContent
      key={`${mode}-${existingConnection?.id ?? "new"}-${existingConnection?.version ?? 0}`}
      mode={mode}
      existingConnection={existingConnection}
      onClose={onClose}
      onSaved={onSaved}
    />
  );
}

function ShippingConnectionDialogContent({
  mode,
  existingConnection,
  onClose,
  onSaved,
}: Omit<ShippingConnectionDialogProps, "open">) {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [currentConnection, setCurrentConnection] = useState<ShippingConnectionView | null>(
    existingConnection,
  );
  const [form, setForm] = useState<ShippingConnectionFormState>(() => ({
    externalAccountId: existingConnection?.externalAccountId ?? "",
    pickupLocationName: existingConnection?.pickupLocationName ?? "",
    apiEmail: "",
    apiPassword: "",
    webhookSecret: "",
    acknowledgeLiveRisk: false,
  }));
  const [showPassword, setShowPassword] = useState(false);
  const [showWebhookSecret, setShowWebhookSecret] = useState(false);
  const [clientErrors, setClientErrors] = useState<Record<string, string>>({});
  const [serverErrors, setServerErrors] = useState<Record<string, string>>({});
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [conflictDetected, setConflictDetected] = useState(false);
  const [saving, setSaving] = useState(false);
  const [reloading, setReloading] = useState(false);

  const isRotating = currentConnection?.status === "ACTIVE" && Boolean(currentConnection.id);
  const isLive = mode === "LIVE";

  function clearSecretsAndClose() {
    setForm((prev) => ({
      ...prev,
      apiEmail: "",
      apiPassword: "",
      webhookSecret: "",
      acknowledgeLiveRisk: false,
    }));
    setShowPassword(false);
    setShowWebhookSecret(false);
    onClose();
  }

  function updateField<K extends keyof ShippingConnectionFormState>(
    key: K,
    value: ShippingConnectionFormState[K],
  ) {
    setForm((prev) => ({ ...prev, [key]: value }));
    setClientErrors((prev) => {
      if (!(key in prev)) return prev;
      const next = { ...prev };
      delete next[key];
      return next;
    });
    setServerErrors((prev) => {
      if (!(key in prev)) return prev;
      const next = { ...prev };
      delete next[key];
      return next;
    });
    setSubmitError(null);
  }

  async function handleReloadLatest() {
    if (!currentConnection?.id) return;
    const scope = captureRequestScope();
    setReloading(true);
    setSubmitError(null);
    try {
      const fresh = await getShippingConnection(apiClient, currentConnection.id);
      if (!isScopeCurrent(scope)) return;
      setCurrentConnection(fresh);
      setForm((prev) => ({
        ...prev,
        externalAccountId: fresh.externalAccountId ?? prev.externalAccountId,
        pickupLocationName: fresh.pickupLocationName ?? prev.pickupLocationName,
        apiEmail: "",
        apiPassword: "",
        webhookSecret: "",
      }));
      setConflictDetected(false);
      setClientErrors({});
      setServerErrors({});
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setSubmitError(getMerchantErrorMessage(err));
    } finally {
      if (isScopeCurrent(scope)) setReloading(false);
    }
  }

  async function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    setSubmitError(null);
    setServerErrors({});

    const validationErrors = validateShippingConnectionForm(form, mode);
    if (Object.keys(validationErrors).length > 0) {
      setClientErrors(validationErrors);
      return;
    }
    setClientErrors({});

    const payload = {
      provider: "SHIPROCKET" as const,
      mode,
      externalAccountId: form.externalAccountId.trim(),
      pickupLocationName: form.pickupLocationName.trim(),
      apiEmail: form.apiEmail.trim().toLowerCase(),
      apiPassword: form.apiPassword,
      ...(form.webhookSecret.trim() ? { webhookSecret: form.webhookSecret.trim() } : {}),
    };
    const ifMatchVersion = isRotating ? (currentConnection?.version ?? 1) : undefined;

    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setSaving(true);
    try {
      let saved;
      try {
        saved = await configureOrRotateShippingConnection(apiClient, payload, ifMatchVersion);
      } catch (err) {
        if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
          const outcome = await requestStepUp({
            reason: `Confirm your identity to ${isRotating ? "rotate" : "configure"} Shiprocket ${mode} credentials.`,
            requiredPermission: "INTEGRATIONS_MANAGE",
            forceFresh: true,
          });
          if (!isScopeCurrent(scope)) return;
          if (!outcome.ok) {
            setForm((prev) => ({
              ...prev,
              apiEmail: "",
              apiPassword: "",
              webhookSecret: "",
            }));
            throw new Error(
              outcome.reason === "CANCELLED"
                ? "Step-up verification cancelled. Credential fields were cleared and no changes were saved."
                : "Step-up verification could not be completed. Credential fields were cleared.",
              { cause: err },
            );
          }
          saved = await configureOrRotateShippingConnection(apiClient, payload, ifMatchVersion);
        } else {
          throw err;
        }
      }
      if (!isScopeCurrent(scope)) return;
      setForm({
        externalAccountId: "",
        pickupLocationName: "",
        apiEmail: "",
        apiPassword: "",
        webhookSecret: "",
        acknowledgeLiveRisk: false,
      });
      setShowPassword(false);
      setShowWebhookSecret(false);
      onSaved(saved, isRotating ? "rotated" : "configured");
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err)) {
        if (err.kind === "PRECONDITION_FAILED" || err.status === 412) {
          setConflictDetected(true);
          setSubmitError(
            "This shipping connection changed elsewhere (stale version). Reload before rotating credentials.",
          );
        } else {
          setServerErrors({ ...err.fieldErrors });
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

  const fieldError = (key: string) => clientErrors[key] ?? serverErrors[key];

  return (
    <Dialog
      open
      onClose={clearSecretsAndClose}
      title={
        isRotating
          ? `Rotate Shiprocket ${mode} credentials`
          : `Configure Shiprocket ${formatShippingModeLabel(mode)}`
      }
      description="Courier credentials are envelope-encrypted at rest and never re-exposed. Unresolved external shipping operations block changing externalAccountId."
      className="max-w-xl"
      footer={
        <>
          <Button variant="outline" onClick={clearSecretsAndClose} disabled={saving}>
            Cancel
          </Button>
          <Button type="submit" form="shipping-connection-form" variant="primary" loading={saving}>
            {isRotating ? "Rotate credentials" : `Save ${mode} credentials`}
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        <div className="flex flex-wrap items-center gap-2">
          <Badge tone={isLive ? "warning" : "info"}>
            {isLive ? "MODE: LIVE — Production" : "MODE: TEST — Sandbox"}
          </Badge>
          {isRotating ? (
            <Badge tone="neutral">
              Record v{currentConnection?.version ?? 1} · Creds v
              {currentConnection?.credentialVersion ?? 1}
            </Badge>
          ) : null}
        </div>

        {isLive ? (
          <Alert tone="warning" title="Live courier credentials">
            Saving LIVE keys affects real courier bookings and pickups. Fresh step-up MFA is
            required.
          </Alert>
        ) : null}

        {conflictDetected ? (
          <Alert
            tone="warning"
            title="Connection version conflict"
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
            Another update changed this connection. Reload to refresh the record version and
            re-enter credentials.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Could not save shipping credentials">
            {submitError}
          </Alert>
        ) : null}

        <form
          id="shipping-connection-form"
          onSubmit={(event) => void handleSubmit(event)}
          noValidate
          autoComplete="off"
          className="space-y-4"
        >
          <Field
            label="External Shiprocket account ID"
            id="ship-external-account-id"
            required
            error={fieldError("externalAccountId")}
          >
            <Input
              value={form.externalAccountId}
              onChange={(e) => updateField("externalAccountId", e.target.value)}
              maxLength={128}
              autoComplete="off"
              spellCheck={false}
              placeholder="sr_acct_01"
              className="font-mono"
            />
          </Field>

          <Field
            label="Pickup location name"
            id="ship-pickup-location"
            required
            description="Must match the pickup location configured in your Shiprocket account."
            error={fieldError("pickupLocationName")}
          >
            <Input
              value={form.pickupLocationName}
              onChange={(e) => updateField("pickupLocationName", e.target.value)}
              maxLength={128}
              placeholder="Primary"
            />
          </Field>

          <Field
            label="Shiprocket API email"
            id="ship-api-email"
            required
            description="Stored encrypted and shown masked afterward."
            error={fieldError("apiEmail")}
          >
            <Input
              type="email"
              value={form.apiEmail}
              onChange={(e) => updateField("apiEmail", e.target.value)}
              maxLength={128}
              autoComplete="off"
              spellCheck={false}
              placeholder="api-user@example.in"
            />
          </Field>

          <Field
            label="Shiprocket API password"
            id="ship-api-password"
            required
            description="8 to 128 characters. Never re-displayed after saving. Paste is enabled."
            error={fieldError("apiPassword")}
          >
            <div className="flex items-center gap-2">
              <Input
                type={showPassword ? "text" : "password"}
                value={form.apiPassword}
                onChange={(e) => updateField("apiPassword", e.target.value)}
                maxLength={128}
                autoComplete="new-password"
                spellCheck={false}
                placeholder="Enter API password"
                className="font-mono"
              />
              <Button
                type="button"
                variant="outline"
                size="icon"
                aria-label={showPassword ? "Hide API password" : "Show API password"}
                aria-pressed={showPassword}
                onClick={() => setShowPassword((prev) => !prev)}
              >
                {showPassword ? (
                  <EyeOff className="h-4 w-4" aria-hidden="true" />
                ) : (
                  <Eye className="h-4 w-4" aria-hidden="true" />
                )}
              </Button>
            </div>
          </Field>

          <Field
            label="Webhook secret"
            id="ship-webhook-secret"
            description={
              isRotating
                ? "Optional on rotation. Leave blank to keep existing webhook secret with grace window."
                : "Optional (12 to 128 chars) to authenticate Shiprocket tracking webhooks."
            }
            error={fieldError("webhookSecret")}
          >
            <div className="flex items-center gap-2">
              <Input
                type={showWebhookSecret ? "text" : "password"}
                value={form.webhookSecret}
                onChange={(e) => updateField("webhookSecret", e.target.value)}
                maxLength={128}
                autoComplete="new-password"
                spellCheck={false}
                placeholder={
                  isRotating ? "Leave blank to retain current" : "Optional webhook secret"
                }
                className="font-mono"
              />
              <Button
                type="button"
                variant="outline"
                size="icon"
                aria-label={showWebhookSecret ? "Hide webhook secret" : "Show webhook secret"}
                aria-pressed={showWebhookSecret}
                onClick={() => setShowWebhookSecret((prev) => !prev)}
              >
                {showWebhookSecret ? (
                  <EyeOff className="h-4 w-4" aria-hidden="true" />
                ) : (
                  <Eye className="h-4 w-4" aria-hidden="true" />
                )}
              </Button>
            </div>
          </Field>

          {isLive ? (
            <div className="rounded-[6px] border border-warning/30 bg-warning-bg p-3">
              <Checkbox
                id="ship-ack-live"
                checked={form.acknowledgeLiveRisk}
                onChange={(e) => updateField("acknowledgeLiveRisk", e.target.checked)}
                label="I confirm these are LIVE Shiprocket credentials for this workspace"
                error={fieldError("acknowledgeLiveRisk")}
              />
            </div>
          ) : null}
        </form>
      </div>
    </Dialog>
  );
}
