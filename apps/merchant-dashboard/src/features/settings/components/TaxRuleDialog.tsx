import { useState } from "react";
import { RefreshCw } from "lucide-react";
import type {
  CreateTaxRuleRequest,
  ProductTaxClass,
  TaxRuleResponse,
  TaxRuleStatus,
  UpdateTaxRuleRequest,
} from "@commerceos/api-client";
import { Alert, Badge, Button, Dialog, Field, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { createTaxRule, getTaxRule, updateTaxRule } from "../api/settings-api";
import {
  createEmptyTaxRuleForm,
  datetimeLocalInputToIso,
  formatTaxTimestampIst,
  formatTaxTimestampUtc,
  getTaxRuleLockState,
  TAX_CLASS_OPTIONS,
  TAX_RULE_STATUS_OPTIONS,
  type TaxRuleFormState,
  taxRuleToForm,
  validateTaxRuleForm,
} from "../validation/settings-validation";

export interface TaxRuleDialogProps {
  readonly open: boolean;
  readonly rule: TaxRuleResponse | null;
  readonly onClose: () => void;
  readonly onSaved: (saved: TaxRuleResponse, mode: "created" | "updated") => void;
}

export function TaxRuleDialog({ open, rule, onClose, onSaved }: TaxRuleDialogProps) {
  if (!open) {
    return null;
  }
  return (
    <TaxRuleDialogContent
      key={`${rule?.id ?? "new"}-${rule?.version ?? 0}`}
      rule={rule}
      onClose={onClose}
      onSaved={onSaved}
    />
  );
}

function TaxRuleDialogContent({ rule, onClose, onSaved }: Omit<TaxRuleDialogProps, "open">) {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, captureRequestScope, isScopeCurrent, beginPendingMutation } =
    useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const [currentRule, setCurrentRule] = useState<TaxRuleResponse | null>(rule);
  const [form, setForm] = useState<TaxRuleFormState>(() =>
    rule ? taxRuleToForm(rule) : createEmptyTaxRuleForm(),
  );
  const [clientErrors, setClientErrors] = useState<Record<string, string>>({});
  const [serverErrors, setServerErrors] = useState<Record<string, string>>({});
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [conflictDetected, setConflictDetected] = useState(false);
  const [saving, setSaving] = useState(false);
  const [reloading, setReloading] = useState(false);

  const lockState = getTaxRuleLockState(currentRule);
  const isEditing = currentRule !== null;
  const isReadOnly = lockState.isArchived;
  const termsLocked = isReadOnly || lockState.isAlreadyEffective;
  const effectiveToLocked = isReadOnly || lockState.isExpiredActive;

  function updateField<K extends keyof TaxRuleFormState>(key: K, value: TaxRuleFormState[K]) {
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

  async function handleReloadRule() {
    if (!currentRule?.id) return;
    const scope = captureRequestScope();
    setReloading(true);
    setSubmitError(null);
    try {
      const fresh = await getTaxRule(apiClient, currentRule.id);
      if (!isScopeCurrent(scope)) return;
      setCurrentRule(fresh);
      setForm(taxRuleToForm(fresh));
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
    if (isReadOnly) return;
    setSubmitError(null);
    setServerErrors({});

    const validated = validateTaxRuleForm(form, {
      existingRule: currentRule,
      lockState,
    });
    if (Object.keys(validated.errors).length > 0) {
      setClientErrors(validated.errors);
      return;
    }
    setClientErrors({});

    const scope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setSaving(true);
    try {
      if (!currentRule?.id) {
        const payload: CreateTaxRuleRequest = {
          taxClass: form.taxClass,
          ...(validated.hsnCode ? { hsnCode: validated.hsnCode } : {}),
          minUnitPricePaise: validated.minUnitPricePaise ?? 0,
          ...(validated.maxUnitPricePaise !== null && validated.maxUnitPricePaise !== undefined
            ? { maxUnitPricePaise: validated.maxUnitPricePaise }
            : {}),
          gstRateBps: validated.gstRateBps ?? 0,
          effectiveFrom: validated.effectiveFromIso!,
          ...(validated.effectiveToIso ? { effectiveTo: validated.effectiveToIso } : {}),
          status: form.status === "DRAFT" ? "DRAFT" : "ACTIVE",
        };
        const created = await createTaxRule(apiClient, payload);
        if (!isScopeCurrent(scope)) return;
        onSaved(created, "created");
        return;
      }

      const payload: UpdateTaxRuleRequest = {};
      if (!termsLocked) {
        if (form.taxClass !== currentRule.taxClass) {
          payload.taxClass = form.taxClass;
        }
        const prevHsn = currentRule.hsnCode ?? null;
        if (validated.hsnCode !== prevHsn) {
          if (validated.hsnCode === null) {
            payload.clearHsnCode = true;
          } else {
            payload.hsnCode = validated.hsnCode;
          }
        }
        if (validated.minUnitPricePaise !== currentRule.minUnitPricePaise) {
          payload.minUnitPricePaise = validated.minUnitPricePaise;
        }
        const prevMax = currentRule.maxUnitPricePaise ?? null;
        if (validated.maxUnitPricePaise !== prevMax) {
          if (validated.maxUnitPricePaise === null) {
            payload.clearMaxUnitPricePaise = true;
          } else {
            payload.maxUnitPricePaise = validated.maxUnitPricePaise;
          }
        }
        if (validated.gstRateBps !== currentRule.gstRateBps) {
          payload.gstRateBps = validated.gstRateBps;
        }
        if (
          validated.effectiveFromIso &&
          validated.effectiveFromIso !== currentRule.effectiveFrom
        ) {
          payload.effectiveFrom = validated.effectiveFromIso;
        }
      }
      if (!effectiveToLocked) {
        const prevEnd = currentRule.effectiveTo ?? null;
        const nextEnd = validated.effectiveToIso ?? null;
        if (nextEnd !== prevEnd) {
          if (nextEnd === null) {
            payload.clearEffectiveTo = true;
          } else {
            payload.effectiveTo = nextEnd;
          }
        }
      }
      if (form.status !== currentRule.status) {
        payload.status = form.status;
      }

      if (Object.keys(payload).length === 0) {
        setSubmitError("No changes were made to this tax rule.");
        return;
      }

      const updated = await updateTaxRule(
        apiClient,
        currentRule.id,
        currentRule.version ?? 1,
        payload,
      );
      if (!isScopeCurrent(scope)) return;
      onSaved(updated, "updated");
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err)) {
        if (err.kind === "PRECONDITION_FAILED" || err.status === 412) {
          setConflictDetected(true);
          setSubmitError(
            "This tax rule changed elsewhere (stale version). Reload the latest rule before saving.",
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
      if (isScopeCurrent(scope)) setSaving(false);
    }
  }

  const fieldError = (key: string, serverKey?: string) =>
    clientErrors[key] ?? (serverKey ? serverErrors[serverKey] : undefined) ?? serverErrors[key];

  const effFromPreviewIso = datetimeLocalInputToIso(form.effectiveFromLocal);
  const effToPreviewIso = datetimeLocalInputToIso(form.effectiveToLocal);

  return (
    <Dialog
      open
      onClose={onClose}
      title={
        isReadOnly ? "View archived tax rule" : isEditing ? "Edit tax rule" : "Create GST tax rule"
      }
      description={
        isEditing
          ? `Version v${currentRule.version ?? 1}. Tax rules govern prospective checkout quotes only and never rewrite historical orders.`
          : "Define a rate band by tax class, optional HSN code, unit price range (INR), and effective window."
      }
      className="max-w-2xl"
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={saving}>
            {isReadOnly ? "Close" : "Cancel"}
          </Button>
          {!isReadOnly ? (
            <Button type="submit" form="tax-rule-form" variant="primary" loading={saving}>
              {isEditing ? "Save changes" : "Create tax rule"}
            </Button>
          ) : null}
        </>
      }
    >
      <div className="space-y-4">
        {isEditing ? (
          <div className="flex flex-wrap items-center gap-2">
            <Badge
              tone={
                currentRule.status === "ACTIVE"
                  ? "success"
                  : currentRule.status === "ARCHIVED"
                    ? "neutral"
                    : "warning"
              }
            >
              {currentRule.status}
            </Badge>
            <Badge tone="neutral">v{currentRule.version ?? 1}</Badge>
          </div>
        ) : null}

        {isReadOnly ? (
          <Alert tone="info" title="Immutable historical record">
            Archived tax rules cannot be edited or reopened. Create a new rule for future dates if
            needed.
          </Alert>
        ) : lockState.isAlreadyEffective ? (
          <Alert tone="warning" title="Already-effective rule terms locked">
            Rate, tax class, HSN code, price band, and start timestamp cannot be altered once a rule
            is active and effective.{" "}
            {lockState.isExpiredActive
              ? "This rule has already expired; you may archive it."
              : "You may update the end timestamp (forward only) or archive this rule and create a replacement."}
          </Alert>
        ) : null}

        {conflictDetected ? (
          <Alert
            tone="warning"
            title="Rule version conflict"
            action={
              <Button
                variant="outline"
                size="sm"
                loading={reloading}
                onClick={() => void handleReloadRule()}
              >
                <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
                Reload latest rule
              </Button>
            }
          >
            Reload to fetch the latest version before applying your changes.
          </Alert>
        ) : null}

        {submitError ? (
          <Alert tone="danger" title="Could not save tax rule">
            {submitError}
          </Alert>
        ) : null}

        <form
          id="tax-rule-form"
          onSubmit={(event) => void handleSubmit(event)}
          noValidate
          className="space-y-4"
        >
          <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
            <Field label="Tax class" id="tax-rule-class" required error={fieldError("taxClass")}>
              <Select
                value={form.taxClass}
                disabled={termsLocked}
                onChange={(e) => {
                  const nextClass = e.target.value as ProductTaxClass;
                  setForm((prev) => ({
                    ...prev,
                    taxClass: nextClass,
                    gstRatePercent:
                      nextClass === "EXEMPT" || nextClass === "ZERO_RATED"
                        ? "0"
                        : prev.gstRatePercent,
                  }));
                  setClientErrors((prev) => {
                    const next = { ...prev };
                    delete next.taxClass;
                    delete next.gstRatePercent;
                    return next;
                  });
                }}
              >
                {TAX_CLASS_OPTIONS.map((opt) => (
                  <option key={opt.value} value={opt.value}>
                    {opt.label}
                  </option>
                ))}
              </Select>
            </Field>

            <Field
              label="HSN code"
              id="tax-rule-hsn"
              description="Optional 4, 6, or 8 digits. Leave blank for class fallback."
              error={fieldError("hsnCode")}
            >
              <Input
                value={form.hsnCode}
                disabled={termsLocked}
                onChange={(e) => updateField("hsnCode", e.target.value.replace(/\D/g, ""))}
                maxLength={8}
                inputMode="numeric"
                placeholder="e.g., 6109"
                className="font-mono"
              />
            </Field>

            <Field
              label="Minimum unit price (INR)"
              id="tax-rule-min-price"
              required
              description="Inclusive lower bound in INR (for example, 0.00 or 1000.01)."
              error={fieldError("minUnitPriceInr", "minUnitPricePaise")}
            >
              <Input
                value={form.minUnitPriceInr}
                disabled={termsLocked}
                onChange={(e) => updateField("minUnitPriceInr", e.target.value)}
                inputMode="decimal"
                placeholder="0.00"
              />
            </Field>

            <Field
              label="Maximum unit price (INR)"
              id="tax-rule-max-price"
              description="Optional inclusive upper bound. Leave blank for no upper limit."
              error={fieldError("maxUnitPriceInr", "maxUnitPricePaise")}
            >
              <Input
                value={form.maxUnitPriceInr}
                disabled={termsLocked}
                onChange={(e) => updateField("maxUnitPriceInr", e.target.value)}
                inputMode="decimal"
                placeholder="Unlimited"
              />
            </Field>

            <Field
              label="GST rate (%)"
              id="tax-rule-rate"
              required
              description="Stored as exact basis points (e.g., 5% = 500 bps, 18% = 1800 bps)."
              error={fieldError("gstRatePercent", "gstRateBps")}
            >
              <Input
                value={form.gstRatePercent}
                disabled={
                  termsLocked || form.taxClass === "EXEMPT" || form.taxClass === "ZERO_RATED"
                }
                onChange={(e) => updateField("gstRatePercent", e.target.value)}
                inputMode="decimal"
                placeholder="18"
              />
            </Field>

            <Field
              label="Status"
              id="tax-rule-status"
              required
              description={
                isEditing
                  ? "Active rules cannot revert to Draft. Archived rules are immutable."
                  : "Active rules are checked against existing rules for overlapping bands."
              }
              error={fieldError("status")}
            >
              <Select
                value={form.status}
                disabled={isReadOnly}
                onChange={(e) => updateField("status", e.target.value as TaxRuleStatus)}
              >
                {TAX_RULE_STATUS_OPTIONS.filter((opt) => {
                  if (!isEditing && opt.value === "ARCHIVED") return false;
                  if (isEditing && !lockState.canRevertToDraft && opt.value === "DRAFT")
                    return false;
                  return true;
                }).map((opt) => (
                  <option key={opt.value} value={opt.value}>
                    {opt.label}
                  </option>
                ))}
              </Select>
            </Field>

            <Field
              label="Effective from"
              id="tax-rule-effective-from"
              required
              description={
                effFromPreviewIso
                  ? `${formatTaxTimestampIst(effFromPreviewIso)} · ${formatTaxTimestampUtc(effFromPreviewIso)}`
                  : "Browser local date/time, saved as UTC ISO-8601."
              }
              error={fieldError("effectiveFromLocal", "effectiveFrom")}
            >
              <Input
                type="datetime-local"
                value={form.effectiveFromLocal}
                disabled={termsLocked}
                onChange={(e) => updateField("effectiveFromLocal", e.target.value)}
              />
            </Field>

            <Field
              label="Effective to"
              id="tax-rule-effective-to"
              description={
                effToPreviewIso
                  ? `${formatTaxTimestampIst(effToPreviewIso)} · ${formatTaxTimestampUtc(effToPreviewIso)}`
                  : "Optional end timestamp. Leave blank for open-ended rule."
              }
              error={fieldError("effectiveToLocal", "effectiveTo")}
            >
              <Input
                type="datetime-local"
                value={form.effectiveToLocal}
                disabled={effectiveToLocked}
                onChange={(e) => updateField("effectiveToLocal", e.target.value)}
              />
            </Field>
          </div>
        </form>
      </div>
    </Dialog>
  );
}
