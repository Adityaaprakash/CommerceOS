import { useState } from "react";
import { Plus, RefreshCw, Trash2 } from "lucide-react";
import type {
  ShippingRateMethod,
  ShippingZoneResponse,
  TaxRuleResponse,
} from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  Dialog,
  Field,
  Input,
  Select,
  Textarea,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import {
  formatGstRateBps,
  formatTaxClassLabel,
} from "../../settings/validation/settings-validation";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { createShippingZone, getShippingZone, updateShippingZone } from "../api/shipping-api";
import {
  createEmptyShippingZoneForm,
  type ShippingZoneFormState,
  shippingZoneToForm,
  validateAndBuildShippingZonePayload,
  type WeightSlabFormRow,
} from "../validation/shipping-validation";

export interface ShippingZoneDialogProps {
  readonly open: boolean;
  readonly zone: ShippingZoneResponse | null;
  readonly taxRules: readonly TaxRuleResponse[];
  readonly canSelectTaxRule: boolean;
  readonly onClose: () => void;
  readonly onSaved: (saved: ShippingZoneResponse, mode: "created" | "updated") => void;
}

export function ShippingZoneDialog({
  open,
  zone,
  taxRules,
  canSelectTaxRule,
  onClose,
  onSaved,
}: ShippingZoneDialogProps) {
  if (!open) return null;
  return (
    <ShippingZoneDialogContent
      key={`${zone?.id ?? "new"}-${zone?.version ?? 0}`}
      zone={zone}
      taxRules={taxRules}
      canSelectTaxRule={canSelectTaxRule}
      onClose={onClose}
      onSaved={onSaved}
    />
  );
}

function ShippingZoneDialogContent({
  zone,
  taxRules,
  canSelectTaxRule,
  onClose,
  onSaved,
}: Omit<ShippingZoneDialogProps, "open">) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [currentZone, setCurrentZone] = useState<ShippingZoneResponse | null>(zone);
  const [form, setForm] = useState<ShippingZoneFormState>(() =>
    zone ? shippingZoneToForm(zone) : createEmptyShippingZoneForm(),
  );
  const [clientErrors, setClientErrors] = useState<Record<string, string>>({});
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [conflictDetected, setConflictDetected] = useState(false);
  const [saving, setSaving] = useState(false);
  const [reloading, setReloading] = useState(false);

  const isEditing = currentZone !== null;

  function updateField<K extends keyof ShippingZoneFormState>(
    key: K,
    value: ShippingZoneFormState[K],
  ) {
    setForm((prev) => ({ ...prev, [key]: value }));
    setClientErrors((prev) => {
      if (!(key in prev)) return prev;
      const next = { ...prev };
      delete next[key];
      return next;
    });
    setSubmitError(null);
  }

  function updateSlab(index: number, patch: Partial<WeightSlabFormRow>) {
    setForm((prev) => ({
      ...prev,
      slabs: prev.slabs.map((row, idx) => (idx === index ? { ...row, ...patch } : row)),
    }));
    setClientErrors((prev) => {
      if (!prev.slabs) return prev;
      const next = { ...prev };
      delete next.slabs;
      return next;
    });
  }

  function addSlab() {
    setForm((prev) => {
      const last = prev.slabs[prev.slabs.length - 1];
      const nextMin = last?.maximumInclusiveGrams?.trim() || "0";
      return {
        ...prev,
        slabs: [
          ...prev.slabs,
          { minimumExclusiveGrams: nextMin, maximumInclusiveGrams: "", chargeInr: "0.00" },
        ],
      };
    });
  }

  function removeSlab(index: number) {
    setForm((prev) => ({
      ...prev,
      slabs: prev.slabs.filter((_, idx) => idx !== index),
    }));
  }

  async function handleReloadZone() {
    if (!currentZone?.id) return;
    const scope = captureRequestScope();
    setReloading(true);
    setSubmitError(null);
    try {
      const fresh = await getShippingZone(apiClient, currentZone.id);
      if (!isScopeCurrent(scope)) return;
      setCurrentZone(fresh);
      setForm(shippingZoneToForm(fresh));
      setConflictDetected(false);
      setClientErrors({});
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

    const validated = validateAndBuildShippingZonePayload(form);
    if (!validated.payload) {
      setClientErrors(validated.errors);
      return;
    }
    setClientErrors({});

    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setSaving(true);
    try {
      if (!currentZone?.id) {
        const created = await createShippingZone(apiClient, validated.payload);
        if (!isScopeCurrent(scope)) return;
        onSaved(created, "created");
        return;
      }
      const updated = await updateShippingZone(
        apiClient,
        currentZone.id,
        currentZone.version ?? 1,
        validated.payload,
      );
      if (!isScopeCurrent(scope)) return;
      onSaved(updated, "updated");
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err) && (err.kind === "PRECONDITION_FAILED" || err.status === 412)) {
        setConflictDetected(true);
        setSubmitError(
          "This shipping zone was updated elsewhere. Reload the latest version before saving.",
        );
      } else {
        setSubmitError(getMerchantErrorMessage(err));
      }
    } finally {
      releaseMutation();
      if (isScopeCurrent(scope)) setSaving(false);
    }
  }

  function renderTaxRuleControl(
    id: string,
    label: string,
    value: string,
    fieldKey: "shippingTaxRuleId" | "codTaxRuleId",
    description: string,
  ) {
    if (canSelectTaxRule && taxRules.length > 0) {
      const hasCurrent = !value || taxRules.some((r) => r.id === value);
      return (
        <Field label={label} id={id} description={description} error={clientErrors[fieldKey]}>
          <Select value={value} onChange={(e) => updateField(fieldKey, e.target.value)}>
            <option value="">None (unregistered / zero charge)</option>
            {taxRules.map((rule) => (
              <option key={rule.id} value={rule.id ?? ""}>
                {formatTaxClassLabel(rule.taxClass)}
                {rule.hsnCode ? ` · HSN ${rule.hsnCode}` : ""} · {formatGstRateBps(rule.gstRateBps)}
              </option>
            ))}
            {!hasCurrent ? <option value={value}>{value} (existing)</option> : null}
          </Select>
        </Field>
      );
    }
    return (
      <Field label={label} id={id} description={description} error={clientErrors[fieldKey]}>
        <Input
          value={value}
          onChange={(e) => updateField(fieldKey, e.target.value)}
          placeholder="Optional active tax rule UUID"
          className="font-mono text-xs"
        />
      </Field>
    );
  }

  return (
    <Dialog
      open
      onClose={onClose}
      title={isEditing ? "Edit shipping zone" : "Create shipping zone"}
      description="Exact 6-digit Indian PIN rules, authoritative INR shipping charges, weight slabs, and COD limits. Checkout quotes are always calculated server-side."
      className="max-w-2xl"
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={saving}>
            Cancel
          </Button>
          <Button type="submit" form="shipping-zone-form" variant="primary" loading={saving}>
            {isEditing ? "Save zone" : "Create zone"}
          </Button>
        </>
      }
    >
      <div className="space-y-4">
        {isEditing ? (
          <div className="flex flex-wrap items-center gap-2">
            <Badge tone={currentZone.active ? "success" : "neutral"}>
              {currentZone.active ? "Active" : "Inactive"}
            </Badge>
            <Badge tone="neutral">v{currentZone.version ?? 1}</Badge>
          </div>
        ) : null}

        {conflictDetected ? (
          <Alert
            tone="warning"
            title="Shipping zone version conflict"
            action={
              <Button
                variant="outline"
                size="sm"
                loading={reloading}
                onClick={() => void handleReloadZone()}
              >
                <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
                Reload latest
              </Button>
            }
          >
            Reload to fetch the latest zone configuration before saving your edits.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Could not save shipping zone">
            {submitError}
          </Alert>
        ) : null}

        <form
          id="shipping-zone-form"
          onSubmit={(event) => void handleSubmit(event)}
          noValidate
          className="space-y-5"
        >
          <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
            <Field label="Zone name" id="zone-name" required error={clientErrors.name}>
              <Input
                value={form.name}
                onChange={(e) => updateField("name", e.target.value)}
                maxLength={120}
                placeholder="e.g., Bengaluru Metro"
              />
            </Field>

            <Field label="Rate method" id="zone-method" required>
              <Select
                value={form.method}
                onChange={(e) => updateField("method", e.target.value as ShippingRateMethod)}
              >
                <option value="FLAT">Flat rate</option>
                <option value="WEIGHT_SLAB">Weight slabs (integer grams)</option>
              </Select>
            </Field>
          </div>

          <Field
            label="Serviceable Indian PIN codes"
            id="zone-pins"
            required
            description="1 to 1,000 unique 6-digit PINs separated by commas, spaces, or newlines. Active zones cannot share PINs."
            error={clientErrors.pinsText}
          >
            <Textarea
              rows={3}
              value={form.pinsText}
              onChange={(e) => updateField("pinsText", e.target.value)}
              placeholder="560001, 560002, 560038"
              className="font-mono text-xs"
            />
          </Field>

          {form.method === "FLAT" ? (
            <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
              <Field
                label="Flat shipping charge (INR)"
                id="zone-flat-charge"
                required
                description="Converted to exact integer paise."
                error={clientErrors.flatChargeInr}
              >
                <Input
                  value={form.flatChargeInr}
                  onChange={(e) => updateField("flatChargeInr", e.target.value)}
                  inputMode="decimal"
                  placeholder="99.00"
                />
              </Field>
              <Field
                label="Free shipping threshold (INR)"
                id="zone-free-threshold"
                description="Optional order subtotal where shipping fee is waived."
                error={clientErrors.freeShippingThresholdInr}
              >
                <Input
                  value={form.freeShippingThresholdInr}
                  onChange={(e) => updateField("freeShippingThresholdInr", e.target.value)}
                  inputMode="decimal"
                  placeholder="Optional"
                />
              </Field>
            </div>
          ) : (
            <div className="space-y-3 rounded-[6px] border border-border bg-surface-subtle p-4">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div>
                  <p className="text-sm font-medium text-ink">Weight slabs (grams)</p>
                  <p className="text-xs text-ink-muted">
                    Contiguous intervals (min exclusive, max inclusive], starting at 0 g.
                  </p>
                </div>
                <Button type="button" variant="outline" size="sm" onClick={addSlab}>
                  <Plus className="h-3.5 w-3.5" aria-hidden="true" />
                  Add slab
                </Button>
              </div>
              {clientErrors.slabs ? (
                <p className="text-xs font-medium text-danger" role="alert">
                  {clientErrors.slabs}
                </p>
              ) : null}
              <div className="space-y-2">
                {form.slabs.map((slab, idx) => (
                  <div
                    key={idx}
                    className="grid grid-cols-1 gap-2 rounded-[6px] border border-border bg-surface p-3 sm:grid-cols-4 sm:items-end"
                  >
                    <Field label={`Slab ${idx + 1} min (g)`} id={`slab-min-${idx}`} required>
                      <Input
                        inputMode="numeric"
                        value={slab.minimumExclusiveGrams}
                        onChange={(e) =>
                          updateSlab(idx, {
                            minimumExclusiveGrams: e.target.value.replace(/\D/g, ""),
                          })
                        }
                      />
                    </Field>
                    <Field label="Max (g)" id={`slab-max-${idx}`} required>
                      <Input
                        inputMode="numeric"
                        value={slab.maximumInclusiveGrams}
                        onChange={(e) =>
                          updateSlab(idx, {
                            maximumInclusiveGrams: e.target.value.replace(/\D/g, ""),
                          })
                        }
                      />
                    </Field>
                    <Field label="Charge (INR)" id={`slab-charge-${idx}`} required>
                      <Input
                        inputMode="decimal"
                        value={slab.chargeInr}
                        onChange={(e) => updateSlab(idx, { chargeInr: e.target.value })}
                      />
                    </Field>
                    <div className="flex justify-end">
                      <Button
                        type="button"
                        variant="outline"
                        size="icon"
                        aria-label={`Remove slab ${idx + 1}`}
                        disabled={form.slabs.length <= 1}
                        onClick={() => removeSlab(idx)}
                      >
                        <Trash2 className="h-4 w-4" aria-hidden="true" />
                      </Button>
                    </div>
                  </div>
                ))}
              </div>
              <Field
                label="Free shipping threshold (INR)"
                id="zone-slab-free-threshold"
                description="Optional subtotal above which shipping is waived."
                error={clientErrors.freeShippingThresholdInr}
              >
                <Input
                  value={form.freeShippingThresholdInr}
                  onChange={(e) => updateField("freeShippingThresholdInr", e.target.value)}
                  inputMode="decimal"
                  placeholder="Optional"
                />
              </Field>
            </div>
          )}

          {renderTaxRuleControl(
            "zone-shipping-tax-rule",
            "Shipping fee GST rule",
            form.shippingTaxRuleId,
            "shippingTaxRuleId",
            "Required when GST-registered (REGULAR) and charging a non-zero shipping fee.",
          )}

          <div className="space-y-4 rounded-[6px] border border-border bg-surface-subtle p-4">
            <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
              <Checkbox
                id="zone-cod-enabled"
                checked={form.codEnabled}
                onChange={(e) => updateField("codEnabled", e.target.checked)}
                label="Allow COD in this zone"
                description="Store-wide COD switch in Settings must also be enabled."
              />
              <Checkbox
                id="zone-cod-custom"
                checked={form.codAllowCustomItems}
                onChange={(e) => updateField("codAllowCustomItems", e.target.checked)}
                label="Allow COD for customized items"
                description="Permit COD when cart contains customized add-ons."
              />
            </div>
            <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
              <Field label="COD fee (INR)" id="zone-cod-fee" error={clientErrors.codFeeInr}>
                <Input
                  value={form.codFeeInr}
                  onChange={(e) => updateField("codFeeInr", e.target.value)}
                  inputMode="decimal"
                  placeholder="0.00"
                />
              </Field>
              <Field
                label="COD min order (INR)"
                id="zone-cod-min"
                error={clientErrors.codMinimumInr}
              >
                <Input
                  value={form.codMinimumInr}
                  onChange={(e) => updateField("codMinimumInr", e.target.value)}
                  inputMode="decimal"
                  placeholder="Optional"
                />
              </Field>
              <Field
                label="COD max order (INR)"
                id="zone-cod-max"
                error={clientErrors.codMaximumInr}
              >
                <Input
                  value={form.codMaximumInr}
                  onChange={(e) => updateField("codMaximumInr", e.target.value)}
                  inputMode="decimal"
                  placeholder="Optional"
                />
              </Field>
            </div>
            {renderTaxRuleControl(
              "zone-cod-tax-rule",
              "COD fee GST rule",
              form.codTaxRuleId,
              "codTaxRuleId",
              "Required when GST-registered (REGULAR) and charging a non-zero COD fee.",
            )}
          </div>

          <Checkbox
            id="zone-active"
            checked={form.active}
            onChange={(e) => updateField("active", e.target.checked)}
            label="Zone is active"
            description="Inactive zones are preserved historically and excluded from serviceability quotes."
          />
        </form>
      </div>
    </Dialog>
  );
}
