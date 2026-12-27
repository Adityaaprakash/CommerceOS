import { useEffect, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { RefreshCw, Save, Undo2 } from "lucide-react";
import type { GstRegistrationType, MerchantSettingsResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, Checkbox, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { updateMerchantSettings } from "../api/settings-api";
import {
  buildGstSettingsPatch,
  formatStateCodeLabel,
  GST_REGISTRATION_OPTIONS,
  type GstSettingsFormState,
  INDIA_STATE_OPTIONS,
  maskGstin,
  settingsToGstForm,
  validateGstSettingsForm,
  validateGstin,
} from "../validation/settings-validation";

export interface GstSettingsSectionProps {
  readonly settings: MerchantSettingsResponse;
  readonly canEdit: boolean;
  readonly onReload: () => Promise<MerchantSettingsResponse | undefined>;
  readonly onSaved: (updated: MerchantSettingsResponse) => void;
  readonly onDirtyChange: (dirty: boolean) => void;
}

export function GstSettingsSection({
  settings,
  canEdit,
  onReload,
  onSaved,
  onDirtyChange,
}: GstSettingsSectionProps) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const queryClient = useQueryClient();
  const tenantId = activeTenantId ?? "";

  const [form, setForm] = useState<GstSettingsFormState>(() => settingsToGstForm(settings));
  const [baselineVersion, setBaselineVersion] = useState<number>(settings.version ?? 0);
  const [baselineSettings, setBaselineSettings] = useState<MerchantSettingsResponse>(settings);
  const [clientErrors, setClientErrors] = useState<Record<string, string>>({});
  const [serverErrors, setServerErrors] = useState<Record<string, string>>({});
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [conflictDetected, setConflictDetected] = useState(false);
  const [successMessage, setSuccessMessage] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [reloading, setReloading] = useState(false);

  const patch = buildGstSettingsPatch(baselineSettings, form);
  const isDirty = canEdit && Object.keys(patch).length > 0;

  useEffect(() => {
    onDirtyChange(isDirty);
  }, [isDirty, onDirtyChange]);

  if (settings.version !== baselineSettings.version && !isDirty && !saving) {
    setBaselineSettings(settings);
    setBaselineVersion(settings.version ?? 0);
    setForm(settingsToGstForm(settings));
  } else if (settings.version !== baselineSettings.version && !conflictDetected && !saving) {
    setConflictDetected(true);
  }

  function updateField<K extends keyof GstSettingsFormState>(
    key: K,
    value: GstSettingsFormState[K],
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
    setForm(settingsToGstForm(settings));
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
        setForm(settingsToGstForm(fresh));
      }
      setConflictDetected(false);
      setClientErrors({});
      setServerErrors({});
      setSuccessMessage("Loaded latest GST configuration.");
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setSubmitError(getMerchantErrorMessage(err));
    } finally {
      if (isScopeCurrent(scope)) setReloading(false);
    }
  }

  async function handleSubmit(event: React.FormEvent) {
    event.preventDefault();
    if (!canEdit) return;
    setSuccessMessage(null);
    setSubmitError(null);
    setServerErrors({});

    const validationErrors = validateGstSettingsForm(form);
    if (Object.keys(validationErrors).length > 0) {
      setClientErrors(validationErrors);
      return;
    }
    setClientErrors({});

    const payload = buildGstSettingsPatch(baselineSettings, form);
    if (Object.keys(payload).length === 0) {
      setSuccessMessage("No GST configuration changes to save.");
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
      setForm(settingsToGstForm(updated));
      setConflictDetected(false);
      setSuccessMessage("GST & tax registration settings saved.");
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
            "GST settings were modified elsewhere since you loaded them. Reload the latest version before saving.",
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
  const gstinCheck =
    form.gstRegistrationType !== "UNREGISTERED" && form.gstin.trim().length > 0
      ? validateGstin(form.gstin)
      : null;
  const suggestedStatePrefix = gstinCheck?.ok ? gstinCheck.normalized.slice(0, 2) : null;
  const showStateSyncHint =
    canEdit && suggestedStatePrefix !== null && form.registeredStateCode !== suggestedStatePrefix;

  return (
    <SurfaceCard
      title="India GST registration & invoicing posture"
      description="Supplier GST status, GSTIN, place-of-supply state code, fiscal invoice series, and tax-inclusive pricing mode."
      headerAction={
        <div className="flex flex-wrap items-center gap-2">
          <Badge tone={settings.gstRegistrationType === "UNREGISTERED" ? "neutral" : "info"}>
            {settings.gstRegistrationType ?? "UNREGISTERED"}
          </Badge>
          {isDirty ? <Badge tone="warning">Unsaved changes</Badge> : null}
        </div>
      }
    >
      <div className="space-y-5">
        <Alert tone="info" title="Advisory check only — confirm with your CA / GST advisor">
          Format and mod-36 check-digit checks do not verify active government GST registration or
          statutory compliance. Audit records store masked GSTIN values (for example,{" "}
          <span className="font-mono text-xs">
            {maskGstin(settings.gstin || "27ABCDE1234F1Z5")}
          </span>
          ). Confirm your registration type, HSN classification, and pricing posture with a
          chartered accountant before issuing live tax invoices.
        </Alert>

        {!canEdit ? (
          <div className="space-y-4">
            <Alert tone="warning" title="Read-only GST view">
              Updating GST registration, GSTIN, fiscal series, or tax-inclusive pricing requires
              both <strong>Store Settings Manage</strong> and <strong>Tax Manage</strong>{" "}
              permissions.
            </Alert>
            <dl className="grid grid-cols-1 gap-3 rounded-[6px] border border-border bg-surface-subtle p-4 text-sm sm:grid-cols-2 lg:grid-cols-4">
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  Registration type
                </dt>
                <dd className="mt-1 font-medium text-ink">
                  {settings.gstRegistrationType ?? "UNREGISTERED"}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  GSTIN (masked)
                </dt>
                <dd className="mt-1 font-mono text-xs font-medium text-ink">
                  {maskGstin(settings.gstin)}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  Registered state
                </dt>
                <dd className="mt-1 font-medium text-ink">
                  {formatStateCodeLabel(settings.registeredStateCode)}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium uppercase tracking-[0.04em] text-ink-muted">
                  Fiscal series / pricing
                </dt>
                <dd className="mt-1 font-medium text-ink">
                  {settings.fiscalSeries ?? "INV"} ·{" "}
                  {settings.taxInclusivePricing ? "Tax-inclusive" : "Tax-exclusive"}
                </dd>
              </div>
            </dl>
          </div>
        ) : (
          <>
            {conflictDetected ? (
              <Alert
                tone="warning"
                title="Newer GST settings version available"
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
                Settings are now at v{settings.version ?? baselineVersion}. Reload before saving to
                avoid overwriting concurrent updates.
              </Alert>
            ) : null}

            {submitError ? (
              <Alert tone="danger" title="Could not save GST settings">
                {submitError}
              </Alert>
            ) : null}

            {successMessage ? (
              <Alert tone="success" title="GST settings updated">
                {successMessage}
              </Alert>
            ) : null}

            <form onSubmit={(event) => void handleSubmit(event)} noValidate className="space-y-5">
              <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
                <Field
                  label="GST registration type"
                  id="gst-registration-type"
                  required
                  description={
                    GST_REGISTRATION_OPTIONS.find((o) => o.value === form.gstRegistrationType)
                      ?.description
                  }
                  error={fieldError("gstRegistrationType")}
                >
                  <Select
                    value={form.gstRegistrationType}
                    onChange={(e) => {
                      const nextMode = e.target.value as GstRegistrationType;
                      updateField("gstRegistrationType", nextMode);
                      if (nextMode === "UNREGISTERED") {
                        setForm((prev) => ({
                          ...prev,
                          gstRegistrationType: nextMode,
                          gstin: "",
                        }));
                        setClientErrors((prev) => {
                          const next = { ...prev };
                          delete next.gstin;
                          return next;
                        });
                      }
                    }}
                  >
                    {GST_REGISTRATION_OPTIONS.map((opt) => (
                      <option key={opt.value} value={opt.value}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                </Field>

                <Field
                  label="GSTIN"
                  id="gst-gstin"
                  required={form.gstRegistrationType !== "UNREGISTERED"}
                  description={
                    form.gstRegistrationType === "UNREGISTERED"
                      ? "Disabled while Unregistered. Saving will clear any previously stored GSTIN."
                      : "15-character uppercase Indian GSTIN. Checked syntactically via mod-36 check digit."
                  }
                  error={fieldError("gstin")}
                >
                  <Input
                    value={form.gstin}
                    disabled={form.gstRegistrationType === "UNREGISTERED"}
                    onChange={(e) => updateField("gstin", e.target.value.toUpperCase())}
                    maxLength={15}
                    placeholder={
                      form.gstRegistrationType === "UNREGISTERED"
                        ? "Not applicable while unregistered"
                        : "29ABCDE1234F1Z5"
                    }
                    className="font-mono uppercase"
                  />
                </Field>

                <div className="space-y-2">
                  <Field
                    label="Registered state / UT code"
                    id="gst-state-code"
                    required={form.gstRegistrationType !== "UNREGISTERED"}
                    description="Used for intra-state (CGST+SGST/UTGST) vs inter-state (IGST) calculation. Must match your stock origin state (multi-state GSTIN is unsupported in v1)."
                    error={fieldError("registeredStateCode")}
                  >
                    <Select
                      value={form.registeredStateCode}
                      onChange={(e) => updateField("registeredStateCode", e.target.value)}
                    >
                      <option value="">
                        {form.gstRegistrationType === "UNREGISTERED"
                          ? "Not set (optional)"
                          : "Select registered state / UT"}
                      </option>
                      {INDIA_STATE_OPTIONS.map((state) => (
                        <option key={state.gstCode} value={state.gstCode}>
                          {state.gstCode} — {state.displayName} ({state.alphaCode})
                        </option>
                      ))}
                    </Select>
                  </Field>
                  {showStateSyncHint ? (
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      onClick={() => updateField("registeredStateCode", suggestedStatePrefix)}
                    >
                      Match state to GSTIN prefix ({suggestedStatePrefix})
                    </Button>
                  ) : null}
                </div>

                <Field
                  label="Fiscal invoice series prefix"
                  id="gst-fiscal-series"
                  required
                  description="1–16 uppercase letters, digits, '-' or '_' (for example, KIT26 or INV)."
                  error={fieldError("fiscalSeries")}
                >
                  <Input
                    value={form.fiscalSeries}
                    onChange={(e) => updateField("fiscalSeries", e.target.value.toUpperCase())}
                    maxLength={16}
                    placeholder="INV"
                    className="font-mono uppercase"
                  />
                </Field>
              </div>

              <div className="rounded-[6px] border border-border bg-surface-subtle p-4">
                <Checkbox
                  id="gst-tax-inclusive"
                  checked={form.taxInclusivePricing}
                  onChange={(e) => updateField("taxInclusivePricing", e.target.checked)}
                  label="Prices are GST-inclusive"
                  description="When enabled, catalog prices include applicable GST and tax is backed out on new checkout quotes. Uncheck to add GST on top of net catalog prices. Existing orders keep their order-time tax snapshots."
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
                  Save GST settings
                </Button>
              </div>
            </form>
          </>
        )}
      </div>
    </SurfaceCard>
  );
}
