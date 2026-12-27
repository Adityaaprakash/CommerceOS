import { useState } from "react";
import { Eye, EyeOff, RefreshCw } from "lucide-react";
import type { PaymentConnectionView, PaymentMode } from "@commerceos/api-client";
import { Alert, Badge, Button, Checkbox, Dialog, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useStepUp } from "../../mfa/StepUpContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { configureOrRotatePaymentConnection, getPaymentConnection } from "../api/payments-api";
import {
  formatPaymentModeLabel,
  type PaymentConnectionFormState,
  validatePaymentConnectionForm,
} from "../validation/payments-validation";

export interface PaymentConnectionDialogProps {
  readonly open: boolean;
  readonly mode: PaymentMode;
  readonly existingConnection: PaymentConnectionView | null;
  readonly onClose: () => void;
  readonly onSaved: (saved: PaymentConnectionView, action: "configured" | "rotated") => void;
}

export function PaymentConnectionDialog({
  open,
  mode,
  existingConnection,
  onClose,
  onSaved,
}: PaymentConnectionDialogProps) {
  if (!open) {
    return null;
  }
  return (
    <PaymentConnectionDialogContent
      key={`${mode}-${existingConnection?.id ?? "new"}-${existingConnection?.version ?? 0}`}
      mode={mode}
      existingConnection={existingConnection}
      onClose={onClose}
      onSaved={onSaved}
    />
  );
}

function PaymentConnectionDialogContent({
  mode,
  existingConnection,
  onClose,
  onSaved,
}: Omit<PaymentConnectionDialogProps, "open">) {
  const { apiClient } = useMerchantRuntime();
  const { requestStepUp } = useStepUp();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [currentConnection, setCurrentConnection] = useState<PaymentConnectionView | null>(
    existingConnection,
  );
  const [form, setForm] = useState<PaymentConnectionFormState>(() => ({
    externalAccountId: existingConnection?.externalAccountId ?? "",
    keyId: "",
    keySecret: "",
    webhookSecret: "",
    acknowledgeLiveRisk: false,
  }));
  const [showKeySecret, setShowKeySecret] = useState(false);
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
      keyId: "",
      keySecret: "",
      webhookSecret: "",
      acknowledgeLiveRisk: false,
    }));
    setShowKeySecret(false);
    setShowWebhookSecret(false);
    onClose();
  }

  function updateField<K extends keyof PaymentConnectionFormState>(
    key: K,
    value: PaymentConnectionFormState[K],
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
      const fresh = await getPaymentConnection(apiClient, currentConnection.id);
      if (!isScopeCurrent(scope)) return;
      setCurrentConnection(fresh);
      setForm((prev) => ({
        ...prev,
        externalAccountId: fresh.externalAccountId ?? prev.externalAccountId,
        keyId: "",
        keySecret: "",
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

  async function submitWithPayload(
    scope: ReturnType<typeof captureRequestScope>,
    payload: {
      provider: "RAZORPAY";
      mode: PaymentMode;
      externalAccountId: string;
      keyId: string;
      keySecret: string;
      webhookSecret?: string;
    },
    ifMatchVersion: number | undefined,
  ) {
    try {
      return await configureOrRotatePaymentConnection(apiClient, payload, ifMatchVersion);
    } catch (err) {
      if (isMerchantApiError(err) && err.kind === "MFA_STEP_UP_REQUIRED") {
        const outcome = await requestStepUp({
          reason: `Confirm your identity to ${isRotating ? "rotate" : "configure"} Razorpay ${mode} credentials.`,
          requiredPermission: "INTEGRATIONS_MANAGE",
          forceFresh: true,
        });
        if (!isScopeCurrent(scope)) {
          return null;
        }
        if (!outcome.ok) {
          // Clear plaintext credentials on cancelled/aborted MFA challenge.
          setForm((prev) => ({
            ...prev,
            keyId: "",
            keySecret: "",
            webhookSecret: "",
          }));
          throw new Error(
            outcome.reason === "CANCELLED"
              ? "Step-up verification cancelled. Secret fields were cleared and no changes were saved."
              : "Step-up verification could not be completed. Secret fields were cleared.",
            { cause: err },
          );
        }
        return await configureOrRotatePaymentConnection(apiClient, payload, ifMatchVersion);
      }
      throw err;
    }
  }

  async function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    setSubmitError(null);
    setServerErrors({});

    const validationErrors = validatePaymentConnectionForm(form, mode);
    if (Object.keys(validationErrors).length > 0) {
      setClientErrors(validationErrors);
      return;
    }
    setClientErrors({});

    const payload = {
      provider: "RAZORPAY" as const,
      mode,
      externalAccountId: form.externalAccountId.trim(),
      keyId: form.keyId.trim(),
      keySecret: form.keySecret.trim(),
      ...(form.webhookSecret.trim() ? { webhookSecret: form.webhookSecret.trim() } : {}),
    };
    const ifMatchVersion = isRotating ? (currentConnection?.version ?? 1) : undefined;

    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setSaving(true);
    try {
      const saved = await submitWithPayload(scope, payload, ifMatchVersion);
      if (!saved || !isScopeCurrent(scope)) {
        return;
      }
      setForm({
        externalAccountId: "",
        keyId: "",
        keySecret: "",
        webhookSecret: "",
        acknowledgeLiveRisk: false,
      });
      setShowKeySecret(false);
      setShowWebhookSecret(false);
      onSaved(saved, isRotating ? "rotated" : "configured");
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err)) {
        if (err.kind === "PRECONDITION_FAILED" || err.status === 412) {
          setConflictDetected(true);
          setSubmitError(
            "This connection changed elsewhere (stale version). Reload the latest version before rotating credentials.",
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
      if (isScopeCurrent(scope)) {
        setSaving(false);
      }
    }
  }

  const fieldError = (key: string) => clientErrors[key] ?? serverErrors[key];

  return (
    <Dialog
      open
      onClose={clearSecretsAndClose}
      title={
        isRotating
          ? `Rotate Razorpay ${mode} credentials`
          : `Configure Razorpay ${formatPaymentModeLabel(mode)}`
      }
      description="Credentials are transmitted over HTTPS/same-origin API, envelope-encrypted at rest, and never returned to the browser. Existing secrets are not pre-filled."
      className="max-w-xl"
      footer={
        <>
          <Button variant="outline" onClick={clearSecretsAndClose} disabled={saving}>
            Cancel
          </Button>
          <Button type="submit" form="payment-connection-form" variant="primary" loading={saving}>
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
          <Alert tone="warning" title="Live payment credentials">
            Saving LIVE keys changes real production checkout processing for this workspace. Fresh
            authenticator step-up verification is required.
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
          <Alert tone="danger" title="Could not save payment credentials">
            {submitError}
          </Alert>
        ) : null}

        <form
          id="payment-connection-form"
          onSubmit={(event) => void handleSubmit(event)}
          noValidate
          autoComplete="off"
          className="space-y-4"
        >
          <Field
            label="External Razorpay account ID"
            id="pay-external-account-id"
            required
            description={
              isRotating
                ? "Changing this identifier is blocked while unresolved payment attempts or refunds exist."
                : "4 to 128 letters, digits, hyphens, or underscores (for example, acc_KitroomTest01)."
            }
            error={fieldError("externalAccountId")}
          >
            <Input
              value={form.externalAccountId}
              onChange={(e) => updateField("externalAccountId", e.target.value)}
              maxLength={128}
              autoComplete="off"
              spellCheck={false}
              placeholder="acc_merchant_01"
              className="font-mono"
            />
          </Field>

          <Field
            label={`Razorpay ${mode} Key ID`}
            id="pay-key-id"
            required
            description={`Must start with ${mode === "TEST" ? "rzp_test_" : "rzp_live_"}. Paste is enabled.`}
            error={fieldError("keyId")}
          >
            <Input
              value={form.keyId}
              onChange={(e) => updateField("keyId", e.target.value)}
              maxLength={64}
              autoComplete="off"
              spellCheck={false}
              placeholder={mode === "TEST" ? "rzp_test_xxxxxxxxxxxx" : "rzp_live_xxxxxxxxxxxx"}
              className="font-mono"
            />
          </Field>

          <Field
            label="Razorpay Key Secret"
            id="pay-key-secret"
            required
            description="12 to 128 characters. Never re-displayed after saving. Paste is enabled."
            error={fieldError("keySecret")}
          >
            <div className="flex items-center gap-2">
              <Input
                type={showKeySecret ? "text" : "password"}
                value={form.keySecret}
                onChange={(e) => updateField("keySecret", e.target.value)}
                maxLength={128}
                autoComplete="new-password"
                spellCheck={false}
                placeholder="Enter key secret"
                className="font-mono"
              />
              <Button
                type="button"
                variant="outline"
                size="icon"
                aria-label={showKeySecret ? "Hide key secret" : "Show key secret"}
                aria-pressed={showKeySecret}
                onClick={() => setShowKeySecret((prev) => !prev)}
              >
                {showKeySecret ? (
                  <EyeOff className="h-4 w-4" aria-hidden="true" />
                ) : (
                  <Eye className="h-4 w-4" aria-hidden="true" />
                )}
              </Button>
            </div>
          </Field>

          <Field
            label="Webhook secret"
            id="pay-webhook-secret"
            description={
              isRotating
                ? "Optional on rotation. Leave blank to keep existing webhook secret; supplying a new secret keeps the previous secret valid during the grace window."
                : "Optional (12 to 128 chars). Recommended to authenticate Razorpay webhook signatures."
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
                id="pay-ack-live"
                checked={form.acknowledgeLiveRisk}
                onChange={(e) => updateField("acknowledgeLiveRisk", e.target.checked)}
                label="I confirm these are LIVE Razorpay credentials for this workspace"
                error={fieldError("acknowledgeLiveRisk")}
              />
            </div>
          ) : null}
        </form>
      </div>
    </Dialog>
  );
}
