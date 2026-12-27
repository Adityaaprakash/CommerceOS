import { useEffect, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { RefreshCw, Save, Undo2 } from "lucide-react";
import type { MerchantSettingsResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, Checkbox, Field, Input } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { updateMerchantSettings } from "../api/settings-api";
import {
  buildStoreSettingsPatch,
  formatTaxTimestampIst,
  settingsToStoreForm,
  type StoreSettingsFormState,
  validateStoreSettingsForm,
} from "../validation/settings-validation";

export interface StoreSettingsSectionProps {
  readonly settings: MerchantSettingsResponse;
  readonly workspaceSlug: string;
  readonly onReload: () => Promise<MerchantSettingsResponse | undefined>;
  readonly onSaved: (updated: MerchantSettingsResponse) => void;
  readonly onDirtyChange: (dirty: boolean) => void;
}

export function StoreSettingsSection({
  settings,
  workspaceSlug,
  onReload,
  onSaved,
  onDirtyChange,
}: StoreSettingsSectionProps) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const queryClient = useQueryClient();
  const tenantId = activeTenantId ?? "";

  const [form, setForm] = useState<StoreSettingsFormState>(() => settingsToStoreForm(settings));
  const [baselineVersion, setBaselineVersion] = useState<number>(settings.version ?? 0);
  const [baselineSettings, setBaselineSettings] = useState<MerchantSettingsResponse>(settings);
  const [clientErrors, setClientErrors] = useState<Record<string, string>>({});
  const [serverErrors, setServerErrors] = useState<Record<string, string>>({});
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [conflictDetected, setConflictDetected] = useState(false);
  const [successMessage, setSuccessMessage] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [reloading, setReloading] = useState(false);

  const patch = buildStoreSettingsPatch(baselineSettings, form);
  const isDirty = Object.keys(patch).length > 0;

  useEffect(() => {
    onDirtyChange(isDirty);
  }, [isDirty, onDirtyChange]);

  // Synchronize clean forms when external reloads update the server snapshot (e.g. GST save).
  if (settings.version !== baselineSettings.version && !isDirty && !saving) {
    setBaselineSettings(settings);
    setBaselineVersion(settings.version ?? 0);
    setForm(settingsToStoreForm(settings));
  } else if (settings.version !== baselineSettings.version && !conflictDetected && !saving) {
    setConflictDetected(true);
  }

  function updateField<K extends keyof StoreSettingsFormState>(
    key: K,
    value: StoreSettingsFormState[K],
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
    setSuccessMessage(null);
    setSubmitError(null);
  }

  function handleReset() {
    setBaselineSettings(settings);
    setBaselineVersion(settings.version ?? 0);
    setForm(settingsToStoreForm(settings));
    setClientErrors({});
    setServerErrors({});
    setSubmitError(null);
    setConflictDetected(false);
    setSuccessMessage(null);
  }

  async function handleReloadLatest() {
    const scope = captureRequestScope();
    setReloading(true);
    setSubmitError(null);
    try {
      const fresh = await onReload();
      if (!isScopeCurrent(scope)) return;
      if (fresh) {
        setBaselineSettings(fresh);
        setBaselineVersion(fresh.version ?? 0);
        setForm(settingsToStoreForm(fresh));
      }
      setConflictDetected(false);
      setClientErrors({});
      setServerErrors({});
      setSuccessMessage("Loaded latest store settings.");
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setSubmitError(getMerchantErrorMessage(err));
    } finally {
      if (isScopeCurrent(scope)) setReloading(false);
    }
  }

  async function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    setSuccessMessage(null);
    setSubmitError(null);
    setServerErrors({});

    const validationErrors = validateStoreSettingsForm(form);
    if (Object.keys(validationErrors).length > 0) {
      setClientErrors(validationErrors);
      return;
    }
    setClientErrors({});

    const payload = buildStoreSettingsPatch(baselineSettings, form);
    if (Object.keys(payload).length === 0) {
      setSuccessMessage("No store setting changes to save.");
      return;
    }

    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setSaving(true);
    try {
      const updated = await updateMerchantSettings(apiClient, baselineVersion, payload);
      if (!isScopeCurrent(scope)) {
        return;
      }
      setBaselineSettings(updated);
      setBaselineVersion(updated.version ?? baselineVersion + 1);
      setForm(settingsToStoreForm(updated));
      setConflictDetected(false);
      setSuccessMessage("Store settings saved.");
      queryClient.setQueryData(
        [...merchantQueryKeys.tenant(tenantId).settings(), "detail"],
        updated,
      );
      onSaved(updated);
    } catch (err) {
      if (!isScopeCurrent(scope)) {
        return;
      }
      if (isMerchantApiError(err)) {
        if (err.kind === "PRECONDITION_FAILED" || err.status === 412) {
          setConflictDetected(true);
          setSubmitError(
            "These settings were modified elsewhere since you loaded them. Reload the latest version before saving your edits.",
          );
        } else {
          setServerErrors({ ...err.fieldErrors });
          setSubmitError(getMerchantErrorMessage(err));
        }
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
    <SurfaceCard
      title="Store identity & operational preferences"
      description="Customer-facing business contact details, grievance redressal, stock reservation hold window, and store-wide Cash on Delivery toggle."
      headerAction={
        <div className="flex flex-wrap items-center gap-2">
          <Badge tone="neutral">v{baselineVersion}</Badge>
          {isDirty ? <Badge tone="warning">Unsaved changes</Badge> : null}
        </div>
      }
    >
      <div className="space-y-5">
        <dl className="grid grid-cols-1 gap-3 rounded-[6px] border border-border bg-surface-subtle p-4 text-sm sm:grid-cols-2 lg:grid-cols-4">
          <div>
            <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
              Operating currency
            </dt>
            <dd className="mt-1 font-medium text-ink">INR (platform-managed)</dd>
          </div>
          <div>
            <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
              Country
            </dt>
            <dd className="mt-1 font-medium text-ink">India (IN)</dd>
          </div>
          <div>
            <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
              Store slug
            </dt>
            <dd className="mt-1 font-mono text-xs font-medium text-ink">{workspaceSlug || "—"}</dd>
          </div>
          <div>
            <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
              Last updated
            </dt>
            <dd className="mt-1 text-xs font-medium text-ink">
              {settings.updatedAt ? formatTaxTimestampIst(settings.updatedAt) : "—"}
            </dd>
          </div>
        </dl>

        <p className="text-xs text-ink-muted">
          Currency, country, store slug, and workspace lifecycle status are governed by the platform
          and cannot be altered from merchant settings. Shipping rules version:{" "}
          <span className="cos-tabular font-medium text-ink">
            v{settings.shippingSettingsVersion ?? 1}
          </span>
          .
        </p>

        {conflictDetected ? (
          <Alert
            tone="warning"
            title="Newer settings version available"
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
            Another update changed store settings (now v{settings.version ?? baselineVersion}). Your
            local draft is preserved until you reload or reset.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Could not save store settings">
            {submitError}
          </Alert>
        ) : null}

        {successMessage ? (
          <Alert tone="success" title="Store settings updated">
            {successMessage}
          </Alert>
        ) : null}

        <form onSubmit={(event) => void handleSubmit(event)} noValidate className="space-y-5">
          <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
            <Field
              label="Legal business name"
              id="settings-legal-name"
              description="Optional. Shown on tax invoices and policy disclosures (max 160 chars)."
              error={fieldError("legalName")}
            >
              <Input
                value={form.legalName}
                onChange={(e) => updateField("legalName", e.target.value)}
                maxLength={160}
                placeholder="e.g., Loomcraft Apparel Private Limited"
              />
            </Field>

            <Field
              label="Support email"
              id="settings-support-email"
              description="Optional customer contact email (max 320 chars)."
              error={fieldError("supportEmail")}
            >
              <Input
                type="email"
                value={form.supportEmail}
                onChange={(e) => updateField("supportEmail", e.target.value)}
                maxLength={320}
                placeholder="support@example.in"
              />
            </Field>

            <Field
              label="Support phone"
              id="settings-support-phone"
              description="Optional customer support telephone (max 32 chars)."
              error={fieldError("supportPhone")}
            >
              <Input
                type="tel"
                value={form.supportPhone}
                onChange={(e) => updateField("supportPhone", e.target.value)}
                maxLength={32}
                placeholder="+91 22 4000 0000"
              />
            </Field>

            <Field
              label="Inventory reservation hold (minutes)"
              id="settings-reservation-ttl"
              required
              description="Checkout stock reservation duration (whole number, 5 to 30 minutes)."
              error={fieldError("reservationTtlMinutes")}
            >
              <Input
                type="number"
                inputMode="numeric"
                min={5}
                max={30}
                step={1}
                value={form.reservationTtlMinutes}
                onChange={(e) => updateField("reservationTtlMinutes", e.target.value)}
              />
            </Field>

            <Field
              label="Grievance officer name"
              id="settings-grievance-name"
              description="Recommended for India e-commerce consumer disclosures (max 120 chars)."
              error={fieldError("grievanceOfficerName")}
            >
              <Input
                value={form.grievanceOfficerName}
                onChange={(e) => updateField("grievanceOfficerName", e.target.value)}
                maxLength={120}
                placeholder="e.g., Grievance Redressal Officer"
              />
            </Field>

            <Field
              label="Grievance officer contact"
              id="settings-grievance-contact"
              description="Email or contact line for grievance notices (max 320 chars)."
              error={fieldError("grievanceOfficerContact")}
            >
              <Input
                value={form.grievanceOfficerContact}
                onChange={(e) => updateField("grievanceOfficerContact", e.target.value)}
                maxLength={320}
                placeholder="grievance@example.in"
              />
            </Field>
          </div>

          <div className="rounded-[6px] border border-border bg-surface-subtle p-4">
            <Checkbox
              id="settings-cod-enabled"
              checked={form.codEnabled}
              onChange={(e) => updateField("codEnabled", e.target.checked)}
              label="Enable Cash on Delivery (COD) for this store"
              description="Controls the store-wide COD switch. Product-level COD eligibility and shipping-zone COD limits still apply at checkout."
            />
          </div>

          <div className="flex flex-wrap items-center justify-end gap-2 border-t border-border pt-4">
            <Button
              type="button"
              variant="outline"
              disabled={!isDirty || saving}
              onClick={handleReset}
            >
              <Undo2 className="h-4 w-4" aria-hidden="true" />
              Reset changes
            </Button>
            <Button type="submit" variant="primary" loading={saving} disabled={!isDirty}>
              <Save className="h-4 w-4" aria-hidden="true" />
              Save store settings
            </Button>
          </div>
        </form>
      </div>
    </SurfaceCard>
  );
}
