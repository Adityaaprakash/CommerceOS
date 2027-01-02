import { useState } from "react";
import type { RegisteredCustomDomainResponse } from "@commerceos/api-client";
import { Alert, Button, Field, Input } from "@commerceos/ui";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { registerCustomDomain } from "../api/domains-api";
import { useDomainStepUp } from "../hooks/useDomainStepUp";
import { previewCustomHostname } from "../validation/domain-validation";

export interface AddCustomDomainFormProps {
  readonly tenantId: string;
  readonly entitlementBlocked: boolean;
  readonly onRegistered: (created: RegisteredCustomDomainResponse) => void;
}

export function AddCustomDomainForm({
  tenantId,
  entitlementBlocked,
  onRegistered,
}: AddCustomDomainFormProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const runWithDomainStepUp = useDomainStepUp();

  const [hostnameInput, setHostnameInput] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [cancelledNotice, setCancelledNotice] = useState<string | null>(null);

  const preview = previewCustomHostname(hostnameInput);

  async function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    if (submitting || entitlementBlocked) return;
    setErrorMessage(null);
    setCancelledNotice(null);

    if (!preview.valid) {
      setErrorMessage(preview.error ?? "Enter a valid custom hostname such as shop.yourbrand.com.");
      return;
    }

    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setSubmitting(true);

    try {
      const result = await runWithDomainStepUp(
        "Confirm your identity to register a custom storefront domain.",
        () => isScopeCurrent(scope),
        () => registerCustomDomain(apiClient, { hostname: preview.normalized }),
      );
      if (!isScopeCurrent(scope)) return;
      if (!result.ok) {
        if (result.cancelled) {
          setCancelledNotice("Step-up verification was cancelled. No domain was registered.");
        } else {
          setErrorMessage(getMerchantErrorMessage(result.error));
        }
        return;
      }
      setHostnameInput("");
      onRegistered(result.value);
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) {
        setSubmitting(false);
      }
    }
  }

  return (
    <form onSubmit={(e) => void handleSubmit(e)} noValidate className="space-y-4">
      {entitlementBlocked ? (
        <Alert tone="warning" title="Custom domain registration requires active Growth or Pro plan">
          Your workspace plan entitlement check does not currently allow new custom domains (Growth
          or Pro plan with an active subscription is required). Visit Billing &amp; Plans to upgrade
          or recover your subscription. You can still inspect your permanent subdomain and
          disconnect existing custom domains below.
        </Alert>
      ) : null}

      {errorMessage ? (
        <Alert tone="danger" title="Could not register custom domain">
          {errorMessage}
        </Alert>
      ) : null}

      {cancelledNotice ? (
        <Alert tone="info" title="Registration cancelled">
          {cancelledNotice}
        </Alert>
      ) : null}

      <div className="space-y-1.5">
        <div className="flex flex-col gap-3 sm:flex-row sm:items-end">
          <Field
            id="custom-domain-hostname"
            label="Custom storefront hostname"
            className="min-w-0 flex-1"
          >
            <Input
              value={hostnameInput}
              onChange={(e) => {
                setHostnameInput(e.target.value);
                setErrorMessage(null);
                setCancelledNotice(null);
              }}
              placeholder="shop.yourbrand.com"
              autoComplete="off"
              autoCapitalize="none"
              spellCheck={false}
              maxLength={255}
              disabled={submitting || entitlementBlocked}
            />
          </Field>
          <Button
            type="submit"
            variant="primary"
            disabled={submitting || entitlementBlocked || !preview.valid}
            loading={submitting}
            className="shrink-0 self-start sm:self-end"
          >
            Add custom domain
          </Button>
        </div>
        <p className="text-xs text-ink-muted">
          Use a domain or subdomain you control (e.g. shop.yourbrand.com). Managed platform
          subdomains cannot be registered here.
        </p>
        {hostnameInput.trim().length > 0 && !preview.valid && preview.error ? (
          <p className="text-xs text-danger" role="alert">
            {preview.error}
          </p>
        ) : null}
      </div>

      {preview.valid ? (
        <p className="break-all text-xs text-ink-muted" aria-live="polite">
          Normalized hostname preview:{" "}
          <code className="font-mono font-medium text-ink">{preview.normalized}</code>
        </p>
      ) : null}
    </form>
  );
}
